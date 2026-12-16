package com.nfu.pettravel.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.nfu.pettravel.PetTravelApplication;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.inventory.InventoryGateway;
import com.nfu.pettravel.mapper.AppointmentOrderMapper;
import com.nfu.pettravel.task.InventoryRecoveryTask;
import com.nfu.pettravel.task.OrderTimeoutTask;
import com.nfu.pettravel.utils.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes = {PetTravelApplication.class, OrderPaymentDeadlineMysqlRedisIntegrationTest.TimeFixture.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrderPaymentDeadlineMysqlRedisIntegrationTest {
    private static final long OWNER_ID = 8101L;
    private static final long OTHER_USER_ID = 8102L;
    private static final long PET_ID = 8111L;
    private static final int CAPACITY = 3;
    private static final Duration PAYMENT_WINDOW = Duration.ofMinutes(2);
    private static final Instant CREATED = Instant.parse("2026-01-01T01:00:00Z");
    private static final ZoneId ORDER_ZONE = ZoneId.of("Asia/Shanghai");
    private static final AtomicLong ROUTE_IDS = new AtomicLong(8000L);

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("pettravel_order_test")
            .withInitScript("mysql-baseline-schema.sql");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void configureIsolation(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", MYSQL::getDriverClassName);
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.flyway.baseline-on-migrate", () -> true);
        registry.add("spring.flyway.baseline-version", () -> "0");
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("pettravel.order.payment-timeout", () -> PAYMENT_WINDOW.toString());
        registry.add("pettravel.order.timeout-scan-initial-delay", () -> "3600000");
        registry.add("pettravel.inventory.recovery-initial-delay", () -> "3600000");
        registry.add("pettravel.inventory.reconcile-cron", () -> "-");
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private AppointmentOrderMapper orders;
    @Autowired private AppointmentOrderService payment;
    @Autowired private OrderCancellationService cancellation;
    @Autowired private BookingOrchestrator booking;
    @Autowired private OrderTimeoutTask timeout;
    @Autowired private InventoryRecoveryTask recovery;
    @Autowired private InventoryReconciliationService reconciliation;
    @Autowired private InventoryGateway inventory;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private TestRestTemplate http;
    @Autowired private JwtUtils jwt;
    @Autowired private AdjustableClock time;

    private long routeId;

    @BeforeEach
    void prepareOrderFixture() {
        time.set(CREATED);
        routeId = ROUTE_IDS.incrementAndGet();
        jdbc.update("DELETE FROM inventory_compensation_task");
        jdbc.update("DELETE FROM appointment_order");
        jdbc.update("DELETE FROM pet_info");
        jdbc.update("DELETE FROM camp_route");
        jdbc.update("DELETE FROM sys_user");
        jdbc.update("""
                INSERT INTO camp_route(id,title,price,total_stock,available_stock,version,status,create_time,update_time,is_deleted)
                VALUES(?,'Payment test route',20,?,?,0,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """, routeId, CAPACITY, CAPACITY);
        jdbc.update("""
                INSERT INTO pet_info(id,user_id,name,breed,age,vaccine_status,create_time,update_time,is_deleted)
                VALUES(?,?,'Mochi','Corgi',12,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """, PET_ID, OWNER_ID);
        insertUser(OWNER_ID);
        insertUser(OTHER_USER_ID);
        assertThat(reconciliation.reconcile(routeId)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1})
    void shouldEnforcePaymentDeadlineEvenBeforeAnyTimeoutScan(long secondsFromDeadline) {
        long orderId = bookAtFixtureTime();
        time.set(CREATED.plus(PAYMENT_WINDOW).plusSeconds(secondsFromDeadline));

        if (secondsFromDeadline < 0) {
            assertThat(payment.pay(orderId, OWNER_ID)).isTrue();
            assertStatus(orderId, OrderStatus.PAID);
        } else {
            assertThatThrownBy(() -> payment.pay(orderId, OWNER_ID))
                    .isInstanceOfSatisfying(BusinessException.class,
                            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.ORDER_STATUS_INVALID));
            assertStatus(orderId, OrderStatus.WAIT_PAY);
            assertThat(orders.selectById(orderId).getPayTime()).isNull();
        }
        assertStock(CAPACITY - 1, CAPACITY - 1);
        assertReleaseState(orderId, null);
    }

    @Test
    void shouldSnapshotRoutePriceAndFixedUtcDeadlineForNewRouteOrders() {
        long id = booking.book(OWNER_ID, routeId, PET_ID).orderId();
        jdbc.update("UPDATE camp_route SET price = 79 WHERE id = ?", routeId);

        assertThat(orders.selectById(id).getOrderAmount()).isEqualByComparingTo("20.00");
        assertThat(orders.selectById(id).getCurrency()).isEqualTo("CNY");
        assertThat(jdbc.queryForObject("SELECT payment_deadline_at_utc FROM appointment_order WHERE id = ?",
                LocalDateTime.class, id)).isEqualTo(LocalDateTime.ofInstant(CREATED.plus(PAYMENT_WINDOW), ZoneOffset.UTC));
        assertStock(CAPACITY - 1, CAPACITY - 1);
    }

    @Test
    void shouldContinueToCloseHistoricalPendingOrdersUsingLegacyTimeRule() {
        long id = bookAtFixtureTime();
        clearNewPaymentData(id);
        time.set(CREATED.plus(PAYMENT_WINDOW));

        assertThat(tryPay(id)).isFalse();
        timeout.cancelTimeoutOrders();

        assertReleasedOnce(id);
        assertThat(orders.selectById(id).getOrderAmount()).isNull();
        assertThat(jdbc.queryForObject("SELECT payment_deadline_at_utc FROM appointment_order WHERE id = ?",
                LocalDateTime.class, id)).isNull();
    }

    @Test
    void shouldUseEarlierStoredDeadlineEvenWhenCurrentWindowWouldAllowPayment() {
        long id = bookAtFixtureTime();
        Instant storedDeadline = CREATED.plusSeconds(30);
        jdbc.update("UPDATE appointment_order SET payment_deadline_at_utc = ? WHERE id = ?",
                LocalDateTime.ofInstant(storedDeadline, ZoneOffset.UTC), id);
        time.set(storedDeadline);

        assertThat(tryPay(id)).isFalse();
        timeout.cancelTimeoutOrders();

        assertReleasedOnce(id);
    }

    @Test
    void shouldPersistCreationTimeUsingTheOrderClockAtSecondPrecision() {
        time.set(CREATED.plusMillis(995));
        long orderId = booking.book(OWNER_ID, routeId, PET_ID).orderId();

        assertThat(orders.selectById(orderId).getCreateTime()).isEqualTo(LocalDateTime.ofInstant(CREATED, ORDER_ZONE));
    }

    @Test
    void shouldRejectExpiredPaymentWhenAutomaticClosureRunsConcurrently() throws Exception {
        long orderId = bookAtFixtureTime();
        time.set(CREATED.plus(PAYMENT_WINDOW));

        List<Boolean> outcomes = race(() -> tryPay(orderId), () -> runTimeoutScan());
        assertThat(outcomes.get(0)).isFalse();
        assertReleasedOnce(orderId);
    }

    @Test
    void shouldRejectPaymentWhenTheOrderLockWaitCrossesTheDeadline() throws Exception {
        long orderId = bookAtFixtureTime();
        time.set(CREATED.plus(PAYMENT_WINDOW).minusSeconds(1));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        AtomicReference<Future<Boolean>> attempt = new AtomicReference<>();
        try {
            new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
                jdbc.queryForObject("SELECT id FROM appointment_order WHERE id = ? FOR UPDATE", Long.class, orderId);
                attempt.set(executor.submit(() -> tryPay(orderId)));
                awaitSqlOnAnotherConnection("SELECT%order_status%FROM appointment_order%user_id%FOR UPDATE%");
                time.set(CREATED.plus(PAYMENT_WINDOW));
            });

            assertThat(attempt.get().get(10, TimeUnit.SECONDS)).isFalse();
            assertStatus(orderId, OrderStatus.WAIT_PAY);
            assertStock(CAPACITY - 1, CAPACITY - 1);
            assertReleaseState(orderId, null);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldAllowPaymentOneMicrosecondBeforeTheDeadline() {
        long orderId = bookAtFixtureTime();
        time.set(CREATED.plus(PAYMENT_WINDOW).minusNanos(1_000));

        assertThat(payment.pay(orderId, OWNER_ID)).isTrue();
        assertStatus(orderId, OrderStatus.PAID);
        assertThat(orders.selectById(orderId).getPayTime())
                .isEqualTo(LocalDateTime.ofInstant(CREATED.plus(PAYMENT_WINDOW).minusSeconds(1), ORDER_ZONE));
    }

    @Test
    void shouldLetExactlyOneOfPaymentAndActiveCancellationWin() throws Exception {
        long orderId = bookAtFixtureTime();
        time.set(CREATED.plus(PAYMENT_WINDOW).minusSeconds(1));

        List<Boolean> outcomes = race(() -> tryPay(orderId), () -> cancellation.cancel(orderId, OWNER_ID));
        assertThat(outcomes).containsExactlyInAnyOrder(true, false);
        if (outcomes.get(0)) {
            assertStatus(orderId, OrderStatus.PAID);
            assertStock(CAPACITY - 1, CAPACITY - 1);
            assertReleaseState(orderId, null);
        } else {
            assertReleasedOnce(orderId);
            assertThat(tryPay(orderId)).isFalse();
        }
    }

    @Test
    void shouldLetTheBeforeDeadlinePaymentWinWhileTheScannerWaitsForItsCommit() throws Exception {
        long orderId = bookAtFixtureTime();
        time.set(CREATED.plus(PAYMENT_WINDOW).minusSeconds(1));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        AtomicReference<Future<?>> scan = new AtomicReference<>();
        try {
            new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
                assertThat(payment.pay(orderId, OWNER_ID)).isTrue();
                time.set(CREATED.plus(PAYMENT_WINDOW));
                scan.set(executor.submit(timeout::cancelTimeoutOrders));
                awaitSqlOnAnotherConnection("UPDATE appointment_order%payment_deadline_at_utc%");
            });

            scan.get().get(10, TimeUnit.SECONDS);
            assertStatus(orderId, OrderStatus.PAID);
            assertStock(CAPACITY - 1, CAPACITY - 1);
            assertReleaseState(orderId, null);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldReleaseOnlyOnceWhenActiveCancellationAndTimeoutScanRace() throws Exception {
        long orderId = bookAtFixtureTime();
        time.set(CREATED.plus(PAYMENT_WINDOW));

        race(() -> cancellation.cancel(orderId, OWNER_ID), () -> runTimeoutScan());

        assertReleasedOnce(orderId);
    }

    @Test
    void shouldMakeConcurrentPaymentRetriesIdempotentAndLeavePaidOrderAlone() throws Exception {
        long orderId = bookAtFixtureTime();
        time.set(CREATED.plus(PAYMENT_WINDOW).minusSeconds(1));

        assertThat(race(Collections.nCopies(8, () -> tryPay(orderId)))).containsOnly(true);
        LocalDateTime originalPayTime = orders.selectById(orderId).getPayTime();
        assertThat(originalPayTime).isNotNull();

        time.set(CREATED.plus(PAYMENT_WINDOW).plusSeconds(1));
        timeout.cancelTimeoutOrders();
        assertThat(payment.pay(orderId, OWNER_ID)).isTrue();
        assertThat(orders.selectById(orderId).getPayTime()).isEqualTo(originalPayTime);
        assertStatus(orderId, OrderStatus.PAID);
        assertStock(CAPACITY - 1, CAPACITY - 1);
        assertReleaseState(orderId, null);
    }

    @Test
    void shouldCloseExpiredOrderOnceAcrossMultipleTimeoutScans() throws Exception {
        long orderId = bookAtFixtureTime();
        time.set(CREATED.plus(PAYMENT_WINDOW));

        race(Collections.nCopies(8, () -> runTimeoutScan()));

        assertReleasedOnce(orderId);
        assertThat(tryPay(orderId)).isFalse();
    }

    @Test
    void shouldNotCloseAnOrderBeforeTheDeadline() {
        long orderId = bookAtFixtureTime();
        time.set(CREATED.plus(PAYMENT_WINDOW).minusSeconds(1));

        timeout.cancelTimeoutOrders();

        assertStatus(orderId, OrderStatus.WAIT_PAY);
        assertStock(CAPACITY - 1, CAPACITY - 1);
        assertReleaseState(orderId, null);
    }

    @Test
    void shouldRecheckTheCutoffWhenWritingAutomaticClosure() {
        long orderId = bookAtFixtureTime();
        clearNewPaymentData(orderId);
        LocalDateTime oldCutoff = LocalDateTime.ofInstant(CREATED.minusSeconds(1), ORDER_ZONE);

        assertThat(cancellation.closeExpired(orderId, oldCutoff)).isFalse();
        assertStatus(orderId, OrderStatus.WAIT_PAY);
        assertStock(CAPACITY - 1, CAPACITY - 1);
        assertReleaseState(orderId, null);
    }

    @Test
    void shouldRecheckTheFixedCutoffWhenWritingAutomaticClosure() {
        long orderId = bookAtFixtureTime();
        LocalDateTime beforeDeadline = LocalDateTime.ofInstant(
                CREATED.plus(PAYMENT_WINDOW).minusSeconds(1), ZoneOffset.UTC);

        assertThat(cancellation.closeExpiredFixed(orderId, beforeDeadline)).isFalse();
        assertStatus(orderId, OrderStatus.WAIT_PAY);
        assertStock(CAPACITY - 1, CAPACITY - 1);
        assertReleaseState(orderId, null);
    }

    @Test
    void shouldAcknowledgeARetryAfterThePaidOrderWasCompleted() {
        long orderId = bookAtFixtureTime();
        assertThat(payment.pay(orderId, OWNER_ID)).isTrue();
        assertThat(payment.complete(orderId)).isTrue();
        LocalDateTime originalPayTime = orders.selectById(orderId).getPayTime();
        time.set(CREATED.plus(PAYMENT_WINDOW));

        assertThat(payment.pay(orderId, OWNER_ID)).isTrue();
        assertStatus(orderId, OrderStatus.COMPLETED);
        assertThat(orders.selectById(orderId).getPayTime()).isEqualTo(originalPayTime);
        assertStock(CAPACITY - 1, CAPACITY - 1);
    }

    @Test
    void shouldRollbackStatusWhenMysqlCannotRestoreCapacity() {
        long orderId = bookAtFixtureTime();
        jdbc.update("UPDATE camp_route SET total_stock = available_stock WHERE id = ?", routeId);

        assertThatThrownBy(() -> cancellation.cancel(orderId, OWNER_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.INVENTORY_OPERATION_FAILED));

        assertStatus(orderId, OrderStatus.WAIT_PAY);
        assertStock(CAPACITY - 1, CAPACITY - 1);
        assertReleaseState(orderId, null);
    }

    @Test
    void shouldNotReleaseRedisWhenTheEnclosingTransactionRollsBack() {
        long orderId = bookAtFixtureTime();

        new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
            assertThat(cancellation.cancel(orderId, OWNER_ID)).isTrue();
            assertStock(CAPACITY, CAPACITY - 1);
            assertReleaseState(orderId, "PENDING");
            transaction.setRollbackOnly();
        });

        assertStatus(orderId, OrderStatus.WAIT_PAY);
        assertStock(CAPACITY - 1, CAPACITY - 1);
        assertReleaseState(orderId, null);
    }

    @Test
    void shouldReleaseRedisAndPersistAcknowledgementAfterTheEnclosingTransactionCommits() {
        long orderId = bookAtFixtureTime();

        new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
            assertThat(cancellation.cancel(orderId, OWNER_ID)).isTrue();
            assertStock(CAPACITY, CAPACITY - 1);
            assertReleaseState(orderId, "PENDING");
        });

        assertReleasedOnce(orderId);
    }

    @Test
    void shouldNotReleaseRedisWhenOnlyTheCancellationSavepointRollsBack() {
        long orderId = bookAtFixtureTime();
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);

        new TransactionTemplate(transactions).executeWithoutResult(outer ->
                nested.executeWithoutResult(savepoint -> {
                    assertThat(cancellation.cancel(orderId, OWNER_ID)).isTrue();
                    assertStock(CAPACITY, CAPACITY - 1);
                    assertReleaseState(orderId, "PENDING");
                    savepoint.setRollbackOnly();
                }));

        assertStatus(orderId, OrderStatus.WAIT_PAY);
        assertStock(CAPACITY - 1, CAPACITY - 1);
        assertReleaseState(orderId, null);
    }

    @Test
    void shouldRecoverRedisAfterCloseWhenImmediateReleaseIsBlocked() {
        long orderId = bookAtFixtureTime();
        time.set(CREATED.plus(PAYMENT_WINDOW));
        String token = inventory.tryAcquireReconciliationLock(routeId);
        assertThat(token).isNotNull();
        try {
            timeout.cancelTimeoutOrders();
            assertStatus(orderId, OrderStatus.CANCELLED);
            assertStock(CAPACITY, CAPACITY - 1);
            assertReleaseState(orderId, "PENDING");
        } finally {
            inventory.releaseReconciliationLock(routeId, token);
        }

        // 确保任务已到重试时点，避免 DATETIME 舍入造成即时扫描提前。
        jdbc.update("""
                UPDATE inventory_compensation_task SET next_retry_time = ?
                WHERE order_id = ? AND task_type = 'ORDER_RELEASE'
                """, LocalDateTime.ofInstant(CREATED, ORDER_ZONE), orderId);
        recovery.retryDurableTasks();
        assertReleasedOnce(orderId);
        assertThat(reconciliation.reconcile(routeId)).isTrue();
        recovery.retryDurableTasks();
        assertReleasedOnce(orderId);
    }

    @Test
    void shouldKeepThePaymentHttpContractForOwnersRetriesAndOtherUsers() {
        long orderId = bookAtFixtureTime();
        assertHttpPayment(orderId, OTHER_USER_ID, HttpStatus.CONFLICT, ErrorCode.ORDER_STATUS_INVALID.getCode());
        assertStatus(orderId, OrderStatus.WAIT_PAY);

        time.set(CREATED.plus(PAYMENT_WINDOW).minusSeconds(1));
        assertHttpPayment(orderId, OWNER_ID, HttpStatus.OK, 0);
        assertHttpPayment(orderId, OTHER_USER_ID, HttpStatus.CONFLICT, ErrorCode.ORDER_STATUS_INVALID.getCode());
        time.set(CREATED.plus(PAYMENT_WINDOW));
        assertHttpPayment(orderId, OWNER_ID, HttpStatus.OK, 0);
        assertStatus(orderId, OrderStatus.PAID);
        assertStock(CAPACITY - 1, CAPACITY - 1);
        assertReleaseState(orderId, null);
    }

    @Test
    void shouldRejectExpiredPaymentOverHttpWhileTheOrderStillAwaitsTheScanner() {
        long orderId = bookAtFixtureTime();
        time.set(CREATED.plus(PAYMENT_WINDOW));

        assertHttpPayment(orderId, OWNER_ID, HttpStatus.CONFLICT, ErrorCode.ORDER_STATUS_INVALID.getCode());
        assertStatus(orderId, OrderStatus.WAIT_PAY);
        assertStock(CAPACITY - 1, CAPACITY - 1);
    }

    private void insertUser(long id) {
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role_type,status,create_time,update_time,is_deleted)
                VALUES(?,?,'unused-in-jwt-test',0,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """, id, "order-user-" + id);
    }

    /**
     * 真实预约走 Redis 和 MySQL。固定历史订单的创建时间后再测试临界时刻。
     */
    private long bookAtFixtureTime() {
        long id = booking.book(OWNER_ID, routeId, PET_ID).orderId();
        jdbc.update("UPDATE appointment_order SET create_time = ? WHERE id = ?",
                LocalDateTime.ofInstant(CREATED, ORDER_ZONE), id);
        return id;
    }

    private void clearNewPaymentData(long id) {
        jdbc.update("""
                UPDATE appointment_order
                SET payment_deadline_at_utc = NULL, payment_policy = NULL, order_amount = NULL, currency = NULL
                WHERE id = ?
                """, id);
    }

    private boolean tryPay(long id) {
        try {
            return payment.pay(id, OWNER_ID);
        } catch (BusinessException exception) {
            assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.ORDER_STATUS_INVALID);
            return false;
        }
    }

    private boolean runTimeoutScan() {
        timeout.cancelTimeoutOrders();
        return true;
    }

    private void assertHttpPayment(long id, long userId, HttpStatus expectedStatus, int expectedCode) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwt.generateToken(userId, "order-user-" + userId, UserRole.USER, 0L));
        ResponseEntity<JsonNode> response = http.postForEntity("/api/order/{id}/pay",
                new HttpEntity<>(headers), JsonNode.class, id);
        assertThat(response.getStatusCode()).isEqualTo(expectedStatus);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().path("code").asInt()).isEqualTo(expectedCode);
        assertThat(response.getBody().path("data").isNull()).isTrue();
    }

    private void assertReleasedOnce(long id) {
        assertStatus(id, OrderStatus.CANCELLED);
        assertStock(CAPACITY, CAPACITY);
        assertReleaseState(id, "SUCCEEDED");
        assertThat(inventory.releaseOrder(routeId, id, 1)).isFalse();
        assertStock(CAPACITY, CAPACITY);
    }

    private void assertStatus(long id, OrderStatus status) {
        assertThat(orders.selectById(id).getOrderStatus()).isEqualTo(status);
    }

    private void assertStock(int mysqlStock, long redisStock) {
        assertThat(jdbc.queryForObject("SELECT available_stock FROM camp_route WHERE id = ?",
                Integer.class, routeId)).isEqualTo(mysqlStock);
        assertThat(inventory.getStock(routeId)).isEqualTo(redisStock);
    }

    private void assertReleaseState(long id, String expected) {
        List<String> states = jdbc.queryForList("""
                SELECT task_status FROM inventory_compensation_task
                WHERE order_id = ? AND task_type = 'ORDER_RELEASE'
                """, String.class, id);
        if (expected == null) {
            assertThat(states).isEmpty();
        } else {
            assertThat(states).containsExactly(expected);
        }
    }

    private List<Boolean> race(Callable<Boolean> first, Callable<Boolean> second) throws Exception {
        return race(List.of(first, second));
    }

    private void awaitSqlOnAnotherConnection(String sqlPattern) {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < limit) {
            Integer waiting = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.PROCESSLIST
                    WHERE ID <> CONNECTION_ID() AND INFO LIKE ?
                    """, Integer.class, sqlPattern);
            if (waiting != null && waiting > 0) {
                return;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(20);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while observing MySQL order row lock", interrupted);
            }
        }
        throw new AssertionError("No concurrent MySQL statement matched " + sqlPattern);
    }

    private List<Boolean> race(List<Callable<Boolean>> operations) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(operations.size());
        CountDownLatch ready = new CountDownLatch(operations.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (Callable<Boolean> operation : operations) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Concurrent test did not start");
                    }
                    return operation.call();
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Boolean> outcomes = new ArrayList<>();
            for (Future<Boolean> future : futures) {
                outcomes.add(future.get(20, TimeUnit.SECONDS));
            }
            return outcomes;
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @TestConfiguration
    static class TimeFixture {
        @Bean
        AdjustableClock adjustableOrderClock() {
            return new AdjustableClock(new AtomicReference<>(CREATED), ORDER_ZONE);
        }
    }

    static final class AdjustableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        AdjustableClock(AtomicReference<Instant> current, ZoneId zone) {
            this.current = current;
            this.zone = zone;
        }

        void set(Instant newInstant) {
            current.set(newInstant);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId newZone) {
            return new AdjustableClock(current, newZone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
