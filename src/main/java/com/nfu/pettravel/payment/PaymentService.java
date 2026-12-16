package com.nfu.pettravel.payment;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.entity.PaymentAttempt;
import com.nfu.pettravel.entity.TradeException;
import com.nfu.pettravel.entity.TradeOperation;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.PaymentAttemptStatus;
import com.nfu.pettravel.enums.PaymentPolicy;
import com.nfu.pettravel.enums.TradeExceptionStatus;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.AppointmentOrderMapper;
import com.nfu.pettravel.mapper.PaymentAttemptMapper;
import com.nfu.pettravel.mapper.TradeExceptionMapper;
import com.nfu.pettravel.mapper.TradeOperationMapper;
import com.nfu.pettravel.payment.gateway.PaymentGateway;
import com.nfu.pettravel.service.OrderPaymentWindow;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 支付发起和关单意图共用订单行锁，提交事务后才由工作线程访问网关。
 *
 * @author Codex
 * @date 2026/12/13
 */
@Service
public class PaymentService {
    static final String CHANNEL = "SIMULATOR";
    static final List<PaymentAttemptStatus> ACTIVE = List.of(
            PaymentAttemptStatus.CREATE_PENDING, PaymentAttemptStatus.OPEN, PaymentAttemptStatus.UNKNOWN);
    private static final int HISTORY_PAGE_SIZE = 20;
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{8,128}");
    private static final List<String> BLOCKING_FACT_ERRORS = List.of("PAYMENT_FACT_MISMATCH",
            "PAYMENT_CAPTURE_MISSING_EVIDENCE", "CONFLICTING_CAPTURE_TIME", "PAYMENT_OPEN_MISSING_PROVIDER_ID",
            "PAYMENT_FACT_REVIEW_REQUIRED");

    private final AppointmentOrderMapper orders;
    private final PaymentAttemptMapper payments;
    private final TradeOperationMapper operations;
    private final TradeExceptionMapper exceptions;
    private final TradeJobQueue queue;
    private final OrderPaymentWindow clock;
    private final ObjectProvider<PaymentGateway> gateways;

    PaymentService(AppointmentOrderMapper orders, PaymentAttemptMapper payments, TradeOperationMapper operations,
                   TradeExceptionMapper exceptions, TradeJobQueue queue, OrderPaymentWindow clock,
                   ObjectProvider<PaymentGateway> gateways) {
        this.orders = orders;
        this.payments = payments;
        this.operations = operations;
        this.exceptions = exceptions;
        this.queue = queue;
        this.clock = clock;
        this.gateways = gateways;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public PaymentView begin(long userId, long orderId, String idempotencyKey) {
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "支付请求缺少合法幂等键");
        }
        AppointmentOrder order = requireOrder(orderId, userId);
        if (order.getPaymentPolicy() != PaymentPolicy.GATEWAY) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "订单未采用网关支付");
        }
        long amount = order.getOrderAmount().movePointRight(2).longValueExact();
        String requestHash = hash(orderId + ":" + userId + ":" + CHANNEL + ":" + amount + ":" + order.getCurrency());
        PaymentAttempt previous = payments.selectOne(Wrappers.<PaymentAttempt>lambdaQuery()
                .eq(PaymentAttempt::getOrderId, orderId)
                .eq(PaymentAttempt::getUserId, userId)
                .eq(PaymentAttempt::getIdempotencyKey, idempotencyKey));
        PaymentGateway gateway = gateways.getIfAvailable();
        if (previous != null) {
            if (!requestHash.equals(previous.getRequestHash())) {
                throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "幂等请求参数不一致");
            }
            return view(previous, gateway, order);
        }

        LocalDateTime now = now();
        if (!permitsNewAttempt(order, now)) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }
        if (gateway == null) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "支付渠道暂不可用");
        }
        if (hasBlockingAttempt(orderId)) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "订单已有付款处理中或有待核对的款项");
        }

        PaymentAttempt attempt = new PaymentAttempt();
        attempt.setOrderId(orderId);
        attempt.setUserId(userId);
        attempt.setMerchantPaymentNo("P" + UUID.randomUUID().toString().replace("-", ""));
        attempt.setProviderAccount(gateway.providerAccount());
        attempt.setChannel(CHANNEL);
        attempt.setAmountMinor(amount);
        attempt.setCurrency(order.getCurrency());
        attempt.setStatus(PaymentAttemptStatus.CREATE_PENDING);
        attempt.setIdempotencyKey(idempotencyKey);
        attempt.setRequestHash(requestHash);
        attempt.setCreateTimeUtc(now);
        attempt.setUpdateTimeUtc(now);
        payments.insert(attempt);
        queue.enqueue(orderId, attempt.getId(), TradeJobQueue.CREATE, "CREATE:" + attempt.getId(), now, now);
        return view(attempt, gateway, order);
    }

    public PaymentView status(long userId, long orderId, String merchantNo) {
        AppointmentOrder order = requireVisibleOrder(orderId, userId);
        PaymentAttempt payment = payments.selectOne(Wrappers.<PaymentAttempt>lambdaQuery()
                .eq(PaymentAttempt::getOrderId, orderId)
                .eq(PaymentAttempt::getUserId, userId)
                .eq(PaymentAttempt::getMerchantPaymentNo, merchantNo));
        if (payment == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        return view(payment, gateways.getIfAvailable(), order);
    }

    /** 查询本人账本，即使已切换模式或订单关闭也保留已发生的付款事实。 */
    public List<PaymentView> listOwned(long userId, long orderId) {
        AppointmentOrder order = requireVisibleOrder(orderId, userId);
        List<PaymentAttempt> history = payments.selectList(Wrappers.<PaymentAttempt>lambdaQuery()
                .eq(PaymentAttempt::getOrderId, orderId)
                .eq(PaymentAttempt::getUserId, userId)
                .orderByDesc(PaymentAttempt::getId)
                .last("LIMIT " + HISTORY_PAGE_SIZE));
        if (history.isEmpty()) {
            return List.of();
        }
        PaymentGateway gateway = gateways.getIfAvailable();
        PaymentAttempt latest = history.get(0);
        // 仅最新终态提供重试提示。真正的发起仍在订单锁内重新判断。
        boolean retryAllowed = gateway != null && isRetryableTerminal(latest.getStatus())
                && permitsNewAttempt(order, now()) && !hasBlockingAttempt(orderId);
        return history.stream().map(attempt -> view(attempt, gateway, order, attempt == latest && retryAllowed)).toList();
    }

    boolean demoPaymentsEnabled() {
        return clock.permitsDemoPayment(null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean requestClose(long orderId, Long expectedUserId, boolean timeout) {
        AppointmentOrder order = lockOrder(orderId, expectedUserId);
        if (order == null) {
            if (expectedUserId != null) {
                throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
            }
            return false;
        }
        if (order.getPaymentPolicy() != PaymentPolicy.GATEWAY || order.getOrderStatus() != OrderStatus.WAIT_PAY) {
            return false;
        }
        LocalDateTime now = now();
        if (timeout && (order.getPaymentDeadlineAtUtc() == null || now.isBefore(order.getPaymentDeadlineAtUtc()))) {
            return false;
        }
        if (!hasCloseIntent(orderId)) {
            // 不直接释放库存。只有可信终态事实证明不会扣款，才完成关单。
            String prefix = timeout ? "CLOSE_TIMEOUT:" : "CLOSE_USER:";
            queue.enqueue(orderId, null, TradeJobQueue.CLOSE, prefix + orderId, now, now);
        }
        return true;
    }

    AppointmentOrder lockOrder(long orderId, Long userId) {
        if (userId != null) {
            return orders.lockOwnedOrder(orderId, userId);
        }
        return orders.selectOne(Wrappers.<AppointmentOrder>lambdaQuery()
                .eq(AppointmentOrder::getId, orderId)
                .eq(AppointmentOrder::getIsDeleted, 0)
                .last("FOR UPDATE"));
    }

    boolean hasCloseIntent(long orderId) {
        return operations.exists(Wrappers.<TradeOperation>lambdaQuery()
                .eq(TradeOperation::getOrderId, orderId)
                .eq(TradeOperation::getOperationType, TradeJobQueue.CLOSE));
    }

    boolean hasConflictingFacts(long orderId) {
        return exceptions.hasCorrelatedEvidenceConflict(orderId)
                || exceptions.exists(Wrappers.<TradeException>lambdaQuery()
                .eq(TradeException::getOrderId, orderId)
                .isNotNull(TradeException::getPaymentId)
                .in(TradeException::getExceptionType, BLOCKING_FACT_ERRORS)
                .ne(TradeException::getStatus, TradeExceptionStatus.RESOLVED));
    }

    LocalDateTime now() {
        return clock.sample().utcSecond();
    }

    LocalDateTime legacyLocalTime(LocalDateTime utc) {
        return clock.legacyLocalTime(utc);
    }

    private AppointmentOrder requireOrder(long orderId, long userId) {
        AppointmentOrder order = lockOrder(orderId, userId);
        if (order == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        return order;
    }

    private AppointmentOrder requireVisibleOrder(long orderId, long userId) {
        AppointmentOrder order = orders.selectById(orderId);
        if (order == null || !Objects.equals(userId, order.getUserId()) || !isVisible(order)) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        return order;
    }

    private boolean permitsNewAttempt(AppointmentOrder order, LocalDateTime now) {
        return clock.gatewayMode() && order.getPaymentPolicy() == PaymentPolicy.GATEWAY
                && order.getOrderStatus() == OrderStatus.WAIT_PAY
                && order.getPaymentDeadlineAtUtc() != null && now.isBefore(order.getPaymentDeadlineAtUtc())
                && order.getOrderAmount() != null && order.getOrderAmount().signum() > 0
                && "CNY".equals(order.getCurrency()) && !hasCloseIntent(order.getId())
                && !hasConflictingFacts(order.getId());
    }

    private boolean hasBlockingAttempt(long orderId) {
        return payments.exists(Wrappers.<PaymentAttempt>lambdaQuery()
                .eq(PaymentAttempt::getOrderId, orderId)
                .and(states -> states.in(PaymentAttempt::getStatus, ACTIVE)
                        .or().eq(PaymentAttempt::getStatus, PaymentAttemptStatus.SUCCEEDED)));
    }

    private static boolean isRetryableTerminal(PaymentAttemptStatus status) {
        return status == PaymentAttemptStatus.CLOSED || status == PaymentAttemptStatus.FAILED;
    }

    private PaymentView view(PaymentAttempt attempt, PaymentGateway gateway, AppointmentOrder order) {
        return view(attempt, gateway, order, false);
    }

    private PaymentView view(PaymentAttempt attempt, PaymentGateway gateway, AppointmentOrder order, boolean retryAllowed) {
        String checkoutUrl = null;
        if (gateway != null && attempt.getStatus() == PaymentAttemptStatus.OPEN
                && order.getOrderStatus() == OrderStatus.WAIT_PAY
                && order.getPaymentDeadlineAtUtc() != null && now().isBefore(order.getPaymentDeadlineAtUtc())
                && !hasCloseIntent(order.getId()) && !hasConflictingFacts(order.getId())) {
            checkoutUrl = gateway.checkoutUrl(attempt.getMerchantPaymentNo());
        }
        return new PaymentView(attempt.getMerchantPaymentNo(), Long.toString(attempt.getOrderId()),
                attempt.getStatus(), attempt.getAmountMinor(), attempt.getCurrency(), checkoutUrl, retryAllowed);
    }

    private boolean isVisible(AppointmentOrder order) {
        return Integer.valueOf(0).equals(order.getIsDeleted());
    }

    private static String hash(String content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    public record PaymentView(String merchantPaymentNo, String orderId, PaymentAttemptStatus status,
                              Long amountMinor, String currency, String checkoutUrl, boolean retryAllowed) {
    }
}
