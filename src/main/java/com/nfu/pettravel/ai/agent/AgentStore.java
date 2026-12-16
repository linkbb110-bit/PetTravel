package com.nfu.pettravel.ai.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.ai.RouteRecommendationResponse.Route;
import com.nfu.pettravel.ai.knowledge.KnowledgeAnswer;
import com.nfu.pettravel.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static com.nfu.pettravel.ai.agent.AgentTypes.*;

/** 可恢复的工作流记录。所有写操作先锁任务，同一修订仅允许一个执行者发布结果。 */
@Repository
class AgentStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    AgentStore(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
    }

    Run start(long user, String conversation, String key, String goal) {
        return tx(() -> {
            requireConversation(user, conversation);
            String id = UUID.randomUUID().toString();
            jdbc.update("""
                    INSERT INTO ai_agent_task
                    (id,user_id,conversation_id,request_key,goal,revision,state,run_until,expires_at,created_at,updated_at)
                    VALUES (?,?,?,?,?,1,'PLANNING',UTC_TIMESTAMP(6)+INTERVAL 30 SECOND,
                            UTC_TIMESTAMP(6)+INTERVAL 1 DAY,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                    ON DUPLICATE KEY UPDATE id=ai_agent_task.id
                    """, id, user, conversation, key, goal);
            Task task = one(jdbc.query("SELECT * FROM ai_agent_task WHERE user_id=? AND request_key=? FOR UPDATE",
                    this::task, user, key));
            if (!conversation.equals(task.conversationId()) || !goal.equals(task.goal())) {
                throw conflict("请求标识已经用于其他任务");
            }
            return new Run(task, id.equals(task.id()));
        });
    }

    List<Task> list(long user, String conversation) {
        return jdbc.query("""
                SELECT * FROM ai_agent_task WHERE user_id=? AND conversation_id=?
                ORDER BY created_at DESC,id DESC LIMIT 30
                """, this::task, user, conversation);
    }

    View view(long user, String id) {
        return tx(() -> {
            Task task = refresh(user, lock(user, id));
            List<Step> steps = jdbc.query("""
                    SELECT ordinal,tool,outcome,summary FROM ai_agent_step
                    WHERE task_id=? AND revision=? ORDER BY ordinal
                    """, (rs, row) -> new Step(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                    id, task.revision());
            return new View(task, steps, offer(task, false));
        });
    }

    Run revise(long user, String id, int revision) {
        return tx(() -> {
            Task task = refresh(user, lock(user, id));
            if (task.revision() != revision || task.conversationId() == null
                    || !List.of(State.NEEDS_INPUT, State.AWAITING_CONFIRMATION, State.FAILED).contains(task.state())) {
                throw conflict("任务已变更，请刷新后重试");
            }
            revoke(task);
            jdbc.update("""
                    UPDATE ai_agent_task SET revision=revision+1,state='PLANNING',
                    run_until=UTC_TIMESTAMP(6)+INTERVAL 30 SECOND,message=NULL,updated_at=UTC_TIMESTAMP(6)
                    WHERE id=?
                    """, id);
            return new Run(lock(user, id), true);
        });
    }

    View cancel(long user, String id, int revision) {
        tx(() -> {
            Task task = refresh(user, lock(user, id));
            if (task.revision() != revision || task.state() == State.CONFIRMING || task.state() == State.BOOKED) {
                throw conflict("确认中的任务或已落单的任务无法撤销");
            }
            if (task.state() != State.EXPIRED && task.state() != State.CANCELLED) {
                revoke(task);
                setState(id, State.CANCELLED, "任务已取消");
            }
            return true;
        });
        return view(user, id);
    }

    boolean record(long user, Task run, Step step) {
        return tx(() -> {
            Task current = lock(user, run.id());
            if (!active(current, run)) {
                return false;
            }
            jdbc.update("""
                    INSERT INTO ai_agent_step (task_id,revision,ordinal,tool,outcome,summary,created_at)
                    VALUES (?,?,?,?,?,?,UTC_TIMESTAMP(6))
                    """, run.id(), run.revision(), step.ordinal(), step.tool(), step.outcome(), step.summary());
            return true;
        });
    }

    boolean finish(long user, Task run, State state, Requirements requirements, String message) {
        return tx(() -> {
            if (!active(lock(user, run.id()), run)) {
                return false;
            }
            jdbc.update("UPDATE ai_agent_task SET requirements=? WHERE id=?", encode(requirements), run.id());
            setState(run.id(), state, message);
            return true;
        });
    }

    boolean issue(long user, Task run, Requirements requirements, String petId, String name,
                  Route candidate, List<KnowledgeAnswer.Source> sources) {
        return tx(() -> {
            Task current = lock(user, run.id());
            if (!active(current, run)) {
                return false;
            }
            Snapshot snapshot = new Snapshot(name, candidate.title(), Instant.parse(candidate.startsAt()),
                    Instant.parse(candidate.endsAt()), candidate.availableStock(), true, true, sources,
                    "符合当前预算、场次时间和宠物资格。余量与价格在确认时重新核验。");
            jdbc.update("""
                    INSERT INTO ai_agent_proposal
                    (id,task_id,revision,pet_id,route_id,session_id,amount,state,snapshot,expires_at,created_at)
                    VALUES (?,?,?,?,?,?,?,'OFFERED',?,LEAST(UTC_TIMESTAMP(6)+INTERVAL 5 MINUTE,?),
                            UTC_TIMESTAMP(6))
                    """, UUID.randomUUID().toString(), run.id(), run.revision(), Long.parseLong(petId),
                    Long.parseLong(candidate.routeId()), Long.parseLong(candidate.sessionId()),
                    candidate.price(), encode(snapshot), LocalDateTime.ofInstant(run.expiresAt(), ZoneOffset.UTC));
            jdbc.update("UPDATE ai_agent_task SET requirements=? WHERE id=?", encode(requirements), run.id());
            setState(run.id(), State.AWAITING_CONFIRMATION, "请核对出行方案并确认预约");
            return true;
        });
    }

    Task lock(long user, String id) {
        return one(jdbc.query("SELECT * FROM ai_agent_task WHERE id=? AND user_id=? FOR UPDATE",
                this::task, id, user));
    }

    boolean active(Task task, Task run) {
        return task.revision() == run.revision() && task.state() == State.PLANNING && task.conversationId() != null
                && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT UTC_TIMESTAMP(6)<run_until AND UTC_TIMESTAMP(6)<expires_at FROM ai_agent_task WHERE id=?
                """, Boolean.class, task.id()));
    }

    void setState(String id, State state, String message) {
        jdbc.update("""
                UPDATE ai_agent_task SET state=?,message=?,run_until=NULL,updated_at=UTC_TIMESTAMP(6) WHERE id=?
                """, state.name(), message, id);
    }

    Offer offer(Task task, boolean lock) {
        String sql = "SELECT * FROM ai_agent_proposal WHERE task_id=? AND revision=?"
                + (lock ? " FOR UPDATE" : "");
        return jdbc.query(sql, this::offer, task.id(), task.revision()).stream().findFirst().orElse(null);
    }

    Task refresh(long user, Task task) {
        if (List.of(State.PLANNING, State.NEEDS_INPUT, State.AWAITING_CONFIRMATION, State.FAILED)
                .contains(task.state())) {
            if (task.conversationId() == null) {
                revoke(task);
                setState(task.id(), State.CANCELLED, "关联会话已删除");
            } else if (expired(task.id(), "expires_at")) {
                revoke(task);
                setState(task.id(), State.EXPIRED, "任务已过期");
            } else if (task.state() == State.PLANNING && expired(task.id(), "run_until")) {
                setState(task.id(), State.FAILED, "规划超时，可以重新规划");
            } else if (task.state() == State.AWAITING_CONFIRMATION && jdbc.update("""
                    UPDATE ai_agent_proposal SET state='EXPIRED'
                    WHERE task_id=? AND revision=? AND state='OFFERED' AND expires_at<=UTC_TIMESTAMP(6)
                    """, task.id(), task.revision()) == 1) {
                setState(task.id(), State.FAILED, "提案已过期，请重新规划");
            } else {
                return task;
            }
            return lock(user, task.id());
        }
        return task;
    }

    private boolean expired(String id, String clockColumn) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT " + clockColumn
                + "<=UTC_TIMESTAMP(6) FROM ai_agent_task WHERE id=?", Boolean.class, id));
    }

    private void revoke(Task task) {
        jdbc.update("""
                UPDATE ai_agent_proposal SET state='REVOKED' WHERE task_id=? AND revision=? AND state='OFFERED'
                """, task.id(), task.revision());
    }

    private void requireConversation(long user, String conversation) {
        if (jdbc.queryForList("SELECT id FROM ai_assistant_conversation WHERE id=? AND user_id=? FOR SHARE",
                String.class, conversation, user).isEmpty()) {
            throw new BusinessException(ErrorCode.AI_CONVERSATION_NOT_FOUND);
        }
    }

    private Task task(ResultSet rs, int row) throws SQLException {
        return new Task(rs.getString("id"), rs.getString("conversation_id"), rs.getString("goal"),
                rs.getInt("revision"), State.valueOf(rs.getString("state")),
                decode(rs.getString("requirements"), Requirements.class), rs.getString("message"),
                time(rs, "expires_at"));
    }

    private Offer offer(ResultSet rs, int row) throws SQLException {
        OfferState state = OfferState.valueOf(rs.getString("state"));
        return new Offer(rs.getString("id"), rs.getInt("revision"), state, rs.getString("pet_id"),
                rs.getString("route_id"), rs.getString("session_id"), rs.getBigDecimal("amount"), "CNY",
                time(rs, "created_at"), time(rs, "expires_at"), decode(rs.getString("snapshot"), Snapshot.class),
                state == OfferState.BOOKED ? rs.getString("order_id") : null);
    }

    static Instant time(ResultSet rs, String name) throws SQLException {
        LocalDateTime value = rs.getObject(name, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    <T> T tx(Supplier<T> action) {
        return transaction.execute(status -> action.get());
    }

    String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("无法保存任务结构化数据", invalid);
        }
    }

    private <T> T decode(String content, Class<T> type) {
        try {
            return content == null ? null : json.readValue(content, type);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("任务结构化数据无法恢复", invalid);
        }
    }

    private <T> T one(List<T> rows) {
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.AI_CONVERSATION_NOT_FOUND, "任务不存在");
        }
        return rows.get(0);
    }

    static BusinessException conflict(String message) {
        return new BusinessException(ErrorCode.AI_CONVERSATION_CONFLICT, message);
    }
}
