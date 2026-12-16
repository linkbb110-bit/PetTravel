package com.nfu.pettravel.member;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;
import com.nfu.pettravel.exception.BusinessException;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class MemberMigrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");

    @Test
    void upgradesOperationsBaselineAndInstallsPersonalDataTables() {
        var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(source).target("20261216.01").load().migrate();
        Flyway.configure().dataSource(source).load().migrate();
        var jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE()
                AND table_name IN ('user_favorite','member_file','member_notice','appointment_checkin','route_review')
                """, String.class)).containsExactlyInAnyOrder(
                "user_favorite", "member_file", "member_notice", "appointment_checkin", "route_review");
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role_type,status,create_time,update_time)
                VALUES (101,'member-owner','fixture',0,1,UTC_TIMESTAMP(),UTC_TIMESTAMP()),
                       (102,'member-other','fixture',0,1,UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """);
        jdbc.update("""
                INSERT INTO camp_route(id,title,price,total_stock,available_stock,status,create_time,update_time)
                VALUES (201,'用户已收藏路线',58,5,5,1,UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """);
        jdbc.update("""
                INSERT INTO appointment_order(id,user_id,pet_id,route_id,order_status,create_time,update_time)
                VALUES (301,101,401,201,3,UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """);
        var member = new MemberJourney(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.executeWithoutResult(status -> member.favorite(101, 201));
        tx.executeWithoutResult(status -> member.favorite(101, 201));
        assertThat(member.favorites(101, Long.MAX_VALUE)).hasSize(1);
        assertThat(member.favorites(102, Long.MAX_VALUE)).isEmpty();
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> member.review(102, 301, 5, "异主评价")))
                .isInstanceOf(BusinessException.class);
        tx.executeWithoutResult(status -> member.review(101, 301, 4, "已完成出行"));
        tx.executeWithoutResult(status -> member.review(101, 301, 5, "修改同一笔评价"));
        assertThat(member.routeReviews(201, Long.MAX_VALUE)).singleElement()
                .extracting(MemberJourney.Review::rating).isEqualTo(5);
        assertThatThrownBy(() -> MemberFiles.normalize(new MockMultipartFile("file", "forged.png", "image/png",
                "plain bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8)))).isInstanceOf(BusinessException.class);
    }
}
