package com.nfu.pettravel.ai.assistant;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Testcontainers
class AssistantMysqlTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");
    static DriverManagerDataSource dataSource;
    static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() {
        dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).target("20261213.04").load().migrate();
        jdbc.update("""
                INSERT INTO sys_user (id, username, password, role_type, status, create_time, update_time)
                VALUES (801, 'assistant-owner', 'fixture', 0, 1, UTC_TIMESTAMP(), UTC_TIMESTAMP()),
                       (802, 'assistant-other', 'fixture', 0, 1, UTC_TIMESTAMP(), UTC_TIMESTAMP())
                """);
        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    @Test
    void extendsTheExistingSchemaAndPreservesUsers() {
        assertThat(jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name LIKE 'ai_assistant_%'
                """, String.class)).containsExactlyInAnyOrder("ai_assistant_conversation", "ai_assistant_message");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE id IN (801, 802)", Integer.class))
                .isEqualTo(2);
    }

    @Test
    void historyIsOwnerScopedAndUsesStableCursorsAfterRecreation() {
        var history = history();
        String id = history.create(801, "新对话").id();
        assertThat(history.list(802)).noneMatch(row -> row.id().equals(id));
        assertThatThrownBy(() -> history.page(802, id, Long.MAX_VALUE, 2))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.AI_CONVERSATION_NOT_FOUND));
        assertThat(history.rename(801, id, "短途准备").title()).isEqualTo("短途准备");
        String first = key();
        history.start(801, id, first, "怎么准备");
        history.complete(801, id, first, AssistantHistory.Status.COMPLETED, "准备清单", null, null);
        String second = key();
        history.start(801, id, second, "还有什么");
        history.complete(801, id, second, AssistantHistory.Status.FAILED, "", null, "MODEL_ERROR");
        var recent = history().page(801, id, Long.MAX_VALUE, 2);
        assertThat(recent.messages()).extracting(AssistantHistory.Message::requestId).containsExactly(second, second);
        assertThat(recent.messages().get(1).error()).isEqualTo("MODEL_ERROR");
        assertThat(history().page(801, id, Long.parseLong(recent.before()), 2).messages())
                .extracting(AssistantHistory.Message::content).containsExactly("怎么准备", "准备清单");
        assertThat(history().context(801, id, Long.MAX_VALUE))
                .containsExactly(new AssistantMemory.Exchange("怎么准备", "准备清单"));
        assertThat(history().context(802, id, Long.MAX_VALUE)).isEmpty();
        history.delete(801, id);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_assistant_message WHERE conversation_id = ?",
                Integer.class, id)).isZero();
    }

    @Test
    void concurrentRequestsReserveOnlyOneTurnAndReplayTheSameId() throws Exception {
        var history = history();
        String id = history.create(801, "并发对话").id();
        String key = key();
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var first = pool.submit(() -> { start.await(); return history.start(801, id, key, "出行"); });
            var second = pool.submit(() -> { start.await(); return history().start(801, id, key, "出行"); });
            start.countDown();
            var results = List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertThat(results).extracting(AssistantHistory.Turn::replayed).containsExactlyInAnyOrder(true, false);
            assertThat(results.get(0).reply().id()).isEqualTo(results.get(1).reply().id());
            assertThatThrownBy(() -> history.start(801, id, key(), "并发不同请求"))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> history.start(801, id, key, "篡改原请求")).isInstanceOf(BusinessException.class);
            jdbc.update("UPDATE ai_assistant_message SET lease_expires_at = UTC_TIMESTAMP(6) WHERE id = ?",
                    results.get(0).reply().id());
            assertThat(history.start(801, id, key(), "故障后继续").replayed()).isFalse();
            assertThat(history.complete(801, id, key, AssistantHistory.Status.COMPLETED, "迟到结果", null, null).error())
                    .isEqualTo("EXPIRED");
        } finally {
            pool.shutdownNow();
        }
    }

    static AssistantHistory history() {
        return new AssistantHistory(jdbc, new DataSourceTransactionManager(dataSource));
    }

    static String key() {
        return UUID.randomUUID().toString();
    }
}
