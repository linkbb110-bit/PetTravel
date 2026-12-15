package com.nfu.pettravel.ai.agent;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.service.SessionBookingService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;

import static com.nfu.pettravel.ai.agent.AgentTypes.*;
import static com.nfu.pettravel.ai.agent.AgentStore.conflict;

/** 用户确认与预约交接。事务内只认领或恢复，Redis 预扣沿用原有预约编排。 */
@Service
class AgentConfirmation {
    private final AgentStore store;
    private final JdbcTemplate jdbc;
    private final SessionBookingService booking;

    AgentConfirmation(AgentStore store, JdbcTemplate jdbc, SessionBookingService booking) {
        this.store = store;
        this.jdbc = jdbc;
        this.booking = booking;
    }

    View confirm(long user, String taskId, Confirmation input) {
        Claim claim = store.tx(() -> claim(user, taskId, input));
        if (claim.acquired()) {
            Offer offer = claim.offer();
            var expectation = new SessionBookingService.ConfirmedOffer(claim.orderId(), Long.parseLong(offer.routeId()),
                    offer.amount(), offer.snapshot().startsAt(), offer.snapshot().endsAt(),
                    () -> verifyClaimInBooking(user, taskId, offer, claim.orderId()));
            try {
                booking.bookConfirmed(user, input.sessionId(), input.petId(), expectation);
            } catch (RuntimeException failure) {
                // 提交异常也可能发生在 MySQL 已经提交之后，先按预分配订单号核实结果。
                if (recover(user, taskId, true).task().state() == State.BOOKED) {
                    return store.view(user, taskId);
                }
                throw failure;
            }
        }
        return recover(user, taskId, false);
    }

    View status(long user, View view) {
        return view.task().state() == State.CONFIRMING
                ? recover(user, view.task().id(), false) : view;
    }

    private Claim claim(long user, String id, Confirmation input) {
        Task task = store.refresh(user, store.lock(user, id));
        Offer offer = store.offer(task, true);
        if (offer == null || task.conversationId() == null || task.revision() != input.revision()
                || !offer.id().equals(input.proposalId()) || !offer.petId().equals(Long.toString(input.petId()))
                || !offer.sessionId().equals(Long.toString(input.sessionId()))
                || offer.amount().compareTo(input.amount()) != 0) {
            throw conflict("提案已变更，请核对最新方案");
        }
        if (offer.state() == OfferState.CLAIMED || offer.state() == OfferState.BOOKED) {
            Receipt receipt = receipt(offer.id());
            if (!input.requestId().equals(receipt.key())) {
                throw conflict("该提案已经确认，请查看任务结果");
            }
            return new Claim(offer, receipt.orderId(), false);
        }
        if (task.state() != State.AWAITING_CONFIRMATION || offer.state() != OfferState.OFFERED) {
            throw conflict("该提案无法确认，请重新规划");
        }
        long orderId = IdWorker.getId();
        int updated = jdbc.update("""
                UPDATE ai_agent_proposal SET state='CLAIMED',confirm_key=?,order_id=?,
                confirm_until=UTC_TIMESTAMP(6)+INTERVAL 25 SECOND
                WHERE id=? AND state='OFFERED' AND expires_at>UTC_TIMESTAMP(6)
                """, input.requestId(), orderId, offer.id());
        if (updated != 1) {
            throw conflict("提案已过期，请重新规划");
        }
        store.setState(id, State.CONFIRMING, "正在确认预约结果");
        return new Claim(offer, orderId, true);
    }

    private void verifyClaimInBooking(long user, String id, Offer expected, long orderId) {
        // 预约事务先锁任务和提案，再沿用宠物→路线→场次的锁顺序。恢复和撤销无法跨越此边界。
        Task current = store.lock(user, id);
        if (current.state() != State.CONFIRMING || current.conversationId() == null
                || current.revision() != expected.revision() || jdbc.queryForObject("""
                SELECT COUNT(*) FROM ai_agent_proposal
                WHERE id=? AND task_id=? AND order_id=? AND state='CLAIMED'
                  AND confirm_until>UTC_TIMESTAMP(6) AND expires_at>UTC_TIMESTAMP(6)
                """, Integer.class, expected.id(), id, orderId) != 1) {
            throw conflict("确认已失效，请重新规划");
        }
    }

    private View recover(long user, String id, boolean attemptReturnedFailure) {
        store.tx(() -> {
            Task task = store.lock(user, id);
            if (task.state() != State.CONFIRMING) {
                return false;
            }
            Offer offer = store.offer(task, true);
            Receipt receipt = receipt(offer.id());
            List<Boolean> matches = jdbc.query("""
                    SELECT user_id=? AND pet_id=? AND route_id=? AND session_id=? AND order_amount=? AND currency='CNY'
                    FROM appointment_order WHERE id=?
                    """, (rs, row) -> rs.getBoolean(1), user, Long.parseLong(offer.petId()), Long.parseLong(offer.routeId()),
                    Long.parseLong(offer.sessionId()), offer.amount(), receipt.orderId());
            if (!matches.isEmpty()) {
                if (!matches.get(0)) {
                    throw new BusinessException(ErrorCode.INTERNAL_ERROR, "订单与提案关联不一致");
                }
                jdbc.update("UPDATE ai_agent_proposal SET state='BOOKED' WHERE id=?", offer.id());
                store.setState(id, State.BOOKED, "预约单已创建，可前往订单页查看");
            } else if (attemptReturnedFailure || receipt.expired() || task.conversationId() == null) {
                // 旧执行者必须通过锁内授权才能创建订单。释放预扣由原有库存补偿机制负责。
                jdbc.update("UPDATE ai_agent_proposal SET state='STALE' WHERE id=?", offer.id());
                store.setState(id, State.FAILED, "预约未成立，请检查场次余量和价格后重新规划");
            }
            return true;
        });
        return store.view(user, id);
    }

    private Receipt receipt(String proposalId) {
        return jdbc.queryForObject("""
                SELECT confirm_key,order_id,confirm_until<=UTC_TIMESTAMP(6) OR expires_at<=UTC_TIMESTAMP(6)
                FROM ai_agent_proposal WHERE id=? FOR UPDATE
                """, (rs, row) -> new Receipt(rs.getString(1), rs.getLong(2), rs.getBoolean(3)), proposalId);
    }

    record Confirmation(String requestId, String proposalId, int revision, long petId, long sessionId,
                        BigDecimal amount) { }
    private record Receipt(String key, long orderId, boolean expired) { }
    private record Claim(Offer offer, long orderId, boolean acquired) { }
}
