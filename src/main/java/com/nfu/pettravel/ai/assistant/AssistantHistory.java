package com.nfu.pettravel.ai.assistant;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/** 助手历史的唯一持久化来源。所有写操作以会话行为锁顺序起点。 */
@Service
public class AssistantHistory {
    private static final RowMapper<Conversation> CONVERSATION = (row, index) -> new Conversation(
            row.getString("id"), row.getString("title"), utc(row.getObject("updated_at", LocalDateTime.class)));
    private static final RowMapper<Message> MESSAGE = (row, index) -> new Message(row.getLong("id"),
            row.getString("request_key"), row.getString("speaker"), Status.valueOf(row.getString("status")),
            row.getString("content"), row.getString("details"), row.getString("error_code"),
            utc(row.getObject("created_at", LocalDateTime.class)));

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public AssistantHistory(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
    }

    public Conversation create(long owner, String title) {
        String id = UUID.randomUUID().toString();
        return write(() -> {
            jdbc.update("""
                    INSERT INTO ai_assistant_conversation (id, user_id, title, created_at, updated_at)
                    VALUES (?, ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    """, id, owner, title);
            return require(owner, id, false);
        });
    }

    public List<Conversation> list(long owner) {
        return jdbc.query("""
                SELECT id, title, updated_at FROM ai_assistant_conversation WHERE user_id = ?
                ORDER BY updated_at DESC, id DESC LIMIT 100
                """, CONVERSATION, owner);
    }

    public Conversation rename(long owner, String id, String title) {
        return write(() -> {
            require(owner, id, true);
            jdbc.update("""
                    UPDATE ai_assistant_conversation SET title = ?, updated_at = UTC_TIMESTAMP(6) WHERE id = ?
                    """, title, id);
            return require(owner, id, false);
        });
    }

    public void delete(long owner, String id) {
        write(() -> {
            require(owner, id, true);
            expire(id);
            rejectActive(id);
            return jdbc.update("DELETE FROM ai_assistant_conversation WHERE id = ?", id);
        });
    }

    public Page page(long owner, String id, long before, int size) {
        require(owner, id, false);
        List<Message> descending = jdbc.query("""
                SELECT id, request_key, speaker, content, details, created_at,
                       IF(status = 'GENERATING' AND lease_expires_at <= UTC_TIMESTAMP(6), 'FAILED', status) AS status,
                       IF(status = 'GENERATING' AND lease_expires_at <= UTC_TIMESTAMP(6), 'EXPIRED', error_code) AS error_code
                FROM ai_assistant_message WHERE conversation_id = ? AND id < ? ORDER BY id DESC LIMIT ?
                """, MESSAGE, id, before, size + 1);
        String next = descending.size() > size ? Long.toString(descending.get(size - 1).id()) : null;
        List<Message> rows = new ArrayList<>(descending.subList(0, Math.min(size, descending.size())));
        Collections.reverse(rows);
        return new Page(rows, next);
    }

    Turn start(long owner, String id, String key, String content) {
        return write(() -> {
            require(owner, id, true);
            expire(id);
            List<Message> existing = jdbc.query("""
                    SELECT * FROM ai_assistant_message WHERE conversation_id = ? AND request_key = ? ORDER BY id
                    """, MESSAGE, id, key);
            if (!existing.isEmpty()) {
                if (!existing.get(0).content().equals(content)) {
                    throw new BusinessException(ErrorCode.AI_CONVERSATION_CONFLICT, "请求标识已用于不同消息");
                }
                return new Turn(existing.get(1), true);
            }
            rejectActive(id);
            jdbc.update("""
                    INSERT INTO ai_assistant_message
                        (conversation_id, request_key, speaker, status, content, lease_expires_at, created_at)
                    VALUES (?, ?, 'USER', 'COMPLETED', ?, NULL, UTC_TIMESTAMP(6)),
                           (?, ?, 'ASSISTANT', 'GENERATING', '', UTC_TIMESTAMP(6) + INTERVAL 45 SECOND,
                            UTC_TIMESTAMP(6))
                    """, id, key, content, id, key);
            touch(id);
            return new Turn(reply(id, key), false);
        });
    }

    Message complete(long owner, String id, String key, Status status, String text, String details, String error) {
        if (status == Status.GENERATING) {
            throw new IllegalArgumentException("Terminal status required");
        }
        return write(() -> {
            require(owner, id, true);
            expire(id);
            int changed = jdbc.update("""
                    UPDATE ai_assistant_message SET status = ?, content = ?, details = ?, error_code = ?,
                        lease_expires_at = NULL
                    WHERE conversation_id = ? AND request_key = ? AND speaker = 'ASSISTANT' AND status = 'GENERATING'
                    """, status.name(), text, details, error, id, key);
            if (changed == 1) {
                touch(id);
            }
            return reply(id, key);
        });
    }

    List<AssistantMemory.Exchange> context(long owner, String id, long before) {
        // 完成的用户/助手对一起入窗。当前轮、失败轮和取消轮均不进入后续模型历史。
        List<AssistantMemory.Exchange> newest = jdbc.query("""
                SELECT u.content AS question, a.content AS answer
                FROM ai_assistant_conversation c
                JOIN ai_assistant_message a ON a.conversation_id = c.id AND a.speaker = 'ASSISTANT'
                JOIN ai_assistant_message u ON u.conversation_id = c.id AND u.request_key = a.request_key
                    AND u.speaker = 'USER'
                WHERE c.id = ? AND c.user_id = ? AND a.id < ? AND a.status = 'COMPLETED'
                ORDER BY a.id DESC LIMIT 16
                """, (row, index) -> new AssistantMemory.Exchange(row.getString("question"),
                row.getString("answer")), id, owner, before);
        Collections.reverse(newest);
        return newest;
    }

    private void expire(String id) {
        // 进程退出或断电时租约交由数据库时间回收，避免另一个实例永远无法发送。
        jdbc.update("""
                UPDATE ai_assistant_message SET status = 'FAILED', error_code = 'EXPIRED', lease_expires_at = NULL
                WHERE conversation_id = ? AND status = 'GENERATING' AND lease_expires_at <= UTC_TIMESTAMP(6)
                """, id);
    }

    private void rejectActive(String id) {
        List<Long> active = jdbc.queryForList("""
                SELECT id FROM ai_assistant_message WHERE conversation_id = ? AND status = 'GENERATING' LIMIT 1
                """, Long.class, id);
        if (!active.isEmpty()) {
            throw new BusinessException(ErrorCode.AI_CONVERSATION_CONFLICT);
        }
    }

    private Conversation require(long owner, String id, boolean lock) {
        String select = "SELECT id, title, updated_at FROM ai_assistant_conversation WHERE id = ? AND user_id = ?";
        return jdbc.query(lock ? select + " FOR UPDATE" : select, CONVERSATION, id, owner)
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.AI_CONVERSATION_NOT_FOUND));
    }

    private Message reply(String id, String key) {
        return jdbc.query("""
                SELECT * FROM ai_assistant_message
                WHERE conversation_id = ? AND request_key = ? AND speaker = 'ASSISTANT'
                """, MESSAGE, id, key).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.AI_CONVERSATION_NOT_FOUND));
    }

    private void touch(String id) {
        jdbc.update("UPDATE ai_assistant_conversation SET updated_at = UTC_TIMESTAMP(6) WHERE id = ?", id);
    }

    private <T> T write(Supplier<T> operation) {
        return transaction.execute(ignored -> operation.get());
    }

    private static Instant utc(LocalDateTime value) {
        return value.toInstant(ZoneOffset.UTC);
    }

    public record Conversation(String id, String title, Instant updatedAt) { }
    public record Page(List<Message> messages, String before) { }
    public record Message(@JsonSerialize(using = ToStringSerializer.class) long id, String requestId, String role,
                          Status status, String content, String details, String error, Instant createdAt) { }
    record Turn(Message reply, boolean replayed) { }
    public enum Status { GENERATING, COMPLETED, FAILED, CANCELLED }
}
