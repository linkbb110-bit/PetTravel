package com.nfu.pettravel.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.nfu.pettravel.exception.BusinessException;

@Testcontainers
class SupportTicketMigrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");

    @Test
    void installsDurableTicketsFromTheAgentBaseline() {
        var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(source).target("20261215.04").load().migrate();
        Flyway.configure().dataSource(source).load().migrate();
        var jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name IN ('support_ticket','support_tool_audit')
                """, String.class)).containsExactlyInAnyOrder("support_ticket", "support_tool_audit");
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role_type,status,create_time,update_time)
                VALUES(801,'support-user','fixture',0,1,UTC_TIMESTAMP(),UTC_TIMESTAMP()),
                      (802,'support-admin','fixture',1,1,UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """);
        var service = new SupportTickets(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var key = UUID.randomUUID();
        var ticket = tx.execute(status -> service.create(801, key, null, "退款咨询", "核对退款进度"));
        SupportTickets.Ticket duplicate = tx.execute(status -> service.create(801, key, null, "退款咨询", "核对退款进度"));
        assertThat(duplicate).isEqualTo(ticket);
        assertThat(service.mine(802, Long.MAX_VALUE)).isEmpty();
        assertThatThrownBy(() -> tx.execute(status -> service.create(801, key, null, "其他", "变更内容")))
                .isInstanceOf(BusinessException.class);
        assertThat(tx.execute(status -> service.reply(802, Long.parseLong(ticket.id()), "已核实")).reply())
                .isEqualTo("已核实");
        assertThat(service.mine(801, Long.MAX_VALUE)).singleElement()
                .extracting(SupportTickets.Ticket::state).isEqualTo("RESOLVED");
    }
}
