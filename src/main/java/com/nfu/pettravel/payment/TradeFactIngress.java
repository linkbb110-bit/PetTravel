package com.nfu.pettravel.payment;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.entity.TradeException;
import com.nfu.pettravel.entity.TradeFact;
import com.nfu.pettravel.enums.TradeExceptionStatus;
import com.nfu.pettravel.enums.TradeFactStatus;
import com.nfu.pettravel.mapper.TradeExceptionMapper;
import com.nfu.pettravel.mapper.TradeFactMapper;
import com.nfu.pettravel.payment.gateway.PaymentGateway.Observation;
import com.nfu.pettravel.service.OrderPaymentWindow;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;

/**
 * 将渠道证据先独立提交。交易处理失败时仍保留原始事实的规范化字段和摘要。
 *
 * @author Codex
 * @date 2026/12/13
 */
@Service
public class TradeFactIngress {
    private static final String CHANNEL = "SIMULATOR";
    private final TradeFactMapper facts;
    private final TradeExceptionMapper exceptions;
    private final ObjectMapper json;
    private final OrderPaymentWindow clock;

    public TradeFactIngress(TradeFactMapper facts, TradeExceptionMapper exceptions,
                            ObjectMapper json, OrderPaymentWindow clock) {
        this.facts = facts;
        this.exceptions = exceptions;
        this.json = json;
        this.clock = clock;
    }

    /**
     * 对合法重试保留第一份事实，对同一事件标识的异文创建人工异常。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED,
            rollbackFor = Exception.class)
    public void persist(Observation observation, String source, String digest) {
        LocalDateTime now = clock.sample().utcSecond();
        TradeFact fact = newFact(observation, source, digest == null ? digestOf(observation) : digest, now);
        try {
            if (facts.insert(fact) != 1) {
                throw new IllegalStateException("交易证据未写入");
            }
        } catch (DuplicateKeyException duplicate) {
            TradeFact committed = facts.selectOne(Wrappers.<TradeFact>lambdaQuery()
                    .eq(TradeFact::getChannel, CHANNEL)
                    .eq(TradeFact::getProviderAccount, fact.getProviderAccount())
                    .eq(TradeFact::getSource, fact.getSource())
                    .eq(TradeFact::getFactKey, fact.getFactKey())
                    .last("FOR UPDATE"));
            if (committed == null) {
                throw duplicate;
            }
            if (!committed.getDigest().equals(fact.getDigest())) {
                recordConflict(committed, fact, now);
            }
        }
    }

    private static TradeFact newFact(Observation observation, String source, String digest, LocalDateTime now) {
        TradeFact fact = new TradeFact();
        fact.setChannel(CHANNEL);
        fact.setProviderAccount(observation.providerAccount());
        fact.setSource(source);
        fact.setFactKey(observation.eventId());
        fact.setDigest(digest);
        fact.setEventType(observation.eventType());
        fact.setEventStatus(observation.eventStatus());
        fact.setOrderId(observation.orderId());
        fact.setMerchantPaymentNo(observation.merchantPaymentNo());
        fact.setProviderPaymentNo(observation.providerPaymentNo());
        fact.setMerchantRefundNo(observation.merchantRefundNo());
        fact.setProviderRefundNo(observation.providerRefundNo());
        fact.setAmountMinor(observation.amountMinor());
        fact.setCurrency(observation.currency());
        Instant occurred = observation.occurredAt();
        if (occurred != null) {
            fact.setOccurredAtUtc(LocalDateTime.ofInstant(occurred, ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS));
        }
        fact.setReceivedAtUtc(now);
        fact.setStatus(TradeFactStatus.PENDING);
        fact.setRetryCount(0);
        fact.setClaimVersion(0L);
        fact.setNextAttemptAtUtc(now);
        fact.setUpdateTimeUtc(now);
        return fact;
    }

    private void recordConflict(TradeFact original, TradeFact alternate, LocalDateTime now) {
        // 两个事件可能关联不同订单。保留两份证据，并让涉及的各笔交易暂停自动处置。
        String variant = sha256((original.getId() + ":" + alternate.getDigest()).getBytes(StandardCharsets.UTF_8));
        alternate.setId(null);
        alternate.setSource("CONFLICT");
        alternate.setFactKey(variant);
        alternate.setStatus(TradeFactStatus.FAILED);
        alternate.setLastErrorCode("FACT_CONFLICT");
        try {
            if (facts.insert(alternate) != 1) {
                throw new IllegalStateException("异文事实未写入");
            }
        } catch (DuplicateKeyException duplicate) {
            TradeFact retained = facts.selectOne(Wrappers.<TradeFact>lambdaQuery()
                    .eq(TradeFact::getChannel, CHANNEL)
                    .eq(TradeFact::getProviderAccount, alternate.getProviderAccount())
                    .eq(TradeFact::getSource, alternate.getSource())
                    .eq(TradeFact::getFactKey, variant));
            if (retained == null || !retained.getDigest().equals(alternate.getDigest())) {
                throw duplicate;
            }
            alternate.setId(retained.getId());
        }
        linkConflict(original.getId(), variant + ":original", now);
        linkConflict(alternate.getId(), variant + ":alternate", now);
    }

    private void linkConflict(long factId, String key, LocalDateTime now) {
        TradeException conflict = new TradeException();
        conflict.setFactId(factId);
        conflict.setExceptionType("FACT_CONFLICT");
        conflict.setDedupeKey(key);
        conflict.setStatus(TradeExceptionStatus.MANUAL_REVIEW);
        conflict.setDetail("相同事件标识收到不同摘要，原始事实未覆盖");
        conflict.setCreateTimeUtc(now);
        conflict.setUpdateTimeUtc(now);
        try {
            if (exceptions.insert(conflict) != 1) {
                throw new IllegalStateException("冲突证据未写入");
            }
        } catch (DuplicateKeyException duplicate) {
            if (!exceptions.exists(Wrappers.<TradeException>lambdaQuery()
                    .eq(TradeException::getExceptionType, conflict.getExceptionType())
                    .eq(TradeException::getDedupeKey, conflict.getDedupeKey()))) {
                throw duplicate;
            }
        }
    }

    private String digestOf(Observation observation) {
        try {
            return sha256(json.writeValueAsBytes(observation));
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("无法生成交易证据摘要", failure);
        }
    }

    static String sha256(byte[] payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("无法使用 SHA-256", impossible);
        }
    }
}
