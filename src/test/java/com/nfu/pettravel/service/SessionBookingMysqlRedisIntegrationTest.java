package com.nfu.pettravel.service;

import com.nfu.pettravel.PetTravelApplication;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.RouteSessionStatus;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.inventory.InventoryGateway;
import com.nfu.pettravel.inventory.SessionInventoryGateway;
import com.nfu.pettravel.task.InventoryRecoveryTask;
import com.nfu.pettravel.task.OrderTimeoutTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
@SpringBootTest(classes = {PetTravelApplication.class, SessionBookingMysqlRedisIntegrationTest.TimeFixture.class},
        properties = {
                "spring.flyway.enabled=true",
                "spring.flyway.baseline-on-migrate=true",
                "spring.flyway.baseline-version=0",
                "spring.flyway.locations=classpath:db/migration,classpath:db/session-cutover",
                "pettravel.sessions.booking-mode=SESSION",
                "pettravel.order.timeout-scan-initial-delay=3600000",
                "pettravel.inventory.recovery-initial-delay=3600000",
                "pettravel.inventory.reconcile-cron=-"
        })
class SessionBookingMysqlRedisIntegrationTest {
    private static final long OWNER_ID = 12_001L;
    private static final long PET_ID = 12_101L;
    private static final long OTHER_PET_ID = 12_102L;
    private static final int LEGACY_CAPACITY = 11;
    private static final BigDecimal SESSION_PRICE = new BigDecimal("38.50");
    private static final String ROUTE_TITLE = "Forest walk";
    private static final Instant BOOKED_AT = Instant.parse("2035-03-01T00:00:00Z");
    private static final LocalDateTime BOOKING_DEADLINE = LocalDateTime.parse("2035-03-02T00:00:00");
    private static final LocalDateTime FIRST_START = LocalDateTime.parse("2035-03-03T01:00:00");
    private static final LocalDateTime FIRST_END = LocalDateTime.parse("2035-03-03T03:00:00");
    private static final Duration PAYMENT_TIMEOUT = Duration.ofMinutes(2);
    private static final AtomicLong ROUTE_IDS = new AtomicLong(20_000L);

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("pettravel_session_booking_test")
            .withInitScript("mysql-baseline-schema.sql");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void configureContainers(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", MYSQL::getDriverClassName);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("pettravel.order.payment-timeout", PAYMENT_TIMEOUT::toString);
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private StringRedisTemplate redis;
    @Autowired private AdjustableClock time;
    @Autowired private SessionBookingService booking;
    @Autowired private AppointmentOrderService orders;
    @Autowired private OrderCancellationService cancellation;
    @Autowired private OrderTimeoutTask timeout;
    @Autowired private InventoryRecoveryTask recovery;
    @Autowired private SessionInventoryGateway sessionInventory;
    @Autowired private SessionInventoryReconciliationService sessionReconciliation;
    @Autowired private InventoryReconciliationService legacyReconciliation;

    private long routeId;
    private long firstSessionId;
    private long secondSessionId;
    private long otherRouteId;

    @BeforeEach
    void prepareFixture() {
        time.set(BOOKED_AT);
        routeId = ROUTE_IDS.getAndAdd(10);
        // Equal IDs make any interchange between legacy route and session keys observable.
        firstSessionId = routeId;
        secondSessionId = routeId + 1;
        otherRouteId = routeId + 2;
        jdbc.update("DELETE FROM inventory_compensation_task");
        jdbc.update("DELETE FROM appointment_order");
        jdbc.update("DELETE FROM route_session");
        jdbc.update("DELETE FROM camp_route");
        jdbc.update("DELETE FROM pet_info");
        jdbc.update("DELETE FROM sys_user");
        insertRoute(routeId);
        insertUser(OWNER_ID);
        insertPet(OWNER_ID, PET_ID);
        insertPet(OWNER_ID, OTHER_PET_ID);
        assertThat(legacyReconciliation.reconcile(routeId)).isTrue();
    }

    @Test
    void stocksEachSessionIndependentlyEvenWhenASessionIdEqualsItsRouteId() {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        addSession(secondSessionId, routeId, FIRST_END, FIRST_END.plusHours(2), 3);

        SessionBookingService.Booked first = booking.book(OWNER_ID, firstSessionId, PET_ID);
        assertThat(first.sessionId()).isEqualTo(firstSessionId);
        assertThat(first.remainingStock()).isEqualTo(1);
        assertThat(first.orderStatus()).isEqualTo(OrderStatus.WAIT_PAY);
        assertSessionStock(firstSessionId, 1, 1);
        assertSessionStock(secondSessionId, 3, 3);
        assertLegacyStock(LEGACY_CAPACITY);

        SessionBookingService.Booked second = booking.book(OWNER_ID, secondSessionId, OTHER_PET_ID);
        assertThat(second.sessionId()).isEqualTo(secondSessionId);
        assertThat(second.remainingStock()).isEqualTo(2);
        assertSessionStock(firstSessionId, 1, 1);
        assertSessionStock(secondSessionId, 2, 2);
        assertLegacyStock(LEGACY_CAPACITY);
    }

    @Test
    void refusesToOversellUnderConcurrentDemand() throws Exception {
        int capacity = 6;
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, capacity);
        List<Callable<ErrorCode>> requests = new ArrayList<>();
        for (long offset = 0; offset < 20; offset++) {
            long userId = 13_001L + offset;
            long petId = 14_001L + offset;
            insertUser(userId);
            insertPet(userId, petId);
            requests.add(() -> attemptBooking(userId, firstSessionId, petId));
        }

        List<ErrorCode> outcomes = race(requests);

        assertThat(outcomes.stream().filter(code -> code == null)).hasSize(capacity);
        assertThat(outcomes.stream().filter(code -> code != null))
                .hasSize(14)
                .containsOnly(ErrorCode.STOCK_INSUFFICIENT);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM appointment_order
                WHERE session_id = ? AND order_status = 0
                """, Integer.class, firstSessionId)).isEqualTo(capacity);
        assertSessionStock(firstSessionId, 0, 0);
        assertLegacyStock(LEGACY_CAPACITY);
    }

    @Test
    void permitsOnlyOneConcurrentBookingForTheSamePetAndSession() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 3);

        List<ErrorCode> outcomes = race(List.of(
                () -> attemptBooking(OWNER_ID, firstSessionId, PET_ID),
                () -> attemptBooking(OWNER_ID, firstSessionId, PET_ID)));

        assertThat(outcomes).containsExactlyInAnyOrder(null, ErrorCode.DUPLICATE_BOOKING);
        assertThat(orders.listOwnedOrders(OWNER_ID, null)).hasSize(1);
        assertSessionStock(firstSessionId, 2, 2);
    }

    @Test
    void permitsOnlyOneConcurrentBookingForTheSamePetInOverlappingSessionsOnDifferentRoutes() throws Exception {
        insertRoute(otherRouteId);
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        addSession(secondSessionId, otherRouteId, FIRST_START.plusHours(1), FIRST_END.plusHours(1), 2);

        List<ErrorCode> outcomes = race(List.of(
                () -> attemptBooking(OWNER_ID, firstSessionId, PET_ID),
                () -> attemptBooking(OWNER_ID, secondSessionId, PET_ID)));

        assertThat(outcomes).containsExactlyInAnyOrder(null, ErrorCode.DUPLICATE_BOOKING);
        List<AppointmentOrder> history = orders.listOwnedOrders(OWNER_ID, null);
        assertThat(history).hasSize(1);
        long selected = orders.getById(history.get(0).getId()).getSessionId();
        long rejected = selected == firstSessionId ? secondSessionId : firstSessionId;
        assertSessionStock(selected, 1, 1);
        assertSessionStock(rejected, 2, 2);
    }

    @Test
    void permitsTheSamePetInAdjacentSessions() {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        addSession(secondSessionId, routeId, FIRST_END, FIRST_END.plusHours(2), 2);

        long firstOrder = booking.book(OWNER_ID, firstSessionId, PET_ID).orderId();
        long secondOrder = booking.book(OWNER_ID, secondSessionId, PET_ID).orderId();

        assertThat(orders.getById(firstOrder).getSessionId()).isEqualTo(firstSessionId);
        assertThat(orders.getById(secondOrder).getSessionId()).isEqualTo(secondSessionId);
        assertSessionStock(firstSessionId, 1, 1);
        assertSessionStock(secondSessionId, 1, 1);
    }

    @Test
    void permitsDifferentPetsFromTheSameAccountInOneSession() {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);

        booking.book(OWNER_ID, firstSessionId, PET_ID);
        booking.book(OWNER_ID, firstSessionId, OTHER_PET_ID);

        assertThat(orders.listOwnedOrders(OWNER_ID, null)).extracting(AppointmentOrder::getPetId)
                .containsExactlyInAnyOrder(PET_ID, OTHER_PET_ID);
        assertSessionStock(firstSessionId, 0, 0);
    }

    @Test
    void timesOutOnlyUnpaidOrdersAndReturnsStockToTheirSession() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        addSession(secondSessionId, routeId, FIRST_END, FIRST_END.plusHours(2), 3);
        long paidId = booking.book(OWNER_ID, firstSessionId, PET_ID).orderId();
        long expiredId = booking.book(OWNER_ID, secondSessionId, OTHER_PET_ID).orderId();
        time.set(BOOKED_AT.plus(PAYMENT_TIMEOUT).minusSeconds(1));
        assertThat(orders.pay(paidId, OWNER_ID)).isTrue();
        time.set(BOOKED_AT.plus(PAYMENT_TIMEOUT));

        race(List.of(
                () -> {
                    assertRejected(ErrorCode.ORDER_STATUS_INVALID, () -> orders.pay(expiredId, OWNER_ID));
                    return null;
                },
                () -> {
                    timeout.cancelTimeoutOrders();
                    return null;
                }));

        assertThat(orders.getById(paidId).getOrderStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(orders.getById(expiredId).getOrderStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(orders.getById(expiredId).getPayTime()).isNull();
        assertThat(releaseStates(paidId)).isEmpty();
        assertThat(releaseStates(expiredId)).containsExactly(new ReleaseState(secondSessionId, "SUCCEEDED"));
        assertSessionStock(firstSessionId, 1, 1);
        assertSessionStock(secondSessionId, 3, 3);
        assertLegacyStock(LEGACY_CAPACITY);
    }

    @Test
    void preservesHistoricalNullsAndReleasesLegacyOrdersThroughTheRouteInventory() {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        long historicalId = 15_001L;
        int legacyAvailable = LEGACY_CAPACITY - 1;
        jdbc.update("UPDATE camp_route SET available_stock = ? WHERE id = ?", legacyAvailable, routeId);
        jdbc.update("""
                INSERT INTO appointment_order
                    (id, user_id, pet_id, route_id, order_status, create_time, update_time, is_deleted)
                VALUES (?, ?, ?, ?, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, historicalId, OWNER_ID, PET_ID, routeId);
        assertThat(legacyReconciliation.reconcile(routeId)).isTrue();

        booking.book(OWNER_ID, firstSessionId, OTHER_PET_ID);
        assertLegacyStock(legacyAvailable);
        AppointmentOrder historical = orders.getById(historicalId);
        assertThat(historical.getSessionId()).isNull();
        assertThat(historical.getOrderAmount()).isNull();
        assertThat(historical.getCurrency()).isNull();
        assertThat(historical.getSessionStartsAt()).isNull();
        assertThat(historical.getSessionEndsAt()).isNull();
        assertThat(historical.getRouteTitleSnapshot()).isNull();

        assertThat(cancellation.cancel(historicalId, OWNER_ID)).isTrue();

        assertThat(orders.getById(historicalId).getOrderStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(releaseStates(historicalId)).containsExactly(new ReleaseState(null, "SUCCEEDED"));
        assertSessionStock(firstSessionId, 1, 1);
        assertLegacyStock(LEGACY_CAPACITY);
    }

    @Test
    void retriesADurableSessionReleaseAfterTheRedisReconciliationLockClears() {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        long orderId = booking.book(OWNER_ID, firstSessionId, PET_ID).orderId();
        InventoryGateway gateway = sessionInventory.gateway();
        String token = gateway.tryAcquireReconciliationLock(firstSessionId);
        assertThat(token).isNotNull();
        try {
            assertThat(cancellation.cancel(orderId, OWNER_ID)).isTrue();
            assertThat(orders.getById(orderId).getOrderStatus()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(releaseStates(orderId)).containsExactly(new ReleaseState(firstSessionId, "PENDING"));
            assertSessionStock(firstSessionId, 2, 1);
            assertLegacyStock(LEGACY_CAPACITY);
        } finally {
            gateway.releaseReconciliationLock(firstSessionId, token);
        }

        jdbc.update("""
                UPDATE inventory_compensation_task SET next_retry_time = '2000-01-01 00:00:00'
                WHERE order_id = ? AND task_type = 'ORDER_RELEASE'
                """, orderId);
        recovery.retryDurableTasks();

        assertThat(releaseStates(orderId)).containsExactly(new ReleaseState(firstSessionId, "SUCCEEDED"));
        assertSessionStock(firstSessionId, 2, 2);

        assertThat(redis.delete(sessionStockKey(firstSessionId))).isTrue();
        assertThat(sessionReconciliation.reconcile(firstSessionId)).isTrue();
        recovery.retryDurableTasks();
        assertThat(releaseStates(orderId)).containsExactly(new ReleaseState(firstSessionId, "SUCCEEDED"));
        assertSessionStock(firstSessionId, 2, 2);
        assertLegacyStock(LEGACY_CAPACITY);
    }

    @Test
    void preservesBookedPriceTitleAndDatesFollowingCatalogEdits() {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 3);
        SessionBookingService.Booked original = booking.book(OWNER_ID, firstSessionId, PET_ID);
        assertThat(original.amount()).isEqualByComparingTo(SESSION_PRICE);
        assertThat(original.currency()).isEqualTo("CNY");
        BigDecimal changedPrice = new BigDecimal("64.25");
        LocalDateTime changedStart = FIRST_START.plusDays(2);
        LocalDateTime changedEnd = FIRST_END.plusDays(2);
        jdbc.update("UPDATE camp_route SET title = 'Renamed route', price = 900 WHERE id = ?", routeId);
        jdbc.update("UPDATE route_session SET price = ?, starts_at = ?, ends_at = ? WHERE id = ?",
                changedPrice, changedStart, changedEnd, firstSessionId);

        SessionBookingService.Booked next = booking.book(OWNER_ID, firstSessionId, OTHER_PET_ID);
        assertThat(next.amount()).isEqualByComparingTo(changedPrice);
        assertSnapshot(orders.getById(original.orderId()), SESSION_PRICE, ROUTE_TITLE, FIRST_START, FIRST_END);
        assertSnapshot(orders.getById(next.orderId()), changedPrice, "Renamed route", changedStart, changedEnd);
    }

    @ParameterizedTest
    @EnumSource(value = RouteSessionStatus.class, names = {"SALES_STOPPED", "CANCELLED"})
    void rejectsBookingsWhenSessionSalesAreStoppedOrCancelled(RouteSessionStatus state) {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        jdbc.update("UPDATE route_session SET status = ? WHERE id = ?", state.getCode(), firstSessionId);

        assertRejected(ErrorCode.ROUTE_UNAVAILABLE, () -> booking.book(OWNER_ID, firstSessionId, PET_ID));

        assertThat(orders.listOwnedOrders(OWNER_ID, null)).isEmpty();
        assertSessionStock(firstSessionId, 2, 2);
    }

    @Test
    void rejectsBookingAtTheUtcCutoff() {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        time.set(BOOKING_DEADLINE.toInstant(ZoneOffset.UTC).minusSeconds(1));
        booking.book(OWNER_ID, firstSessionId, PET_ID);
        time.set(BOOKING_DEADLINE.toInstant(ZoneOffset.UTC));

        assertRejected(ErrorCode.ROUTE_UNAVAILABLE, () -> booking.book(OWNER_ID, firstSessionId, OTHER_PET_ID));

        assertThat(orders.listOwnedOrders(OWNER_ID, null)).hasSize(1);
        assertSessionStock(firstSessionId, 1, 1);
    }

    @Test
    void rejectsBookingForAnOfflineRoute() {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        jdbc.update("UPDATE camp_route SET status = 0 WHERE id = ?", routeId);

        assertRejected(ErrorCode.ROUTE_UNAVAILABLE, () -> booking.book(OWNER_ID, firstSessionId, PET_ID));

        assertThat(orders.listOwnedOrders(OWNER_ID, null)).isEmpty();
        assertSessionStock(firstSessionId, 2, 2);
        assertLegacyStock(LEGACY_CAPACITY);
    }

    @Test
    void rejectsBookingWhenTheRedisStockKeyIsMissingAndReopensAfterReconciliation() {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        assertThat(redis.delete(sessionStockKey(firstSessionId))).isTrue();

        assertRejected(ErrorCode.INVENTORY_NOT_INITIALIZED, () -> booking.book(OWNER_ID, firstSessionId, PET_ID));
        assertThat(orders.listOwnedOrders(OWNER_ID, null)).isEmpty();
        assertLegacyStock(LEGACY_CAPACITY);

        assertThat(sessionReconciliation.reconcile(firstSessionId)).isTrue();
        booking.book(OWNER_ID, firstSessionId, PET_ID);
        assertSessionStock(firstSessionId, 1, 1);
    }

    private void insertRoute(long id) {
        jdbc.update("""
                INSERT INTO camp_route
                    (id, title, price, total_stock, available_stock, version, status, create_time, update_time, is_deleted)
                VALUES (?, ?, 99.00, ?, ?, 0, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, ROUTE_TITLE, LEGACY_CAPACITY, LEGACY_CAPACITY);
    }

    private void insertUser(long id) {
        jdbc.update("""
                INSERT INTO sys_user
                    (id, username, password, role_type, status, create_time, update_time, is_deleted)
                VALUES (?, ?, 'unused', 0, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, "session-user-" + id);
    }

    private void insertPet(long ownerId, long petId) {
        jdbc.update("""
                INSERT INTO pet_info
                    (id, user_id, name, breed, age, vaccine_status, create_time, update_time, is_deleted)
                VALUES (?, ?, 'Mochi', 'Corgi', 12, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, petId, ownerId);
    }

    private void addSession(long id, long route, LocalDateTime starts, LocalDateTime ends, int capacity) {
        jdbc.update("""
                INSERT INTO route_session
                    (id, route_id, starts_at, ends_at, booking_deadline_at, price,
                     total_stock, available_stock, status, create_time, update_time)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(), UTC_TIMESTAMP())
                """, id, route, starts, ends, BOOKING_DEADLINE, SESSION_PRICE, capacity, capacity,
                RouteSessionStatus.PUBLISHED.getCode());
        assertThat(sessionReconciliation.reconcile(id)).isTrue();
    }

    private void assertSessionStock(long sessionId, int mysqlStock, long redisStock) {
        assertThat(jdbc.queryForObject("SELECT available_stock FROM route_session WHERE id = ?",
                Integer.class, sessionId)).isEqualTo(mysqlStock);
        assertThat(sessionInventory.gateway().getStock(sessionId)).isEqualTo(redisStock);
    }

    private void assertLegacyStock(int stock) {
        assertThat(jdbc.queryForObject("SELECT available_stock FROM camp_route WHERE id = ?",
                Integer.class, routeId)).isEqualTo(stock);
        assertThat(redis.opsForValue().get("pettravel:inventory:{" + routeId + "}:stock"))
                .isEqualTo(Integer.toString(stock));
    }

    private String sessionStockKey(long sessionId) {
        return "pettravel:session-inventory:{" + sessionId + "}:stock";
    }

    private List<ReleaseState> releaseStates(long orderId) {
        return jdbc.query("""
                SELECT session_id, task_status FROM inventory_compensation_task
                WHERE order_id = ? AND task_type = 'ORDER_RELEASE'
                """, (row, index) -> new ReleaseState(row.getObject("session_id", Long.class),
                row.getString("task_status")), orderId);
    }

    private void assertSnapshot(AppointmentOrder order, BigDecimal amount, String title,
                                LocalDateTime startsAt, LocalDateTime endsAt) {
        assertThat(order.getSessionId()).isEqualTo(firstSessionId);
        assertThat(order.getOrderAmount()).isEqualByComparingTo(amount);
        assertThat(order.getCurrency()).isEqualTo("CNY");
        assertThat(order.getRouteTitleSnapshot()).isEqualTo(title);
        assertThat(order.getSessionStartsAt()).isEqualTo(startsAt);
        assertThat(order.getSessionEndsAt()).isEqualTo(endsAt);
    }

    private void assertRejected(ErrorCode expected, Runnable operation) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(BusinessException.class,
                        rejected -> assertThat(rejected.getErrorCode()).isEqualTo(expected));
    }

    private ErrorCode attemptBooking(long userId, long sessionId, long petId) {
        try {
            booking.book(userId, sessionId, petId);
            return null;
        } catch (BusinessException rejected) {
            return rejected.getErrorCode();
        }
    }

    private <T> List<T> race(List<Callable<T>> operations) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(operations.size());
        CountDownLatch ready = new CountDownLatch(operations.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> operation : operations) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Concurrent booking test did not start");
                    }
                    return operation.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private record ReleaseState(Long sessionId, String taskStatus) {}

    @TestConfiguration
    static class TimeFixture {
        @Bean
        AdjustableClock adjustableSessionClock() {
            return new AdjustableClock(new AtomicReference<>(BOOKED_AT), ZoneId.of("Asia/Shanghai"));
        }
    }

    static final class AdjustableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        AdjustableClock(AtomicReference<Instant> current, ZoneId zone) {
            this.current = current;
            this.zone = zone;
        }

        void set(Instant instant) {
            current.set(instant);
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
