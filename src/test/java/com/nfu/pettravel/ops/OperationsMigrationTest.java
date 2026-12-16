package com.nfu.pettravel.ops;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.nfu.pettravel.exception.BusinessException;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class OperationsMigrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");

    @Test
    void upgradesSupportBaselineAndInstallsOperationalAudit() {
        var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(source).target("20261215.05").load().migrate();
        Flyway.configure().dataSource(source).load().migrate();
        var jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name IN ('pet_qualification','operation_audit','operation_admin_guard')
                """, String.class)).containsExactlyInAnyOrder("pet_qualification", "operation_audit", "operation_admin_guard");
        jdbc.update("""
                INSERT INTO pet_info(id,user_id,name,breed,age,vaccine_status,create_time,update_time)
                VALUES (701,71,'测试宠物','犬',12,1,UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """);
        var audit = new OperationAudit(jdbc);
        var service = new PetQualifications(jdbc, audit);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        var first = transaction.execute(status -> service.submit(71, 701, "初次材料"));
        assertThat(jdbc.queryForObject("SELECT vaccine_status FROM pet_info WHERE id=701", Integer.class)).isZero();
        var latest = transaction.execute(status -> service.submit(71, 701, "更新材料"));
        assertThatThrownBy(() -> transaction.execute(status -> service.review(72, 701, first.revision(), true, "旧审核")))
                .isInstanceOf(BusinessException.class);
        var approved = transaction.execute(status -> service.review(72, 701, latest.revision(), true, "材料有效"));
        assertThat(approved.state()).isEqualTo("APPROVED");
        assertThat(jdbc.queryForObject("SELECT vaccine_status FROM pet_info WHERE id=701", Integer.class)).isEqualTo(1);
        assertThatThrownBy(() -> service.mine(72, 701)).isInstanceOf(BusinessException.class);
        assertThat(audit.recent(Long.MAX_VALUE)).singleElement().extracting(OperationAudit.Entry::action)
                .isEqualTo("PET_QUALIFICATION_APPROVE");
    }
}
