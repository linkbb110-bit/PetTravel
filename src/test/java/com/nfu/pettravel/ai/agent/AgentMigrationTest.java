package com.nfu.pettravel.ai.agent;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class AgentMigrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");

    @Test
    void upgradesExistingAssistantWithoutReplacingHistory() {
        var dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).target("20261215.03").load().migrate();
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role_type,status,create_time,update_time)
                VALUES(801,'migration-agent-owner','fixture',0,1,UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """);
        jdbc.update("""
                INSERT INTO ai_assistant_conversation(id,user_id,title,created_at,updated_at)
                VALUES ('a0010000-0000-0000-0000-a00200000000',801,'已有会话',UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """);
        Flyway.configure().dataSource(dataSource).load().migrate();
        assertThat(jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name LIKE 'ai_agent_%'
                """, String.class)).containsExactlyInAnyOrder("ai_agent_task", "ai_agent_step", "ai_agent_proposal");
        assertThat(jdbc.queryForObject("SELECT title FROM ai_assistant_conversation WHERE user_id=801", String.class))
                .isEqualTo("已有会话");
    }
}
