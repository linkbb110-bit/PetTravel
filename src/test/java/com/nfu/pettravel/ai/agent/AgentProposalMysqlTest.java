package com.nfu.pettravel.ai.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.ai.RouteRecommendationResponse.Route;
import com.nfu.pettravel.exception.BusinessException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class AgentProposalMysqlTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");
    static JdbcTemplate jdbc;
    static AgentStore store;

    @BeforeAll
    static void migrate() {
        var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(source);
        Flyway.configure().dataSource(source).load().migrate();
        store = new AgentStore(jdbc, new ObjectMapper().findAndRegisterModules(), new DataSourceTransactionManager(source));
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role_type,status,create_time,update_time)
                VALUES (801,'agent-owner','fixture',0,1,UTC_TIMESTAMP(),UTC_TIMESTAMP()),
                       (802,'agent-other','fixture',0,1,UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """);
    }

    @Test
    void proposalIsDurableAndExclusiveToTheOwnerAndRevision() {
        String conversation = conversation();
        String request = key();
        var task = store.start(801, conversation, request, "计划").task();
        assertThat(store.start(801, conversation, request, "计划").acquired()).isFalse();
        assertThatThrownBy(() -> store.start(802, conversation, request, "计划")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> store.view(802, task.id())).isInstanceOf(BusinessException.class);
        var candidate = new Route("2", "广州路线", new BigDecimal("20.00"), "3",
                "2035-03-03T01:00:00Z", "2035-03-03T08:00:00Z", 4);
        store.issue(801, task, null, "55", "豆包", candidate, List.of());
        var view = store.view(801, task.id());
        assertThat(view.proposal().amount()).isEqualByComparingTo("20");
        assertThat(view.proposal().orderId()).isNull();
        assertThat(view.proposal().snapshot().stock()).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM appointment_order", Integer.class)).isZero();
        var next = store.revise(801, task.id(), task.revision());
        assertThat(next.task().revision()).isEqualTo(task.revision() + 1);
        assertThat(store.view(801, task.id()).proposal()).isNull();
        assertThat(jdbc.queryForObject("SELECT state FROM ai_agent_proposal WHERE id=?",
                String.class, view.proposal().id())).isEqualTo("REVOKED");
        assertThat(store.issue(801, task, null, "55", "豆包", candidate, List.of())).isFalse();
    }

    @Test
    void expiresInterruptedPlanningAndRejectsLateStepsAfterCancellation() {
        var task = store.start(801, conversation(), key(), "计划").task();
        jdbc.update("UPDATE ai_agent_task SET run_until=UTC_TIMESTAMP(6) WHERE id=?", task.id());
        assertThat(store.view(801, task.id()).task().state()).isEqualTo(AgentTypes.State.FAILED);
        var next = store.revise(801, task.id(), task.revision()).task();
        store.cancel(801, task.id(), next.revision());
        assertThat(store.record(801, next, new AgentTypes.Step(1, "test", "FINISHED", "迟到结果"))).isFalse();
        assertThat(store.view(801, task.id()).task().state()).isEqualTo(AgentTypes.State.CANCELLED);
    }

    private static String conversation() {
        String id = key();
        jdbc.update("""
                INSERT INTO ai_assistant_conversation (id,user_id,title,created_at,updated_at)
                VALUES (?,801,'出行助手',UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """, id);
        return id;
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }
}
