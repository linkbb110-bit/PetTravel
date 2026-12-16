package com.nfu.pettravel.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.PetTravelApplication;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.RouteSessionStatus;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.inventory.InventoryGateway;
import com.nfu.pettravel.inventory.SessionInventoryGateway;
import com.nfu.pettravel.payment.PaymentWorker;
import com.nfu.pettravel.payment.TradeFactIngress;
import com.nfu.pettravel.payment.gateway.PaymentGateway;
import com.nfu.pettravel.payment.gateway.PaymentGateway.Observation;
import com.nfu.pettravel.payment.gateway.PaymentGateway.PaymentCommand;
import com.nfu.pettravel.payment.gateway.PaymentGateway.RefundCommand;
import com.nfu.pettravel.task.InventoryRecoveryTask;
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
import org.springframework.test.annotation.DirtiesContext;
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
import java.util.function.BooleanSupplier;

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
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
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
    @Autowired private InventoryRecoveryTask inventoryRecovery;
    @MockitoBean private PaymentGateway gateway;
    @MockitoSpyBean private TradeFactIngress ingress;

    private long routeId;

    @BeforeEach
    void prepare() {
        clock.set(BOOKED);
        routeId = ROUTE_IDS.incrementAndGet();
        jdbc.update("DELETE FROM trade_action_audit");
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
    void ownerCanRequestExactlyOneFullRefundFromTheAppliedPayment() throws Exception {
        long order = newOrder();
        String merchant = open(order);
        String payload = "{\"test\":\"payment-before-refund\"}";
        stubWebhook(payload, receipt("payment-before-refund", "SUCCEEDED", command(order, merchant), BOOKED));
        postWebhook(payload).andExpect(status().isOk());
        worker.runOnce();
        assertOrder(order, OrderStatus.PAID);

        String endpoint = "/api/orders/{orderId}/refunds";
        String reason = "{\"reasonCode\":\"CHANGE_OF_PLAN\"}";
        mvc.perform(post(endpoint, order).header("Authorization", bearer(OTHER))
                .header("Idempotency-Key", "refund-owner-01").contentType(MediaType.APPLICATION_JSON).content(reason))
                .andExpect(status().isNotFound());
        mvc.perform(post(endpoint, order).header("Authorization", bearer(OWNER))
                .header("Idempotency-Key", "refund-tamper-01").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reasonCode\":\"CHANGE_OF_PLAN\",\"amountMinor\":3851}"))
                .andExpect(status().isBadRequest());
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(endpoint, order).header("Authorization", bearer(OWNER))
                    .header("Idempotency-Key", "refund-owner-01")
                    .contentType(MediaType.APPLICATION_JSON).content(reason))
                    .andExpect(status().isOk());
        }
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM refund_order r JOIN appointment_order o ON r.payment_id = o.applied_payment_id
                WHERE r.order_id = ? AND r.amount_minor = ? AND r.status = 'REQUESTED'
                """, Long.class, order, AMOUNT_MINOR)).isOne();
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void freeConfirmationUsesItsOwnLedgerAndPaidCancellationRestoresStockOnce() throws Exception {
        jdbc.update("UPDATE route_session SET price = 0 WHERE id = ?", routeId);
        long order = newOrder();
        String endpoint = "/api/orders/{orderId}/free-confirm";
        mvc.perform(post(endpoint, order).header("Authorization", bearer(OTHER))).andExpect(status().isNotFound());
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(endpoint, order).header("Authorization", bearer(OWNER))).andExpect(status().isOk());
        }
        assertOrder(order, OrderStatus.PAID);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM payment_attempt p JOIN appointment_order o ON p.id = o.applied_payment_id
                WHERE p.order_id = ? AND p.amount_minor = 0 AND p.channel = 'FREE' AND p.status = 'SUCCEEDED'
                  AND p.provider_account IS NULL AND p.provider_payment_no IS NULL AND p.provider_paid_at_utc IS NULL
                """, Long.class, order)).isOne();
        org.mockito.Mockito.verifyNoInteractions(gateway);
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/order/{orderId}/cancel", order).header("Authorization", bearer(OWNER)))
                    .andExpect(status().isOk());
        }
        assertOrder(order, OrderStatus.CANCELLED);
        assertThat(countReleaseTasks(order)).isOne();
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY);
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


    @Test
    void refundApprovalAndFulfillmentAreMutuallyExclusive() throws Exception {
        long order = newOrder();
        confirmCaptureForRefundTest(order);
        String refund = requestOrderRefundForTest(order, "review-race-01");
        String reviewPath = "/api/admin/refunds/{refundNo}/review";

        String staleAdmin = "Bearer " + jwt.generateToken(OTHER, "gateway-owner-" + OTHER, UserRole.ADMIN);
        mvc.perform(post(reviewPath, refund).header("Authorization", staleAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"approve\":true}"))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE sys_user SET role_type = ? WHERE id = ?", UserRole.ADMIN.getCode(), OTHER);
        String operator = bearer(OTHER);

        ExecutorService requests = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Integer> approval = requests.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return mvc.perform(post(reviewPath, refund).header("Authorization", operator)
                                .contentType(MediaType.APPLICATION_JSON).content("{\"approve\":true}"))
                        .andReturn().getResponse().getStatus();
            });
            Future<Integer> completion = requests.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return mvc.perform(post("/api/order/{orderId}/complete", order).header("Authorization", operator))
                        .andReturn().getResponse().getStatus();
            });
            start.countDown();
            int approvalStatus = approval.get(15, TimeUnit.SECONDS);
            int completionStatus = completion.get(15, TimeUnit.SECONDS);
            assertThat(List.of(approvalStatus, completionStatus)).containsExactlyInAnyOrder(200, 409);
            if (approvalStatus == 200) {
                assertOrder(order, OrderStatus.PAID);
                assertThat(refundStatusForTest(refund)).isEqualTo("APPROVED");
                mvc.perform(post("/api/order/{orderId}/complete", order).header("Authorization", operator))
                        .andExpect(status().isConflict());
            } else {
                assertOrder(order, OrderStatus.COMPLETED);
                assertThat(refundStatusForTest(refund)).isIn("REQUESTED", "REJECTED");
            }
        } finally {
            requests.shutdownNow();
            assertThat(requests.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void confirmedRefundRecoversRedisOnceWithoutReopeningStoppedSession() throws Exception {
        long order = newOrder();
        confirmCaptureForRefundTest(order);
        String refund = approveOrderRefundForTest(order, "release-retry-01");
        stubSuccessfulRefundForTest("confirmed-stopped-session");
        jdbc.update("UPDATE route_session SET status = ? WHERE id = ?", RouteSessionStatus.SALES_STOPPED.getCode(), routeId);

        InventoryGateway stock = sessionInventory.gateway();
        String token = stock.tryAcquireReconciliationLock(routeId);
        assertThat(token).isNotNull();
        try {
            runUntilOrderStatus(order, OrderStatus.CANCELLED);
            assertThat(refundStatusForTest(refund)).isEqualTo("SUCCEEDED");
            assertThat(releaseTaskStatusForTest(order)).isEqualTo("PENDING");
            assertThat(jdbc.queryForObject("SELECT available_stock FROM route_session WHERE id = ?",
                    Integer.class, routeId)).isEqualTo(SESSION_CAPACITY);
            assertThat(stock.getStock(routeId)).isEqualTo(SESSION_CAPACITY - 1L);
        } finally {
            stock.releaseReconciliationLock(routeId, token);
        }

        jdbc.update("""
                UPDATE inventory_compensation_task SET next_retry_time = '2000-01-01 00:00:00'
                WHERE order_id = ? AND task_type = 'ORDER_RELEASE'
                """, order);
        inventoryRecovery.retryDurableTasks();
        inventoryRecovery.retryDurableTasks();
        worker.runOnce();

        assertThat(releaseTaskStatusForTest(order)).isEqualTo("SUCCEEDED");
        assertThat(countReleaseTasks(order)).isOne();
        assertThat(jdbc.queryForObject("SELECT status FROM route_session WHERE id = ?", Integer.class, routeId))
                .isEqualTo(RouteSessionStatus.SALES_STOPPED.getCode());
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY);
    }

    @Test
    void retainedGatewayRefundIsReappliedAfterLocalStockTransactionRollsBack() throws Exception {
        long order = newOrder();
        confirmCaptureForRefundTest(order);
        String refund = approveOrderRefundForTest(order, "rollback-stock-01");
        stubSuccessfulRefundForTest("persisted-before-stock-failure");
        // 构造 MySQL 库存恢复条件失败，检查已提交的外部事实未随本地事务回滚。
        jdbc.update("UPDATE route_session SET available_stock = total_stock WHERE id = ?", routeId);
        runTradeUntilForTest(() -> jdbc.queryForObject("""
                SELECT COUNT(*) FROM trade_fact_inbox WHERE fact_key = ? AND retry_count > 0
                """, Long.class, "persisted-before-stock-failure") == 1L);
        assertOrder(order, OrderStatus.PAID);
        assertThat(refundStatusForTest(refund)).isIn("APPROVED", "SUBMITTED", "UNKNOWN");
        assertThat(countReleaseTasks(order)).isZero();
        assertThat(sessionInventory.gateway().getStock(routeId)).isEqualTo(SESSION_CAPACITY - 1L);

        jdbc.update("UPDATE route_session SET available_stock = total_stock - 1 WHERE id = ?", routeId);
        runUntilOrderStatus(order, OrderStatus.CANCELLED);

        assertThat(refundStatusForTest(refund)).isEqualTo("SUCCEEDED");
        assertThat(countFacts("persisted-before-stock-failure")).isOne();
        assertThat(countReleaseTasks(order)).isOne();
        verify(gateway, times(1)).requestRefund(any());
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY);
    }

    @Test
    void lateCaptureRefundKeepsStockUntilSuccessfulAndClosesExactlyOnce() throws Exception {
        long order = newOrder();
        String payment = open(order);
        Instant cutoff = BOOKED.plus(WINDOW);
        clock.set(cutoff);
        doThrow(new PaymentGateway.Unavailable("synthetic close timeout")).when(gateway).closePayment(any());
        doThrow(new PaymentGateway.Unavailable("synthetic refund timeout")).when(gateway).requestRefund(any());
        String body = "{\"test\":\"refund-late-capture\"}";
        stubWebhook(body, receipt("captured-at-cutoff-refund", "SUCCEEDED", command(order, payment), cutoff));
        postWebhook(body).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));
        runTradeUntilForTest(() -> jdbc.queryForObject("""
                SELECT COUNT(*) FROM refund_order WHERE order_id = ? AND status = 'UNKNOWN'
                """, Long.class, order) == 1L);

        assertOrder(order, OrderStatus.WAIT_PAY);
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);

        doAnswer(call -> refundReceiptForTest("late-refund-recovered-by-query", "SUCCEEDED",
                call.getArgument(0), clock.instant())).when(gateway).queryRefund(any());
        runUntilOrderStatus(order, OrderStatus.CANCELLED);
        postWebhook(body).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));
        worker.runOnce();

        assertExceptionRefundForTest(order, payment);
        assertThat(countFacts("captured-at-cutoff-refund")).isOne();
        assertThat(countReleaseTasks(order)).isOne();
        verify(gateway, times(1)).requestRefund(any());
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY);
    }

    @Test
    void captureAfterClosureRefundDoesNotRestoreASecondPlace() throws Exception {
        long order = newOrder();
        String payment = open(order);
        doAnswer(call -> receipt("closed-before-extra-capture", "CLOSED", call.getArgument(0), null))
                .when(gateway).closePayment(any());
        mvc.perform(post("/api/order/{orderId}/cancel", order).header("Authorization", bearer(OWNER)))
                .andExpect(status().isOk());
        runUntilOrderStatus(order, OrderStatus.CANCELLED);
        assertThat(countReleaseTasks(order)).isOne();
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY);

        stubSuccessfulRefundForTest("closed-order-refund");
        String body = "{\"test\":\"captured-after-local-closure-refund\"}";
        stubWebhook(body, receipt("capture-after-close-for-refund", "SUCCEEDED", command(order, payment), clock.instant()));
        postWebhook(body).andExpect(status().isOk());
        runTradeUntilForTest(() -> hasSuccessfulExceptionRefundForTest(order));

        assertExceptionRefundForTest(order, payment);
        assertOrder(order, OrderStatus.CANCELLED);
        assertThat(countReleaseTasks(order)).isOne();
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY);
    }

    @Test
    void extraCaptureRefundPreservesThePreviouslyPaidOrderAndStock() throws Exception {
        long order = newOrder();
        String oldPayment = open(order);
        String closed = "{\"test\":\"previous-attempt-closed\"}";
        stubWebhook(closed, receipt("previous-attempt-confirmed-closed", "CLOSED", command(order, oldPayment), null));
        postWebhook(closed).andExpect(status().isOk());
        worker.runOnce();
        assertThat(attemptStatus(oldPayment)).isEqualTo("CLOSED");

        doAnswer(call -> receipt("retry-created", "OPEN", call.getArgument(0), null))
                .when(gateway).createPayment(any());
        String validPayment = start(order, "retry-after-verified-close");
        worker.runOnce();
        assertThat(attemptStatus(validPayment)).isEqualTo("OPEN");
        String validCapture = "{\"test\":\"current-capture\"}";
        stubWebhook(validCapture, receipt("current-payment-captured", "SUCCEEDED",
                command(order, validPayment), clock.instant()));
        postWebhook(validCapture).andExpect(status().isOk());
        worker.runOnce();
        assertOrder(order, OrderStatus.PAID);

        stubSuccessfulRefundForTest("extra-capture-refunded");
        String extraCapture = "{\"test\":\"extra-capture\"}";
        stubWebhook(extraCapture, receipt("prior-payment-also-captured", "SUCCEEDED",
                command(order, oldPayment), clock.instant()));
        postWebhook(extraCapture).andExpect(status().isOk());
        runTradeUntilForTest(() -> hasSuccessfulExceptionRefundForTest(order));

        assertExceptionRefundForTest(order, oldPayment);
        assertThat(jdbc.queryForObject("""
                SELECT p.merchant_payment_no FROM appointment_order o JOIN payment_attempt p ON p.id = o.applied_payment_id
                WHERE o.id = ?
                """, String.class, order)).isEqualTo(validPayment);
        assertOrder(order, OrderStatus.PAID);
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void signedRefundWithInvalidCommercialIdentityCannotReleaseStock() throws Exception {
        long order = newOrder();
        String payment = confirmCaptureForRefundTest(order);
        String refund = approveOrderRefundForTest(order, "invalid-identity-01");
        doThrow(new PaymentGateway.Unavailable("synthetic unconfirmed refund")).when(gateway).requestRefund(any());
        worker.runOnce();
        String body = "{\"test\":\"invalid-refund-identity\"}";
        stubWebhook(body, new Observation("invalid-refund-commercial-data", ACCOUNT, "REFUND", "SUCCEEDED",
                order, payment, "another-provider-payment", refund, "untrusted-refund-link",
                AMOUNT_MINOR - 1, "CNY", clock.instant()));
        postWebhook(body).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));
        postWebhook(body).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));
        worker.runOnce();

        assertThat(countFacts("invalid-refund-commercial-data")).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM trade_exception x JOIN trade_fact_inbox f ON f.id = x.fact_id
                WHERE f.fact_key = ? AND x.status = 'MANUAL_REVIEW'
                """, Long.class, "invalid-refund-commercial-data")).isPositive();
        assertThat(refundStatusForTest(refund)).isIn("APPROVED", "SUBMITTED", "UNKNOWN");
        assertOrder(order, OrderStatus.PAID);
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void repeatedVerifiedRefundAndOutOfOrderFailureKeepSingleRelease() throws Exception {
        long order = newOrder();
        String payment = confirmCaptureForRefundTest(order);
        String refund = approveOrderRefundForTest(order, "stale-refund-01");
        doThrow(new PaymentGateway.Unavailable("synthetic lost submission reply")).when(gateway).requestRefund(any());
        worker.runOnce();

        RefundCommand original = new RefundCommand(refund, payment, order, AMOUNT_MINOR, "CNY");
        String paidBack = "{\"test\":\"verified-refund-complete\"}";
        stubWebhook(paidBack, refundReceiptForTest("verified-refund-complete", "SUCCEEDED", original, clock.instant()));
        postWebhook(paidBack).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));
        postWebhook(paidBack).andExpect(status().isOk()).andExpect(content().string("SUCCESS"));
        runUntilOrderStatus(order, OrderStatus.CANCELLED);

        String stale = "{\"test\":\"old-refund-failure\"}";
        stubWebhook(stale, new Observation("old-refund-failure", ACCOUNT, "REFUND", "FAILED", order,
                payment, "sim-" + payment, refund, null, AMOUNT_MINOR, "CNY", BOOKED.plusSeconds(1)));
        postWebhook(stale).andExpect(status().isOk());
        worker.runOnce();

        assertThat(countFacts("verified-refund-complete")).isOne();
        assertThat(countFacts("old-refund-failure")).isOne();
        assertOrder(order, OrderStatus.CANCELLED);
        assertThat(refundStatusForTest(refund)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT provider_refund_no FROM refund_order WHERE merchant_refund_no = ?",
                String.class, refund)).isEqualTo("sim-" + refund);
        assertThat(countReleaseTasks(order)).isOne();
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY);
    }

    @Test
    void onlyConfirmedFailureCanBeUnfrozenByTheCurrentAdministrator() throws Exception {
        long order = newOrder();
        String payment = confirmCaptureForRefundTest(order);
        String refund = approveOrderRefundForTest(order, "manual-unfreeze-01");
        String terminal = "/api/admin/refunds/{refundNo}/unfreeze";
        String operator = bearer(OTHER);
        doThrow(new PaymentGateway.Unavailable("synthetic lost refund reply")).when(gateway).requestRefund(any());
        worker.runOnce();

        assertThat(refundStatusForTest(refund)).isEqualTo("UNKNOWN");
        mvc.perform(post(terminal, refund).header("Authorization", operator)).andExpect(status().isConflict());
        mvc.perform(post("/api/order/{orderId}/complete", order).header("Authorization", operator))
                .andExpect(status().isConflict());
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);

        String body = "{\"test\":\"confirmed-no-refund\"}";
        stubWebhook(body, new Observation("confirmed-no-refund", ACCOUNT, "REFUND", "FAILED", order,
                payment, "sim-" + payment, refund, null, AMOUNT_MINOR, "CNY", clock.instant()));
        postWebhook(body).andExpect(status().isOk());
        worker.runOnce();
        assertThat(refundStatusForTest(refund)).isEqualTo("FAILED");
        mvc.perform(post("/api/order/{orderId}/complete", order).header("Authorization", operator))
                .andExpect(status().isConflict());
        mvc.perform(post(terminal, refund).header("Authorization", bearer(OWNER))).andExpect(status().isForbidden());
        mvc.perform(post(terminal, refund).header("Authorization", operator)).andExpect(status().isOk());

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM trade_action_audit
                WHERE action_code = 'REFUND_UNFREEZE' AND actor_id = ? AND order_id = ?
                """, Long.class, OTHER, order)).isOne();
        mvc.perform(post("/api/order/{orderId}/complete", order).header("Authorization", operator))
                .andExpect(status().isOk());
        assertOrder(order, OrderStatus.COMPLETED);
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void fundedRouteOrderWithoutDepartureEvidenceCannotRequestOrdinaryRefund() throws Exception {
        long order = routeId + 200_000L;
        jdbc.update("UPDATE camp_route SET available_stock = available_stock - 1 WHERE id = ?", routeId);
        assertThat(routeReconciliation.reconcile(routeId)).isTrue();
        jdbc.update("""
                INSERT INTO appointment_order (id, user_id, pet_id, route_id, order_amount, currency, payment_policy,
                    payment_deadline_at_utc, order_status, create_time, update_time, is_deleted)
                VALUES (?, ?, ?, ?, 38.50, 'CNY', 'GATEWAY', '2035-06-01 01:02:00', 0,
                    '2035-06-01 01:00:00', '2035-06-01 01:00:00', 0)
                """, order, OWNER, PET, routeId);
        confirmCaptureForRefundTest(order);

        mvc.perform(post("/api/orders/{orderId}/refunds", order).header("Authorization", bearer(OWNER))
                        .header("Idempotency-Key", "legacy-funding-01").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reasonCode\":\"CHANGE_OF_PLAN\"}"))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refund_order WHERE order_id = ?", Long.class, order))
                .isZero();
        assertOrder(order, OrderStatus.PAID);
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY - 1);
    }

    private String confirmCaptureForRefundTest(long order) throws Exception {
        String payment = open(order);
        String body = "{\"test\":\"captured-for-refund\"}";
        stubWebhook(body, receipt("captured-for-refund", "SUCCEEDED", command(order, payment), BOOKED));
        postWebhook(body).andExpect(status().isOk());
        worker.runOnce();
        assertOrder(order, OrderStatus.PAID);
        clock.set(BOOKED.plusSeconds(1));
        return payment;
    }

    private String requestOrderRefundForTest(long order, String key) throws Exception {
        JsonNode result = json.readTree(mvc.perform(post("/api/orders/{orderId}/refunds", order)
                        .header("Authorization", bearer(OWNER)).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reasonCode\":\"CHANGE_OF_PLAN\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        String refund = result.path("data").path("merchantRefundNo").asText();
        assertThat(refund).isNotBlank();
        return refund;
    }

    private String approveOrderRefundForTest(long order, String key) throws Exception {
        String refund = requestOrderRefundForTest(order, key);
        jdbc.update("UPDATE sys_user SET role_type = ? WHERE id = ?", UserRole.ADMIN.getCode(), OTHER);
        mvc.perform(post("/api/admin/refunds/{refundNo}/review", refund).header("Authorization", bearer(OTHER))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"approve\":true}"))
                .andExpect(status().isOk());
        return refund;
    }

    private void stubSuccessfulRefundForTest(String event) {
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            RefundCommand request = call.getArgument(0);
            assertThat(request.amountMinor()).isEqualTo(AMOUNT_MINOR);
            assertThat(request.currency()).isEqualTo("CNY");
            return refundReceiptForTest(event, "SUCCEEDED", request, clock.instant());
        }).when(gateway).requestRefund(any());
    }

    private static Observation refundReceiptForTest(String event, String status, RefundCommand refund, Instant time) {
        return new Observation(event, ACCOUNT, "REFUND", status, refund.orderId(), refund.merchantPaymentNo(),
                "sim-" + refund.merchantPaymentNo(), refund.merchantRefundNo(), "sim-" + refund.merchantRefundNo(),
                refund.amountMinor(), refund.currency(), time);
    }

    private boolean hasSuccessfulExceptionRefundForTest(long order) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM refund_order WHERE order_id = ? AND purpose = 'EXCEPTION_REFUND'
                    AND status = 'SUCCEEDED'
                """, Long.class, order) == 1L;
    }

    private void assertExceptionRefundForTest(long order, String payment) {
        assertThat(jdbc.queryForList("""
                SELECT r.status, r.amount_minor, p.merchant_payment_no
                FROM refund_order r JOIN payment_attempt p ON p.id = r.payment_id
                WHERE r.order_id = ? AND r.purpose = 'EXCEPTION_REFUND'
                """, order)).satisfiesExactly(refund -> assertThat(refund).containsEntry("status", "SUCCEEDED")
                .containsEntry("amount_minor", AMOUNT_MINOR).containsEntry("merchant_payment_no", payment));
    }

    private String refundStatusForTest(String refund) {
        return jdbc.queryForObject("SELECT status FROM refund_order WHERE merchant_refund_no = ?", String.class, refund);
    }

    private String releaseTaskStatusForTest(long order) {
        return jdbc.queryForObject("""
                SELECT task_status FROM inventory_compensation_task
                WHERE order_id = ? AND session_id = ? AND task_type = 'ORDER_RELEASE'
                """, String.class, order, routeId);
    }

    private void runTradeUntilForTest(BooleanSupplier reached) {
        for (int round = 0; round < 8 && !reached.getAsBoolean(); round++) {
            clock.set(clock.instant().plusSeconds(10L << round));
            worker.runOnce();
        }
        assertThat(reached.getAsBoolean()).isTrue();
    }

    @Test
    void closesNewerActiveAttemptWhileOlderCaptureRefundRemainsUncertain() throws Exception {
        long order = newOrder();
        String older = open(order);
        String terminal = "{\"test\":\"old-attempt-closed\"}";
        stubWebhook(terminal, receipt("old-attempt-closed", "CLOSED", command(order, older), BOOKED));
        postWebhook(terminal).andExpect(status().isOk());
        worker.runOnce();
        assertThat(attemptStatus(older)).isEqualTo("CLOSED");

        doAnswer(call -> receipt("newer-attempt-open", "OPEN", call.getArgument(0), null))
                .when(gateway).createPayment(any());
        String newer = start(order, "newer-attempt-01");
        worker.runOnce();
        assertThat(attemptStatus(newer)).isEqualTo("OPEN");

        Instant chargedAt = BOOKED.plusSeconds(1);
        clock.set(chargedAt);
        String capture = "{\"test\":\"old-attempt-had-captured\"}";
        stubWebhook(capture, receipt("old-attempt-had-captured", "SUCCEEDED", command(order, older), chargedAt));
        postWebhook(capture).andExpect(status().isOk());
        worker.runOnce();
        assertThat(attemptStatus(older)).isEqualTo("SUCCEEDED");

        clock.set(BOOKED.plus(WINDOW));
        doThrow(new PaymentGateway.Unavailable("synthetic refund timeout")).when(gateway).requestRefund(any());
        doAnswer(call -> receipt("confirmed-close-newer", "CLOSED", call.getArgument(0), clock.instant()))
                .when(gateway).closePayment(any());
        worker.runOnce();
        assertThat(attemptStatus(newer)).isEqualTo("CLOSED");
        assertOrder(order, OrderStatus.WAIT_PAY);
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);

        doAnswer(call -> refundReceiptForTest("reconciled-older-refund", "SUCCEEDED",
                call.getArgument(0), clock.instant())).when(gateway).queryRefund(any());
        runUntilOrderStatus(order, OrderStatus.CANCELLED);
        assertExceptionRefundForTest(order, older);
        assertThat(countReleaseTasks(order)).isOne();
        assertStocks(SESSION_CAPACITY, ROUTE_CAPACITY);
    }

    @Test
    void anUncertainRefundReachingDepartureRaisesOneReviewWithoutReleasingStock() throws Exception {
        long order = newOrder();
        confirmCaptureForRefundTest(order);
        String merchant = approveOrderRefundForTest(order, "refund-departure-manual");
        doThrow(new PaymentGateway.Unavailable("synthetic unresolved refund")).when(gateway).requestRefund(any());
        doThrow(new PaymentGateway.Unavailable("synthetic unresolved query")).when(gateway).queryRefund(any());
        worker.runOnce();
        assertThat(refundStatusForTest(merchant)).isEqualTo("UNKNOWN");
        clock.set(jdbc.queryForObject("SELECT session_starts_at FROM appointment_order WHERE id = ?",
                LocalDateTime.class, order).toInstant(ZoneOffset.UTC));
        worker.runOnce();
        worker.runOnce();

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM trade_exception WHERE order_id = ? AND exception_type = 'REFUND_DEPARTURE_REVIEW'
                  AND status = 'MANUAL_REVIEW'
                """, Long.class, order)).isOne();
        assertThat(refundStatusForTest(merchant)).isEqualTo("UNKNOWN");
        assertOrder(order, OrderStatus.PAID);
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
        mvc.perform(post("/api/order/{orderId}/complete", order).header("Authorization", bearer(OTHER)))
                .andExpect(status().isConflict());
    }

    @Test
    void ownerCanRestoreCheckoutStatusAndOnlyTheCurrentAdminCanReadLedgers() throws Exception {
        long order = newOrder();
        String merchant = open(order);
        mvc.perform(get(CHECKOUT, order).header("Authorization", bearer(OWNER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].merchantPaymentNo").value(merchant))
                .andExpect(jsonPath("$.data[0].status").value("OPEN"));
        mvc.perform(get(CHECKOUT, order).header("Authorization", bearer(OTHER)))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/orders/capabilities").header("Authorization", bearer(OWNER)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.demoPaymentsEnabled").value(false))
                .andExpect(jsonPath("$.data.transactionAdmin").value(false));
        for (String resource : List.of("payments", "refunds", "trade-exceptions", "trade-operations")) {
            mvc.perform(get("/api/admin/" + resource).header("Authorization", bearer(OWNER)))
                    .andExpect(status().isForbidden());
        }
        jdbc.update("UPDATE sys_user SET role_type = ? WHERE id = ?", UserRole.ADMIN.getCode(), OTHER);
        mvc.perform(get("/api/orders/capabilities").header("Authorization", bearer(OTHER)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.transactionAdmin").value(true));
        mvc.perform(get("/api/admin/payments").param("orderId", Long.toString(order)).param("status", "OPEN")
                        .header("Authorization", bearer(OTHER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].orderId").value(Long.toString(order)))
                .andExpect(jsonPath("$.data.items[0].merchantPaymentNo").value(merchant))
                .andExpect(jsonPath("$.data.items[0].requestHash").doesNotExist());
        jdbc.update("UPDATE sys_user SET role_type = ? WHERE id = ?", UserRole.USER.getCode(), OTHER);
        String staleAdmin = "Bearer " + jwt.generateToken(OTHER, "gateway-owner-" + OTHER, UserRole.ADMIN);
        mvc.perform(get("/api/admin/payments").header("Authorization", staleAdmin))
                .andExpect(status().isForbidden());
    }

    @Test
    void operatorRetriesOnlyRecoverableTradeWorkAndWritesAuditWithoutChangingFunds() throws Exception {
        long order = newOrder();
        String merchant = open(order);
        Long operation = jdbc.queryForObject("""
                SELECT id FROM trade_operation WHERE order_id = ? AND operation_type = 'PAYMENT_QUERY'
                """, Long.class, order);
        jdbc.update("""
                UPDATE trade_operation SET status = 'FAILED', last_error_code = 'GATEWAY_RESULT_UNCERTAIN'
                WHERE id = ?
                """, operation);
        String retryOperation = "/api/admin/trade-operations/{operationId}/retry";
        mvc.perform(post(retryOperation, operation).header("Authorization", bearer(OWNER)))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE sys_user SET role_type = ? WHERE id = ?", UserRole.ADMIN.getCode(), OTHER);
        mvc.perform(post(retryOperation, operation).header("Authorization", bearer(OTHER)))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status FROM trade_operation WHERE id = ?", String.class, operation))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM trade_action_audit WHERE order_id = ? AND actor_id = ? AND object_id = ?
                """, Long.class, order, OTHER, operation)).isOne();

        String body = "{\"test\":\"operator-review-amount-conflict\"}";
        PaymentCommand wrong = new PaymentCommand(merchant, order, AMOUNT_MINOR + 1, "CNY");
        stubWebhook(body, receipt("operator-review-amount-conflict", "SUCCEEDED", wrong, BOOKED));
        postWebhook(body).andExpect(status().isOk());
        worker.runOnce();
        Long fact = jdbc.queryForObject("""
                SELECT id FROM trade_fact_inbox WHERE fact_key = 'operator-review-amount-conflict'
                """, Long.class);
        mvc.perform(post("/api/admin/trade-facts/{factId}/retry", fact).header("Authorization", bearer(OTHER)))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT status FROM trade_fact_inbox WHERE id = ?", String.class, fact))
                .isEqualTo("FAILED");
        assertOrder(order, OrderStatus.WAIT_PAY);
        assertThat(countReleaseTasks(order)).isZero();
        assertStocks(SESSION_CAPACITY - 1, ROUTE_CAPACITY);
    }

    @Test
    void adminReplaysExhaustedRefundSettlementFromTheOriginalFactWithoutSendingNewRefund() throws Exception {
        long order = newOrder();
        confirmCaptureForRefundTest(order);
        String refund = approveOrderRefundForTest(order, "review-exhausted-refund");
        stubSuccessfulRefundForTest("recoverable-refund-fact");
        jdbc.update("UPDATE route_session SET available_stock = total_stock WHERE id = ?", routeId);
        worker.runOnce();
        Long fact = jdbc.queryForObject("""
                SELECT id FROM trade_fact_inbox WHERE fact_key = 'recoverable-refund-fact' AND retry_count = 1
                """, Long.class);
        jdbc.update("""
                UPDATE trade_fact_inbox SET status = 'FAILED', retry_count = 8,
                    last_error_code = 'REFUND_FACT_REVIEW_REQUIRED'
                WHERE id = ?
                """, fact);
        jdbc.update("""
                INSERT INTO trade_exception (id, order_id, payment_id, refund_id, fact_id, exception_type,
                    dedupe_key, status, create_time_utc, update_time_utc)
                SELECT 95, order_id, payment_id, id, ?, 'REFUND_FACT_REVIEW_REQUIRED',
                    CONCAT('fact:', ?), 'MANUAL_REVIEW', create_time_utc, create_time_utc
                FROM refund_order WHERE merchant_refund_no = ?
                """, fact, fact, refund);
        assertOrder(order, OrderStatus.PAID);
        assertThat(countReleaseTasks(order)).isZero();

        jdbc.update("UPDATE route_session SET available_stock = total_stock - 1 WHERE id = ?", routeId);
        mvc.perform(post("/api/admin/trade-facts/{factId}/retry", fact).header("Authorization", bearer(OTHER)))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status FROM trade_fact_inbox WHERE id = ?", String.class, fact))
                .isEqualTo("PENDING");
        worker.runOnce();

        assertOrder(order, OrderStatus.CANCELLED);
        assertThat(refundStatusForTest(refund)).isEqualTo("SUCCEEDED");
        assertThat(countFacts("recoverable-refund-fact")).isOne();
        assertThat(countReleaseTasks(order)).isOne();
        verify(gateway, times(1)).requestRefund(any());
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
