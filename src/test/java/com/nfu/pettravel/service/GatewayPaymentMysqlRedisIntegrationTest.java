package com.nfu.pettravel.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.PetTravelApplication;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.inventory.SessionInventoryGateway;
import com.nfu.pettravel.payment.PaymentWorker;
import com.nfu.pettravel.payment.TradeFactIngress;
import com.nfu.pettravel.payment.gateway.PaymentGateway;
import com.nfu.pettravel.payment.gateway.PaymentGateway.Observation;
import com.nfu.pettravel.payment.gateway.PaymentGateway.PaymentCommand;
import com.nfu.pettravel.utils.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证网关支付与关单使用真实 MySQL、Redis 和 HTTP 控制器。仅模拟渠道传输。
 *
 * @author Codex
 * @date 2026/12/13
 */
@Testcontainers
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(classes = {PetTravelApplication.class, GatewayPaymentMysqlRedisIntegrationTest.TimeFixture.class},
        properties = {
                "spring.flyway.enabled=true",
                "spring.flyway.locations=classpath:db/migration,classpath:db/session-cutover",
                "pettravel.sessions.booking-mode=SESSION",
                "pettravel.trade.mode=GATEWAY",
                "pettravel.trade.worker-initial-delay=3600000",
                "pettravel.trade.worker-delay=3600000",
                "pettravel.order.timeout-scan-initial-delay=3600000",
                "pettravel.order.payment-timeout=2m",
                "pettravel.order.legacy-payment-timeout=15m",
                "pettravel.order.legacy-payment-zone=Asia/Shanghai",
                "pettravel.inventory.recovery-initial-delay=3600000",
                "pettravel.inventory.reconcile-cron=-"
        })
class GatewayPaymentMysqlRedisIntegrationTest {
    private static final long OWNER = 9101L;
    private static final long OTHER = 9102L;
    private static final long PET = 9111L;
    private static final String ACCOUNT = "sim-fixture";
    private static final long AMOUNT_MINOR = 3850L;
    private static final int SESSION_CAPACITY = 3;
    private static final int ROUTE_CAPACITY = 8;
    private static final Instant BOOKED = Instant.parse("2035-06-01T01:00:00Z");
    private static final Duration WINDOW = Duration.ofMinutes(2);
    private static final AtomicLong ROUTE_IDS = new AtomicLong(91_100L);
    private static final String CHECKOUT = "/api/orders/{orderId}/payments";
    private static final String HOOK = "/api/payments/webhooks/simulator";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("pettravel_gateway_payment_test");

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
    }

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtUtils jwt;
    @Autowired private MutableClock clock;
    @Autowired private PaymentWorker worker;
    @Autowired private SessionBookingService booking;
    @Autowired private SessionInventoryGateway sessionInventory;
    @Autowired private SessionInventoryReconciliationService sessionReconciliation;
    @Autowired private InventoryReconciliationService routeReconciliation;
    @Autowired private StringRedisTemplate redis;
    @MockitoBean private PaymentGateway gateway;
    @MockitoSpyBean private TradeFactIngress ingress;

    private long routeId;

    @BeforeEach
    void prepare() {
        clock.set(BOOKED);
        routeId = ROUTE_IDS.incrementAndGet();
        jdbc.update("DELETE FROM trade_exception");
        jdbc.update("DELETE FROM trade_fact_inbox");
        jdbc.update("DELETE FROM trade_operation");
        jdbc.update("DELETE FROM refund_order");
        jdbc.update("UPDATE appointment_order SET applied_payment_id = NULL");
        jdbc.update("DELETE FROM payment_attempt");
        jdbc.update("DELETE FROM inventory_compensation_task");
        jdbc.update("DELETE FROM appointment_order");
        jdbc.update("DELETE FROM route_session");
        jdbc.update("DELETE FROM pet_info");
        jdbc.update("DELETE FROM camp_route");
        jdbc.update("DELETE FROM sys_user");
        for (long user : new long[]{OWNER, OTHER}) {
            jdbc.update("""
                    INSERT INTO sys_user (id, username, password, role_type, status, create_time, update_time, is_deleted)
                    VALUES (?, ?, 'unused', 0, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                    """, user, "gateway-owner-" + user);
        }
        jdbc.update("""
                INSERT INTO pet_info (id, user_id, name, breed, age, vaccine_status, create_time, update_time, is_deleted)
                VALUES (?, ?, 'Mochi', 'Corgi', 12, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, PET, OWNER);
        jdbc.update("""
                INSERT INTO camp_route(id, title, price, total_stock, available_stock, version, status,
                    create_time, update_time, is_deleted)
                VALUES (?, 'Gateway fixture', 91.00, ?, ?, 0, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, routeId, ROUTE_CAPACITY, ROUTE_CAPACITY);
        // 路线和场次故意同号，便于识别按错误库存维度释放。
        jdbc.update("""
                INSERT INTO route_session (id, route_id, starts_at, ends_at, booking_deadline_at, price,
                    total_stock, available_stock, status, create_time, update_time)
                VALUES (?, ?, '2035-06-03 01:00:00', '2035-06-03 03:00:00', '2035-06-02 01:00:00',
                    38.50, ?, ?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, routeId, routeId, SESSION_CAPACITY, SESSION_CAPACITY);
        assertThat(routeReconciliation.reconcile(routeId)).isTrue();
        assertThat(sessionReconciliation.reconcile(routeId)).isTrue();
        when(gateway.providerAccount()).thenReturn(ACCOUNT);
        doAnswer(call -> receipt("query-open", "OPEN", call.getArgument(0), null))
                .when(gateway).queryPayment(any());
    }

    @Test
    void concurrentCheckoutPersistsOneServerPricedAttemptAndRejectsOtherOwners() throws Exception {
        long order = newOrder();
        checkout(order, OWNER, "tampered-0001", "{\"amountMinor\":1}").andExpect(status().isBadRequest());
        checkout(order, OTHER, "outsider-0001", "{}").andExpect(status().isNotFound());
        assertThat(countAttempts(order)).isZero();

        ExecutorService requests = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<String>> results = List.of(
                    requests.submit(() -> concurrentCreate(order, start)),
                    requests.submit(() -> concurrentCreate(order, start)));
            start.countDown();
            String first = results.get(0).get(15, TimeUnit.SECONDS);
            assertThat(results.get(1).get(15, TimeUnit.SECONDS)).isEqualTo(first);
            MockHttpServletResponse differentKey = checkout(order, OWNER, "concurrent-fresh-key", "{}")
                    .andReturn().getResponse();
            assertThat(differentKey.getStatus()).isIn(200, 409);
            if (differentKey.getStatus() == 200) {
                assertThat(json.readTree(differentKey.getContentAsByteArray()).path("data")
                        .path("merchantPaymentNo").asText()).isEqualTo(first);
            }
            assertThat(countAttempts(order)).isOne();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_operation WHERE order_id = ?",
                    Long.class, order)).isOne();
            assertThat(jdbc.queryForObject("SELECT amount_minor FROM payment_attempt WHERE order_id = ?",
                    Long.class, order)).isEqualTo(AMOUNT_MINOR);
            mvc.perform(get(CHECKOUT + "/{merchant}", order, first).header("Authorization", bearer(OTHER)))
                    .andExpect(status().isNotFound());
        } finally {
            requests.shutdownNow();
            assertThat(requests.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertOrder(order, OrderStatus.WAIT_PAY);
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void ackCommitsOneVerifiedFactAndLateOpenCannotUndoPayment() throws Exception {
        long order = newOrder();
        String merchant = open(order);
        String payload = "{\"test\":\"paid\"}";
        Observation paid = receipt("verified-paid", "SUCCEEDED", command(order, merchant), BOOKED.plusSeconds(1));
        stubWebhook(payload, paid);
        postWebhook(payload).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));
        assertThat(countFacts("verified-paid")).isOne();
        postWebhook(payload).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));
        assertThat(countFacts("verified-paid")).isOne();

        worker.runOnce();
        assertOrder(order, OrderStatus.PAID);
        Long applied = jdbc.queryForObject("SELECT applied_payment_id FROM appointment_order WHERE id = ?",
                Long.class, order);
        assertThat(applied).isNotNull();
        String stale = "{\"test\":\"stale\"}";
        stubWebhook(stale, receipt("verified-stale-open", "OPEN", command(order, merchant), BOOKED));
        postWebhook(stale).andExpect(status().isOk());
        worker.runOnce();
        assertOrder(order, OrderStatus.PAID);
        assertThat(attemptStatus(merchant)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT applied_payment_id FROM appointment_order WHERE id = ?",
                Long.class, order)).isEqualTo(applied);
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void unverifiedWebhookAndStorageFailureCannotReturnSuccessAck() throws Exception {
        long order = newOrder();
        String merchant = open(order);
        when(gateway.verifyCallback(any(byte[].class), anyString(), anyString()))
                .thenThrow(new IllegalArgumentException("synthetic invalid signature"));
        postWebhook("{}").andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_fact_inbox WHERE source = 'WEBHOOK'",
                Long.class)).isZero();

        String payload = "{\"test\":\"durability\"}";
        stubWebhook(payload, receipt("db-unavailable", "SUCCEEDED", command(order, merchant), BOOKED));
        doThrow(new DataAccessResourceFailureException("synthetic inbox failure"))
                .when(ingress).persist(any(Observation.class), anyString(), nullable(String.class));
        postWebhook(payload).andExpect(status().isServiceUnavailable());
        assertThat(countFacts("db-unavailable")).isZero();
        assertOrder(order, OrderStatus.WAIT_PAY);
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void verifiesCommercialFieldsAndStoresEvidenceWhenOneEventIdHasDifferentBytes() throws Exception {
        long order = newOrder();
        String merchant = open(order);
        String first = "{\"test\":\"wrong-amount\"}";
        PaymentCommand wrongAmount = new PaymentCommand(merchant, order, 1, "CNY");
        stubWebhook(first, receipt("contradiction", "SUCCEEDED", wrongAmount, BOOKED));
        postWebhook(first).andExpect(status().isOk());
        worker.runOnce();
        assertOrder(order, OrderStatus.WAIT_PAY);
        assertThat(countFacts("contradiction")).isOne();
        long recordedExceptions = jdbc.queryForObject("SELECT COUNT(*) FROM trade_exception", Long.class);
        assertThat(recordedExceptions).isPositive();

        String second = "{\"test\":\"changed-content\"}";
        stubWebhook(second, receipt("contradiction", "SUCCEEDED", command(order, merchant), BOOKED));
        postWebhook(second).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));
        worker.runOnce();
        assertThat(countFacts("contradiction")).isOne();
        assertThat(jdbc.queryForObject("SELECT amount_minor FROM trade_fact_inbox WHERE fact_key = ?",
                Long.class, "contradiction")).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_exception", Long.class))
                .isGreaterThan(recordedExceptions);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_exception WHERE exception_type = 'FACT_CONFLICT' AND fact_id IN (SELECT id FROM trade_fact_inbox WHERE source = 'WEBHOOK')",
                Long.class)).isOne();
        assertOrder(order, OrderStatus.WAIT_PAY);
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void preservesBothOrdersWhenVerifiedEventIdIsReused() throws Exception {
        long firstOrder = newOrder();
        long nextSession = routeId + 10000;
        jdbc.update("""
                INSERT INTO route_session (id, route_id, starts_at, ends_at, booking_deadline_at, price,
                    total_stock, available_stock, status, create_time, update_time)
                VALUES (?, ?, '2035-06-03 03:00:00', '2035-06-03 05:00:00', '2035-06-02 01:00:00',
                    43.70, ?, ?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, nextSession, routeId, SESSION_CAPACITY, SESSION_CAPACITY);
        assertThat(sessionReconciliation.reconcile(nextSession)).isTrue();
        long secondOrder = booking.book(OWNER, nextSession, PET).orderId();
        String firstMerchant = start(firstOrder, "first-reused-identity");
        String secondMerchant = start(secondOrder, "second-reused-identity");

        String firstBody = "{\"test\":\"original-verified-identity\"}";
        String secondBody = "{\"test\":\"reused-verified-identity\"}";
        PaymentCommand secondPayment = new PaymentCommand(secondMerchant, secondOrder, 4370L, "CNY");
        stubWebhook(firstBody, receipt("reused-payment-event", "SUCCEEDED", command(firstOrder, firstMerchant),
                BOOKED.plusSeconds(1)));
        stubWebhook(secondBody, receipt("reused-payment-event", "SUCCEEDED", secondPayment,
                BOOKED.plusSeconds(2)));
        postWebhook(firstBody).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));
        postWebhook(secondBody).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));
        postWebhook(secondBody).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));

        assertThat(jdbc.queryForList("""
                SELECT source, order_id, merchant_payment_no, provider_payment_no, amount_minor, occurred_at_utc
                FROM trade_fact_inbox WHERE merchant_payment_no IN (?, ?) ORDER BY id
                """, firstMerchant, secondMerchant)).satisfiesExactly(
                original -> assertThat(original).containsEntry("source", "WEBHOOK")
                        .containsEntry("order_id", firstOrder).containsEntry("amount_minor", AMOUNT_MINOR),
                alternate -> assertThat(alternate).containsEntry("source", "CONFLICT")
                        .containsEntry("order_id", secondOrder).containsEntry("amount_minor", 4370L)
                        .containsEntry("merchant_payment_no", secondMerchant)
                        .containsEntry("provider_payment_no", "sim-" + secondMerchant)
                        .containsEntry("occurred_at_utc", java.time.LocalDateTime.ofInstant(
                                BOOKED.plusSeconds(2), ZoneOffset.UTC)));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(DISTINCT f.order_id) FROM trade_exception issue
                JOIN trade_fact_inbox f ON f.id = issue.fact_id
                WHERE issue.exception_type = 'FACT_CONFLICT' AND f.merchant_payment_no IN (?, ?)
                """, Long.class, firstMerchant, secondMerchant)).isEqualTo(2L);
        worker.runOnce();
        assertOrder(firstOrder, OrderStatus.WAIT_PAY);
        assertOrder(secondOrder, OrderStatus.WAIT_PAY);
        assertThat(countReleaseTasks(firstOrder) + countReleaseTasks(secondOrder)).isZero();
    }

    @Test
    void verifiedUnsupportedEventRemainsInInboxForTriage() throws Exception {
        String body = "{\"test\":\"unknown-event-version\"}";
        Observation unsupported = new Observation("incompatible-event", ACCOUNT, "UNSUPPORTED", "UNSUPPORTED",
                null, null, null, null, null, null, null, null);
        stubWebhook(body, unsupported);
        postWebhook(body).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));
        worker.runOnce();
        assertThat(countFacts("incompatible-event")).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM trade_exception issue
                JOIN trade_fact_inbox fact ON fact.id = issue.fact_id WHERE fact.fact_key = ?
                """, Long.class, "incompatible-event")).isPositive();
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY);
    }

    @Test
    void transportTimeoutPreservesUnknownAndResolvesWithAnAuthoritativeQuery() throws Exception {
        long order = newOrder();
        String merchant = start(order, "timeout-create-01");
        when(gateway.createPayment(any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_operation WHERE order_id = ? AND may_have_been_sent = 1",
                    Long.class, order)).isOne();
            throw new PaymentGateway.Unavailable("synthetic lost response");
        });
        worker.runOnce();
        assertThat(attemptStatus(merchant)).isEqualTo("UNKNOWN");
        assertOrder(order, OrderStatus.WAIT_PAY);
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);

        doAnswer(call -> receipt("settled-by-query", "SUCCEEDED", call.getArgument(0), BOOKED.plusSeconds(1)))
                .when(gateway).queryPayment(any());
        runUntilOrderStatus(order, OrderStatus.PAID);
        assertThat(countAttempts(order)).isOne();
        assertThat(countFacts("settled-by-query")).isOne();
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void aFailedProbeDoesNotHideAnAlreadyConfirmedOpenPayment() throws Exception {
        long order = newOrder();
        String merchant = open(order);
        clock.set(BOOKED.plusSeconds(6));
        worker.runOnce();
        assertThat(countFacts("query-open")).isOne();

        doThrow(new PaymentGateway.Unavailable("synthetic probe timeout")).when(gateway).queryPayment(any());
        clock.set(BOOKED.plusSeconds(12));
        worker.runOnce();
        verify(gateway, times(2)).queryPayment(any());
        assertThat(attemptStatus(merchant)).isEqualTo("OPEN");

        // 同一条 OPEN 查单证据会去重，重复收到它也不应丢失可用的结账状态。
        doAnswer(call -> receipt("query-open", "OPEN", call.getArgument(0), null))
                .when(gateway).queryPayment(any());
        clock.set(BOOKED.plusSeconds(72));
        worker.runOnce();
        verify(gateway, times(3)).queryPayment(any());
        assertThat(countFacts("query-open")).isOne();
        assertThat(attemptStatus(merchant)).isEqualTo("OPEN");
        assertOrder(order, OrderStatus.WAIT_PAY);
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void missingGatewayResultHoldsStockUntilAuthoritativeCloseAndNeverReopensAfterLateCapture() throws Exception {
        long order = newOrder();
        String merchant = open(order);
        doAnswer(call -> receipt("no-proof", "NOT_FOUND", call.getArgument(0), null))
                .when(gateway).closePayment(any());
        doAnswer(call -> receipt("query-no-proof", "NOT_FOUND", call.getArgument(0), null))
                .when(gateway).queryPayment(any());
        mvc.perform(post("/api/order/{orderId}/cancel", order).header("Authorization", bearer(OWNER)))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_operation WHERE order_id = ? AND operation_type = 'CLOSE'",
                Long.class, order)).isOne();
        worker.runOnce();
        assertOrder(order, OrderStatus.WAIT_PAY);
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);

        doAnswer(call -> receipt("verified-close", "CLOSED", call.getArgument(0), null))
                .when(gateway).closePayment(any());
        doAnswer(call -> receipt("query-verified-close", "CLOSED", call.getArgument(0), null))
                .when(gateway).queryPayment(any());
        runUntilOrderStatus(order, OrderStatus.CANCELLED);
        assertThat(countReleaseTasks(order)).isOne();
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY);

        String body = "{\"test\":\"after-close\"}";
        stubWebhook(body, receipt("captured-after-close", "SUCCEEDED",
                command(order, merchant), BOOKED.plus(WINDOW).plusSeconds(1)));
        postWebhook(body).andExpect(status().isOk());
        worker.runOnce();
        assertOrder(order, OrderStatus.CANCELLED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_exception WHERE order_id = ?",
                Long.class, order)).isPositive();
        assertThat(countReleaseTasks(order)).isOne();
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY);
    }

    @Test
    void lateArrivalOfEvidenceForAnOnTimeCaptureCanWinWhileStockRemainsReserved() throws Exception {
        long order = newOrder();
        String merchant = open(order);
        Instant occurred = BOOKED.plus(WINDOW).minusSeconds(1);
        String body = "{\"test\":\"arrived-late-but-paid-on-time\"}";
        stubWebhook(body, receipt("arrives-after-cutoff", "SUCCEEDED", command(order, merchant), occurred));
        doThrow(new PaymentGateway.Unavailable("synthetic close timeout")).when(gateway).closePayment(any());
        clock.set(BOOKED.plus(WINDOW).plusSeconds(1));
        postWebhook(body).andExpect(status().isOk());
        worker.runOnce();

        assertOrder(order, OrderStatus.PAID);
        assertThat(jdbc.queryForObject("SELECT provider_paid_at_utc FROM payment_attempt WHERE merchant_payment_no = ?",
                LocalDateTime.class, merchant)).isEqualTo(LocalDateTime.ofInstant(occurred, ZoneOffset.UTC));
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void aCutoffEqualCaptureDoesNotBecomePaymentEvenWithAValidCallback() throws Exception {
        long order = newOrder();
        String merchant = open(order);
        String body = "{\"test\":\"at-cutoff\"}";
        stubWebhook(body, receipt("exact-cutoff", "SUCCEEDED", command(order, merchant), BOOKED.plus(WINDOW)));
        clock.set(BOOKED.plus(WINDOW));
        postWebhook(body).andExpect(status().isOk());
        worker.runOnce();
        assertOrder(order, OrderStatus.WAIT_PAY);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_exception WHERE order_id = ?",
                Long.class, order)).isPositive();
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void gatewayModeKeepsHistoricalQueryAndCancelButClosesDemoPay() throws Exception {
        long order = routeId + 100_000L;
        jdbc.update("UPDATE camp_route SET available_stock = available_stock - 1 WHERE id = ?", routeId);
        assertThat(routeReconciliation.reconcile(routeId)).isTrue();
        jdbc.update("""
                INSERT INTO appointment_order (id, user_id, pet_id, route_id, order_status, create_time, update_time, is_deleted)
                VALUES (?, ?, ?, ?, 0, '2035-06-01 09:00:00', '2035-06-01 09:00:00', 0)
                """, order, OWNER, PET, routeId);

        mvc.perform(get("/api/order/mine").header("Authorization", bearer(OWNER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orders[0].id").value(Long.toString(order)))
                .andExpect(jsonPath("$.data.orders[0].paymentDeadlineAt").isEmpty())
                .andExpect(jsonPath("$.data.orders[0].orderAmount").isEmpty());
        mvc.perform(post("/api/order/{orderId}/pay", order).header("Authorization", bearer(OWNER)))
                .andExpect(status().isConflict());
        checkout(order, OWNER, "historic-001", "{}").andExpect(status().isConflict());
        assertOrder(order, OrderStatus.WAIT_PAY);
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY - 1);
        mvc.perform(post("/api/order/{orderId}/cancel", order).header("Authorization", bearer(OWNER)))
                .andExpect(status().isOk());
        assertOrder(order, OrderStatus.CANCELLED);
        assertThat(countAttempts(order)).isZero();
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY);
    }

    private long newOrder() {
        return booking.book(OWNER, routeId, PET).orderId();
    }

    private String concurrentCreate(long order, CountDownLatch start) throws Exception {
        assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
        return start(order, "concurrent-001");
    }

    private String start(long order, String key) throws Exception {
        JsonNode data = json.readTree(checkout(order, OWNER, key, "{}").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("data");
        assertThat(data.path("orderId").asText()).isEqualTo(Long.toString(order));
        assertThat(data.path("merchantPaymentNo").asText()).isNotBlank();
        return data.path("merchantPaymentNo").asText();
    }

    private String open(long order) throws Exception {
        when(gateway.createPayment(any())).thenAnswer(call ->
                receipt("created", "OPEN", call.getArgument(0), null));
        String merchant = start(order, "check-open-01");
        worker.runOnce();
        assertThat(attemptStatus(merchant)).isEqualTo("OPEN");
        return merchant;
    }

    private ResultActions checkout(long order, long actor, String key, String body) throws Exception {
        return mvc.perform(post(CHECKOUT, order).header("Authorization", bearer(actor))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String bearer(long user) {
        return "Bearer " + jwt.generateToken(user, "gateway-owner-" + user, UserRole.USER);
    }

    private ResultActions postWebhook(String raw) throws Exception {
        return mvc.perform(post(HOOK).header("X-Payment-Timestamp", Long.toString(clock.instant().getEpochSecond()))
                .header("X-Payment-Signature", "synthetic-verified-by-fixture")
                .contentType(MediaType.APPLICATION_JSON).content(raw));
    }

    private void stubWebhook(String raw, Observation observation) {
        doReturn(observation).when(gateway).verifyCallback(
                aryEq(raw.getBytes(StandardCharsets.UTF_8)), anyString(), anyString());
    }

    private PaymentCommand command(long order, String merchant) {
        return new PaymentCommand(merchant, order, AMOUNT_MINOR, "CNY");
    }

    private static Observation receipt(String eventId, String state, PaymentCommand payment, Instant occurredAt) {
        String providerNo = "sim-" + payment.merchantPaymentNo();
        return new Observation(eventId, ACCOUNT, "PAYMENT", state, payment.orderId(),
                payment.merchantPaymentNo(), providerNo, null, null,
                payment.amountMinor(), payment.currency(), occurredAt);
    }

    private void runUntilOrderStatus(long order, OrderStatus expected) {
        for (int i = 0; i < 6 && currentStatus(order) != expected.getCode(); i++) {
            clock.set(clock.instant().plusSeconds(10L << i));
            worker.runOnce();
        }
        assertOrder(order, expected);
    }

    private int currentStatus(long order) {
        return jdbc.queryForObject("SELECT order_status FROM appointment_order WHERE id = ?", Integer.class, order);
    }

    private void assertOrder(long order, OrderStatus status) {
        assertThat(currentStatus(order)).isEqualTo(status.getCode());
    }

    private String attemptStatus(String merchant) {
        return jdbc.queryForObject("SELECT status FROM payment_attempt WHERE merchant_payment_no = ?", String.class, merchant);
    }

    private long countAttempts(long order) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM payment_attempt WHERE order_id = ?", Long.class, order);
    }

    private long countFacts(String eventId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trade_fact_inbox WHERE fact_key = ?", Long.class, eventId);
    }

    private long countReleaseTasks(long order) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_compensation_task WHERE order_id = ? AND task_type = 'ORDER_RELEASE'
                """, Long.class, order);
    }

    private void assertStocks(int session, int route) {
        assertThat(jdbc.queryForObject("SELECT available_stock FROM route_session WHERE id = ?", Integer.class, routeId))
                .isEqualTo(session);
        assertThat(sessionInventory.gateway().getStock(routeId)).isEqualTo((long) session);
        assertThat(jdbc.queryForObject("SELECT available_stock FROM camp_route WHERE id = ?", Integer.class, routeId))
                .isEqualTo(route);
        assertThat(redis.opsForValue().get("pettravel:inventory:{" + routeId + "}:stock")).isEqualTo(Integer.toString(route));
    }

    @TestConfiguration
    static class TimeFixture {
        @Bean
        MutableClock gatewayClock() {
            return new MutableClock(new AtomicReference<>(BOOKED), ZoneOffset.UTC);
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> instant;
        private final ZoneId zone;

        private MutableClock(AtomicReference<Instant> instant, ZoneId zone) {
            this.instant = instant;
            this.zone = zone;
        }

        private void set(Instant value) {
            instant.set(value);
        }

        @Override public ZoneId getZone() { return zone; }

        @Override public Clock withZone(ZoneId newZone) { return new MutableClock(instant, newZone); }

        @Override public Instant instant() { return instant.get(); }
    }
}
