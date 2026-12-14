package com.nfu.pettravel.migration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证场次扩展迁移在真实 MySQL 上的引导、历史兼容和约束。
 */
@Testcontainers
class RouteSessionMysqlMigrationTest {

    private static final String LEGACY_VERSION = "20261119.02";
    private static final String STAGE_A_VERSION = "20261211.03";
    private static final String SESSION_CUTOVER_VERSION = "20261211.99";
    private static final String TRADE_SCHEMA_VERSION = "20261213.03";
    private static final String LEGACY_ORDER_COLUMNS = """
            id, user_id, pet_id, route_id, order_status, pay_time, create_time, update_time, is_deleted
            """;
    private static final String ORDER_SNAPSHOT_COLUMNS = """
            session_id, order_amount, currency, session_starts_at, session_ends_at, route_title_snapshot
            """;

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("pettravel_migration_test")
            .withUsername("pettravel")
            .withPassword("pettravel");

    private DataSource dataSource;
    private JdbcTemplate jdbc;

    @BeforeEach
    void resetDatabase() {
        dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        // 仅清理本测试启动的一次性数据库，确保每条迁移路径从独立的表结构开始。
        flyway(STAGE_A_VERSION).clean();
    }

    @Test
    void shouldBootstrapEmptyDatabaseWithBaselineMigration() {
        assertThat(rowCount("information_schema.tables WHERE table_schema = DATABASE()")).isZero();

        Flyway migration = flyway(STAGE_A_VERSION);
        migration.migrate();

        assertThat(jdbc.queryForList("""
                SELECT version FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank
                """, String.class))
                .startsWith("1", "20260822.01")
                .contains(LEGACY_VERSION)
                .endsWith(STAGE_A_VERSION);
        assertThat(jdbc.queryForObject("""
                SELECT script FROM flyway_schema_history WHERE version = '1'
                """, String.class)).isEqualTo("B1__pettravel_initial_schema.sql");
        assertThat(rowCount("camp_route")).isZero();
        assertThat(rowCount("appointment_order")).isZero();
        assertThat(rowCount("route_session")).isZero();
        assertThat(rowCount("inventory_compensation_task")).isZero();
        assertThat(migration.migrate().migrationsExecuted).isZero();
    }

    @Test
    void shouldBootstrapTradeLedgerAndFixedDeadlineFromEmptyDatabase() {
        Flyway migration = flyway(TRADE_SCHEMA_VERSION);

        migration.migrate();

        assertThat(migration.info().current().getVersion().toString()).isEqualTo(TRADE_SCHEMA_VERSION);
        assertThat(jdbc.queryForObject("""
                SELECT datetime_precision FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'appointment_order'
                  AND column_name = 'payment_deadline_at_utc'
                """, Integer.class)).isZero();
        for (String table : List.of("payment_attempt", "refund_order", "trade_operation",
                "trade_fact_inbox", "trade_exception")) {
            assertThat(rowCount(table)).isZero();
        }
        assertThat(migration.migrate().migrationsExecuted).isZero();
    }

    @Test
    void shouldAddTradeLedgerAfterSessionCutoverWithoutInventingHistoricalPaymentData() {
        cutoverFlyway(SESSION_CUTOVER_VERSION, false).migrate();
        seedLegacyOrders();
        insertSession(101L, 1L);
        insertSessionOrder(12L, 20L, 31L, 1L, 101L, 0, 0);
        List<Map<String, Object>> originalOrders = legacyOrders();
        List<Map<String, Object>> originalSnapshots = jdbc.queryForList(
                "SELECT " + ORDER_SNAPSHOT_COLUMNS + " FROM appointment_order ORDER BY id");

        cutoverFlyway(TRADE_SCHEMA_VERSION, false).migrate();

        assertThat(legacyOrders()).isEqualTo(originalOrders);
        assertThat(jdbc.queryForList("SELECT " + ORDER_SNAPSHOT_COLUMNS + " FROM appointment_order ORDER BY id"))
                .isEqualTo(originalSnapshots);
        assertThat(jdbc.queryForList("""
                SELECT payment_deadline_at_utc, payment_policy, close_reason, applied_payment_id
                FROM appointment_order ORDER BY id
                """)).hasSize(3).allSatisfy(row -> assertThat(row.values()).hasSize(4).containsOnlyNulls());
        assertThat(rowCount("payment_attempt")).isZero();
        assertThat(rowCount("refund_order")).isZero();
        assertThat(orderUniqueIndexes()).doesNotContain("uk_order_user_route_active")
                .contains("uk_order_legacy_route_active", "uk_order_session_pet_active");
    }

    @Test
    void shouldAllowControlledOutOfOrderCutoverAfterAddingTradeLedgerToLegacyDatabase() {
        flyway(TRADE_SCHEMA_VERSION).migrate();
        seedLegacyOrders();
        List<Map<String, Object>> original = legacyOrders();
        assertThat(orderUniqueIndexes()).contains("uk_order_user_route_active");

        assertThat(cutoverFlyway(TRADE_SCHEMA_VERSION, true).migrate().migrationsExecuted).isEqualTo(1);

        assertThat(legacyOrders()).isEqualTo(original);
        assertThat(orderUniqueIndexes()).doesNotContain("uk_order_user_route_active")
                .contains("uk_order_legacy_route_active", "uk_order_session_pet_active");
        Flyway regularStartup = cutoverFlyway(TRADE_SCHEMA_VERSION, false);
        regularStartup.validate();
        assertThat(regularStartup.migrate().migrationsExecuted).isZero();
    }

    @Test
    void shouldEnforceOneActiveAttemptAndRefundAgainstItsOriginalPayment() {
        flyway(TRADE_SCHEMA_VERSION).migrate();
        insertRoute(1L);
        insertLegacyOrder(10L, 20L, 30L, 1L, 0);
        jdbc.update("""
                UPDATE appointment_order SET order_amount = 20.00, currency = 'CNY',
                    payment_policy = 'GATEWAY', payment_deadline_at_utc = '2026-12-01 02:05:00' WHERE id = 10
                """);
        insertPaymentAttempt(40L, "OPEN");
        assertThatThrownBy(() -> insertPaymentAttempt(41L, "UNKNOWN"))
                .hasMessageContaining("uk_payment_active_attempt");
        jdbc.update("UPDATE payment_attempt SET status = 'SUCCEEDED' WHERE id = 40");

        assertThatThrownBy(() -> insertRefundOrder(50L, 2001L))
                .hasMessageContaining("fk_refund_original_payment");
        insertRefundOrder(50L, 2000L);
        assertThatThrownBy(() -> insertRefundOrder(51L, 2000L))
                .hasMessageContaining("uk_refund_active_payment");
        assertThat(rowCount("refund_order")).isOne();
    }

    @Test
    void shouldBaselineExistingSchemaAtZeroAndPreserveLegacyOrders() {
        loadLegacySchema();
        seedLegacyOrders();
        List<Map<String, Object>> legacyRoutes = jdbc.queryForList("SELECT * FROM camp_route ORDER BY id");
        List<Map<String, Object>> legacyOrders = legacyOrders();

        flyway(STAGE_A_VERSION).migrate();

        assertThat(jdbc.queryForList("""
                SELECT version FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank
                """, String.class))
                .startsWith("0", "20260822.01")
                .contains(LEGACY_VERSION)
                .endsWith(STAGE_A_VERSION)
                .doesNotContain("1");
        assertThat(jdbc.queryForList("SELECT * FROM camp_route ORDER BY id")).isEqualTo(legacyRoutes);
        assertLegacyOrdersPreserved(legacyOrders);
    }

    @Test
    void shouldPreserveExistingFlywayHistoryAndLegacyInventoryTasks() {
        loadLegacySchema();
        seedLegacyOrders();
        flyway(LEGACY_VERSION).baseline();
        flyway(LEGACY_VERSION).migrate();
        jdbc.update("""
                INSERT INTO inventory_compensation_task
                    (id, order_id, route_id, task_type, task_status, next_retry_time, create_time, update_time)
                VALUES (30, 10, 1, 'BOOKING_ROLLBACK', 'PENDING',
                        '2026-12-01 04:00:00', '2026-12-01 02:00:00', '2026-12-01 03:00:00')
                """);
        List<Map<String, Object>> legacyOrders = legacyOrders();
        List<Map<String, Object>> history = jdbc.queryForList("""
                SELECT * FROM flyway_schema_history ORDER BY installed_rank
                """);
        List<Map<String, Object>> tasks = jdbc.queryForList("SELECT * FROM inventory_compensation_task");

        flyway(STAGE_A_VERSION).migrate();

        assertThat(jdbc.queryForList("""
                SELECT * FROM flyway_schema_history ORDER BY installed_rank LIMIT ?
                """, history.size())).isEqualTo(history);
        assertThat(jdbc.queryForList("""
                SELECT version FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank
                """, String.class)).endsWith(STAGE_A_VERSION).doesNotContain("1");
        assertLegacyOrdersPreserved(legacyOrders);
        assertThat(jdbc.queryForList("SELECT * FROM inventory_compensation_task"))
                .singleElement()
                .satisfies(task -> {
                    assertThat(task).containsAllEntriesOf(tasks.get(0));
                    assertThat(task).containsEntry("session_id", null);
                });
    }

    @Test
    void shouldEnforceSessionChecksAndRouteOwnership() {
        flyway(STAGE_A_VERSION).migrate();
        insertRoute(1L);
        insertRoute(2L);
        insertSession(101L, 1L);
        insertSession(102L, 1L);

        assertThat(rowCount("route_session WHERE route_id = 1 AND status = 0 AND inventory_ready = 0 AND version = 0"))
                .isEqualTo(2);
        assertThatThrownBy(() -> insertSession(103L, 999L)).hasMessageContaining("fk_session_route");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM camp_route WHERE id = 1"))
                .hasMessageContaining("fk_session_route");
        assertSessionUpdateRejected("ends_at = starts_at", "chk_session_schedule");
        assertSessionUpdateRejected("booking_deadline_at = ends_at", "chk_session_schedule");
        assertSessionUpdateRejected("price = -0.01", "chk_session_price");
        assertSessionUpdateRejected("available_stock = -1", "chk_session_stock");
        assertSessionUpdateRejected("available_stock = total_stock + 1", "chk_session_stock");
        assertSessionUpdateRejected("status = 5", "chk_session_status");
        assertSessionUpdateRejected("inventory_ready = 2", "chk_session_inventory_ready");

        assertThatThrownBy(() -> insertSessionOrder(10L, 20L, 30L, 2L, 101L, 0, 0))
                .hasMessageContaining("fk_order_session_route");
        assertThatThrownBy(() -> insertSessionOrder(10L, 20L, 30L, 1L, 999L, 0, 0))
                .hasMessageContaining("fk_order_session_route");
        insertSessionOrder(10L, 20L, 30L, 1L, 101L, 0, 0);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM route_session WHERE id = 101"))
                .hasMessageContaining("fk_order_session_route");
        assertThatThrownBy(() -> jdbc.update("UPDATE appointment_order SET order_amount = -0.01 WHERE id = 10"))
                .hasMessageContaining("chk_order_session_amount");
        assertThatThrownBy(() -> jdbc.update("UPDATE appointment_order SET currency = 'USD' WHERE id = 10"))
                .hasMessageContaining("chk_order_session_currency");
        assertThat(jdbc.queryForObject("SELECT order_amount FROM appointment_order WHERE id = 10", BigDecimal.class))
                .isEqualByComparingTo("12.34");
        assertThat(jdbc.queryForObject("SELECT session_starts_at FROM appointment_order WHERE id = 10",
                LocalDateTime.class)).isEqualTo("2027-01-10T01:00:00");

        insertSessionInventoryTask(30L, 999L, 1L, 101L);
        assertThat(jdbc.queryForObject("SELECT session_id FROM inventory_compensation_task WHERE id = 30", Long.class))
                .isEqualTo(101L);
        assertThatThrownBy(() -> insertSessionInventoryTask(31L, 999L, 1L, 101L))
                .hasMessageContaining("uk_inventory_task_order_type");
    }

    @Test
    void shouldEnforceSessionPetUniquenessIndependentlyOfUserRouteIndex() {
        flyway(STAGE_A_VERSION).migrate();
        insertRoute(1L);
        insertSession(101L, 1L);
        insertSession(102L, 1L);
        insertSessionOrder(10L, 20L, 30L, 1L, 101L, 3, 0);

        // 已完成订单不会占用旧索引，重复由场次索引拦截。
        for (int status : List.of(0, 1, 3)) {
            assertThatThrownBy(() -> insertSessionOrder(11L, 20L, 30L, 1L, 101L, status, 0))
                    .hasMessageContaining("uk_order_session_pet_active");
        }

        insertSessionOrder(12L, 20L, 30L, 1L, 102L, 3, 0);
        insertSessionOrder(13L, 20L, 31L, 1L, 101L, 3, 0);
        insertSessionOrder(14L, 20L, 30L, 1L, 101L, 2, 0);
        insertSessionOrder(15L, 20L, 30L, 1L, 101L, 2, 0);
        insertSessionOrder(16L, 20L, 30L, 1L, 101L, 0, 1);
        assertThat(rowCount("appointment_order")).isEqualTo(6);
    }

    @Test
    void shouldKeepOriginalGuardAndGiveLegacyOrdersTheirOwnUniqueIndex() {
        flyway(STAGE_A_VERSION).migrate();
        insertRoute(1L);
        insertSession(101L, 1L);
        insertLegacyOrder(10L, 20L, 30L, 1L, 0);
        assertThatThrownBy(() -> insertSessionOrder(11L, 20L, 31L, 1L, 101L, 0, 0))
                .hasMessageContaining("uk_order_user_route_active");

        // 两个索引都会拦截历史订单重复，只在测试库关闭原索引以单独验证新索引。
        jdbc.execute("ALTER TABLE appointment_order DROP INDEX uk_order_user_route_active");
        assertThatThrownBy(() -> insertLegacyOrder(12L, 20L, 31L, 1L, 1))
                .hasMessageContaining("uk_order_legacy_route_active");
        insertSessionOrder(11L, 20L, 31L, 1L, 101L, 0, 0);
        insertLegacyOrder(13L, 20L, 30L, 1L, 2);
        insertLegacyOrder(14L, 20L, 30L, 1L, 2);
        insertLegacyOrder(15L, 20L, 30L, 1L, 3);
        assertThat(rowCount("appointment_order")).isEqualTo(5);
    }

    @Test
    void shouldAddRefundUnfreezeAuditWithoutChangingExistingTradeRows() {
        cutoverFlyway(TRADE_SCHEMA_VERSION, false).migrate();
        seedLegacyOrders();
        insertPaymentAttempt(40L, "SUCCEEDED");
        insertRefundOrder(50L, 2000L);
        List<Map<String, Object>> paid = jdbc.queryForList("SELECT * FROM payment_attempt ORDER BY id");
        List<Map<String, Object>> before = jdbc.queryForList("""
                SELECT id, payment_id, amount_minor, status, provider_refunded_at_utc FROM refund_order ORDER BY id
                """);

        cutoverFlyway("20261213.04", false).migrate();
        assertThat(jdbc.queryForList("SELECT * FROM payment_attempt ORDER BY id")).isEqualTo(paid);
        assertThat(jdbc.queryForList("""
                SELECT id, payment_id, amount_minor, status, provider_refunded_at_utc FROM refund_order ORDER BY id
                """)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT unfrozen_at_utc FROM refund_order WHERE id = 50", LocalDateTime.class))
                .isNull();
        assertThat(rowCount("trade_action_audit")).isZero();
        assertThatThrownBy(() -> jdbc.update("""
                UPDATE refund_order SET unfrozen_at_utc = '2026-12-14 01:00:00' WHERE id = 50
                """)).hasMessageContaining("chk_refund_unfreeze_status");
    }

    private Flyway flyway(String target) {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .validateMigrationNaming(true)
                .cleanDisabled(false)
                .target(target)
                .load();
    }

    private Flyway cutoverFlyway(String target, boolean outOfOrder) {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration", "classpath:db/session-cutover")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .validateMigrationNaming(true)
                .outOfOrder(outOfOrder)
                .target(target)
                .load();
    }

    private List<String> orderUniqueIndexes() {
        return jdbc.queryForList("""
                SELECT DISTINCT index_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'appointment_order' AND non_unique = 0
                """, String.class);
    }

    private void insertPaymentAttempt(long id, String status) {
        jdbc.update("""
                INSERT INTO payment_attempt
                    (id, order_id, user_id, merchant_payment_no, provider_account, channel,
                     amount_minor, currency, status, idempotency_key, request_hash, create_time_utc, update_time_utc)
                VALUES (?, 10, 20, CONCAT('payment-', ?), 'rehearsal', 'MOCK',
                        2000, 'CNY', ?, CONCAT('request-', ?), REPEAT('1', 64),
                        '2026-12-01 02:00:00', '2026-12-01 02:00:00')
                """, id, id, status, id);
    }

    private void insertRefundOrder(long id, long amountMinor) {
        jdbc.update("""
                INSERT INTO refund_order
                    (id, order_id, payment_id, merchant_refund_no, provider_account, channel,
                     amount_minor, currency, status, requested_by, reason_code, idempotency_key, request_hash,
                     create_time_utc, update_time_utc)
                VALUES (?, 10, 40, CONCAT('refund-', ?), 'rehearsal', 'MOCK',
                        ?, 'CNY', 'REQUESTED', 20, 'CANCEL', CONCAT('request-', ?), REPEAT('1', 64),
                        '2026-12-01 02:00:00', '2026-12-01 02:00:00')
                """, id, id, amountMinor, id);
    }

    private void loadLegacySchema() {
        new ResourceDatabasePopulator(new ClassPathResource("mysql-baseline-schema.sql")).execute(dataSource);
    }

    private void seedLegacyOrders() {
        insertRoute(1L);
        insertLegacyOrder(10L, 20L, 30L, 1L, 1);
        jdbc.update("UPDATE appointment_order SET pay_time = '2026-12-01 04:00:00' WHERE id = 10");
        insertLegacyOrder(11L, 20L, 30L, 1L, 2);
    }

    private List<Map<String, Object>> legacyOrders() {
        return jdbc.queryForList("SELECT " + LEGACY_ORDER_COLUMNS + " FROM appointment_order ORDER BY id");
    }

    private void assertLegacyOrdersPreserved(List<Map<String, Object>> legacyOrders) {
        assertThat(legacyOrders()).isEqualTo(legacyOrders).hasSize(2);
        assertThat(jdbc.queryForList("SELECT " + ORDER_SNAPSHOT_COLUMNS + " FROM appointment_order"))
                .allSatisfy(order -> assertThat(order.values()).hasSize(6).containsOnlyNulls());
        assertThat(rowCount("route_session")).isZero();
    }

    private int rowCount(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private void assertSessionUpdateRejected(String assignment, String constraint) {
        assertThatThrownBy(() -> jdbc.update("UPDATE route_session SET " + assignment + " WHERE id = 101"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining(constraint);
    }

    private void insertRoute(long id) {
        jdbc.update("""
                INSERT INTO camp_route
                    (id, title, price, total_stock, available_stock, status, create_time, update_time)
                VALUES (?, 'Legacy route', 99.99, 10, 8, 1, '2026-12-01 02:00:00', '2026-12-01 03:00:00')
                """, id);
    }

    private void insertSession(long id, long routeId) {
        jdbc.update("""
                INSERT INTO route_session
                    (id, route_id, starts_at, ends_at, booking_deadline_at, price, total_stock, available_stock,
                     create_time, update_time)
                VALUES (?, ?, '2027-01-10 01:00:00', '2027-01-10 05:00:00', '2027-01-10 01:00:00',
                        12.34, 8, 8, '2026-12-01 02:00:00', '2026-12-01 02:00:00')
                """, id, routeId);
    }

    private void insertLegacyOrder(long id, long userId, long petId, long routeId, int status) {
        jdbc.update("""
                INSERT INTO appointment_order
                    (id, user_id, pet_id, route_id, order_status, create_time, update_time)
                VALUES (?, ?, ?, ?, ?, '2026-12-01 02:00:00', '2026-12-01 03:00:00')
                """, id, userId, petId, routeId, status);
    }

    private void insertSessionOrder(long id, long userId, long petId, long routeId, long sessionId,
                                    int status, int deleted) {
        jdbc.update("""
                INSERT INTO appointment_order
                    (id, user_id, pet_id, route_id, session_id, order_status, is_deleted,
                     order_amount, currency, session_starts_at, session_ends_at, route_title_snapshot,
                     create_time, update_time)
                VALUES (?, ?, ?, ?, ?, ?, ?, 12.34, 'CNY', '2027-01-10 01:00:00', '2027-01-10 05:00:00',
                        'Legacy route', '2026-12-01 02:00:00', '2026-12-01 03:00:00')
                """, id, userId, petId, routeId, sessionId, status, deleted);
    }

    private void insertSessionInventoryTask(long id, long orderId, long routeId, long sessionId) {
        jdbc.update("""
                INSERT INTO inventory_compensation_task
                    (id, order_id, route_id, session_id, task_type, task_status,
                     next_retry_time, create_time, update_time)
                VALUES (?, ?, ?, ?, 'BOOKING_ROLLBACK', 'PENDING',
                        '2026-12-01 04:00:00', '2026-12-01 02:00:00', '2026-12-01 03:00:00')
                """, id, orderId, routeId, sessionId);
    }
}
