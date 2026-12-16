package com.nfu.pettravel.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.PetTravelApplication;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.AppointmentOrder;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.RouteSessionStatus;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.inventory.InventoryGateway;
import com.nfu.pettravel.inventory.SessionInventoryGateway;
import com.nfu.pettravel.task.InventoryRecoveryTask;
import com.nfu.pettravel.task.OrderTimeoutTask;
import com.nfu.pettravel.utils.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;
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
import java.util.Locale;
import java.util.UUID;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(classes = {PetTravelApplication.class, SessionBookingMysqlRedisIntegrationTest.TimeFixture.class},
        properties = {
                "spring.flyway.enabled=true",
                "spring.flyway.baseline-on-migrate=true",
                "spring.flyway.baseline-version=0",
                "spring.flyway.locations=classpath:db/migration,classpath:db/session-cutover",
                "pettravel.sessions.booking-mode=SESSION",
                "pettravel.ai.enabled=true",
                "pettravel.ai.provider=openai-compatible",
                "pettravel.order.timeout-scan-initial-delay=3600000",
                "pettravel.inventory.recovery-initial-delay=3600000",
                "pettravel.inventory.reconcile-cron=-"
        })
class SessionBookingMysqlRedisIntegrationTest {
    private static final long OWNER_ID = 12_001L;
    private static final long PET_ID = 12_101L;
    private static final long OTHER_PET_ID = 12_102L;
    private static final long OUTSIDER_ID = 12_002L;
    private static final long ADMIN_ID = 12_003L;
    private static final String ADMIN_ROUTE_SESSIONS = "/api/admin/routes/{routeId}/sessions";
    private static final String ADMIN_SESSION = "/api/admin/sessions/{sessionId}";
    private static final String USER_SESSIONS = "/api/route/{routeId}/sessions";
    private static final String BOOK_SESSION = "/api/sessions/{sessionId}/book";
    private static final String RECOMMEND = "/api/ai/routes/recommend";
    private static final String RECOMMEND_TOOLS = RECOMMEND + "/tools";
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
    @Autowired private JwtUtils jwt;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private SessionBookingTransactionService bookingTransactions;
    @MockitoBean private ChatModel chatModel;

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
        jdbc.update("DELETE FROM ai_agent_step");
        jdbc.update("DELETE FROM ai_agent_proposal");
        jdbc.update("DELETE FROM ai_agent_task");
        jdbc.update("DELETE FROM ai_assistant_conversation");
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
    void rejectsGatewayCheckoutForAnOrderCreatedInDemoMode() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        long orderId = booking.book(OWNER_ID, firstSessionId, PET_ID).orderId();

        mvc.perform(post("/api/orders/{orderId}/payments", orderId)
                        .header("Authorization", bearer(OWNER_ID, UserRole.USER))
                        .header("Idempotency-Key", "demo-checkout-key")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isConflict());

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_attempt WHERE order_id = ?",
                Integer.class, orderId)).isZero();
        assertThat(orders.getById(orderId).getOrderStatus()).isEqualTo(OrderStatus.WAIT_PAY);
    }

    @Test
    void persistsFixedUtcPaymentDeadlineOnNewSessionOrder() {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);

        time.set(BOOKED_AT.plusMillis(995));
        long id = booking.book(OWNER_ID, firstSessionId, PET_ID).orderId();

        assertThat(jdbc.queryForObject("SELECT payment_deadline_at_utc FROM appointment_order WHERE id = ?",
                LocalDateTime.class, id)).isEqualTo(LocalDateTime.ofInstant(BOOKED_AT.plus(PAYMENT_TIMEOUT), ZoneOffset.UTC));
        assertThat(jdbc.queryForObject("SELECT payment_policy FROM appointment_order WHERE id = ?",
                String.class, id)).isEqualTo("DEMO");
        assertThat(orders.getById(id).getOrderAmount()).isEqualByComparingTo(SESSION_PRICE);
        assertSessionStock(firstSessionId, 1, 1);
        assertLegacyStock(LEGACY_CAPACITY);
    }

    @Test
    void capsPaymentAtDepartureWhenCurrentWindowOutlastsPublishedSession() {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        Instant departure = BOOKED_AT.plusSeconds(45);
        LocalDateTime departureUtc = LocalDateTime.ofInstant(departure, ZoneOffset.UTC);
        // 该场次可在原较短的支付窗口下发布，现在的两分钟窗口不能推迟实际出发。
        jdbc.update("""
                UPDATE route_session SET starts_at = ?, ends_at = ?, booking_deadline_at = ?
                WHERE id = ?
                """, departureUtc, departureUtc.plusHours(2), departureUtc.minusSeconds(30), firstSessionId);

        long id = booking.book(OWNER_ID, firstSessionId, PET_ID).orderId();

        assertThat(jdbc.queryForObject("SELECT payment_deadline_at_utc FROM appointment_order WHERE id = ?",
                LocalDateTime.class, id)).isEqualTo(departureUtc);
        time.set(departure);
        assertRejected(ErrorCode.ORDER_STATUS_INVALID, () -> orders.pay(id, OWNER_ID));
        assertThat(orders.getById(id).getPayTime()).isNull();
        timeout.cancelTimeoutOrders();
        timeout.cancelTimeoutOrders();

        assertThat(orders.getById(id).getOrderStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(releaseStates(id)).containsExactly(new ReleaseState(firstSessionId, "SUCCEEDED"));
        assertSessionStock(firstSessionId, 2, 2);
        assertLegacyStock(LEGACY_CAPACITY);
    }

    @Test
    void honorsStoredLongerWindowWhenChangedConfigurationWouldCloseTheOrder() {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        long id = booking.book(OWNER_ID, firstSessionId, PET_ID).orderId();
        Instant originalDeadline = BOOKED_AT.plus(Duration.ofMinutes(10));
        // 模拟由另一实例以十分钟窗口创建、后由当前两分钟配置的实例接手的订单。
        jdbc.update("UPDATE appointment_order SET payment_deadline_at_utc = ? WHERE id = ?",
                LocalDateTime.ofInstant(originalDeadline, ZoneOffset.UTC), id);
        time.set(originalDeadline.minusNanos(1_000));

        timeout.cancelTimeoutOrders();

        assertThat(orders.getById(id).getOrderStatus()).isEqualTo(OrderStatus.WAIT_PAY);
        assertThat(orders.pay(id, OWNER_ID)).isTrue();
        assertThat(orders.getById(id).getOrderStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(releaseStates(id)).isEmpty();
        assertSessionStock(firstSessionId, 1, 1);
        assertLegacyStock(LEGACY_CAPACITY);
    }

    @Test
    void listsAvailableSessionsOnTheLocalDepartureDate() throws Exception {
        LocalDateTime previousDay = LocalDateTime.parse("2035-03-02T15:59:59");
        LocalDateTime localMidnight = LocalDateTime.parse("2035-03-02T16:00:00");
        addSession(firstSessionId, routeId, previousDay, previousDay.plusHours(1), 2);
        addSession(secondSessionId, routeId, localMidnight, localMidnight.plusHours(1), 3);

        mvc.perform(get(USER_SESSIONS, routeId).param("date", "2035-03-03"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(USER_SESSIONS, routeId).param("date", "2035-03-03")
                        .header("Authorization", bearer(OWNER_ID, UserRole.USER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.bookingEnabled").value(true))
                .andExpect(jsonPath("$.data.legacyBookingEnabled").value(false))
                .andExpect(jsonPath("$.data.sessions.length()").value(1))
                .andExpect(jsonPath("$.data.sessions[0].sessionId").value(Long.toString(secondSessionId)))
                .andExpect(jsonPath("$.data.sessions[0].startsAt").value("2035-03-02T16:00:00Z"))
                .andExpect(jsonPath("$.data.sessions[0].availableStock").value(3));
    }

    @Test
    void recommendsSessionRatherThanLegacyRouteInventoryOnShanghaiDepartureDate() throws Exception {
        LocalDateTime previousDay = LocalDateTime.parse("2035-03-02T15:59:59");
        LocalDateTime localMidnight = LocalDateTime.parse("2035-03-02T16:00:00");
        addSession(firstSessionId, routeId, previousDay, previousDay.plusHours(1), 2);
        addSession(secondSessionId, routeId, localMidnight, localMidnight.plusHours(1), 3);

        mockUnavailableRecommendationModel();
        for (String endpoint : List.of(RECOMMEND, RECOMMEND_TOOLS)) {
            requestRecommendation(endpoint, PET_ID, "2035-03-03", 40)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.mode").value("RULE_FALLBACK"))
                    .andExpect(jsonPath("$.data.fallbackReason").value("MODEL_UNAVAILABLE"))
                    .andExpect(jsonPath("$.data.routes.length()").value(1))
                    .andExpect(jsonPath("$.data.routes[0].routeId").value(Long.toString(routeId)))
                    .andExpect(jsonPath("$.data.routes[0].sessionId").value(Long.toString(secondSessionId)))
                    .andExpect(jsonPath("$.data.routes[0].startsAt").value("2035-03-02T16:00:00Z"))
                    .andExpect(jsonPath("$.data.routes[0].endsAt").value("2035-03-02T17:00:00Z"))
                    .andExpect(jsonPath("$.data.routes[0].price").value(38.50))
                    .andExpect(jsonPath("$.data.routes[0].availableStock").value(3));
        }
    }

    @Test
    void excludesUnavailableSessionsAndRoutesBeforeTheModelCall() throws Exception {
        long firstExcluded = routeId * 10;
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 3);
        addSession(firstExcluded, routeId, FIRST_START, FIRST_END, 0);
        addSession(firstExcluded + 1, routeId, FIRST_START, FIRST_END, 3);
        addSession(firstExcluded + 2, routeId, FIRST_START, FIRST_END, 3);
        addSession(firstExcluded + 3, routeId, FIRST_START, FIRST_END, 3);
        addSession(firstExcluded + 4, routeId, FIRST_START, FIRST_END, 3);
        addSession(firstExcluded + 5, routeId, FIRST_START, FIRST_END, 3);
        addSession(firstExcluded + 6, routeId, FIRST_START, FIRST_END, 3);
        insertRoute(otherRouteId);
        addSession(secondSessionId, otherRouteId, FIRST_START, FIRST_END, 3);
        jdbc.update("UPDATE camp_route SET available_stock = 0 WHERE id = ?", routeId);
        jdbc.update("UPDATE camp_route SET status = 0 WHERE id = ?", otherRouteId);
        jdbc.update("UPDATE route_session SET status = ? WHERE id = ?", RouteSessionStatus.DRAFT.getCode(),
                firstExcluded + 1);
        jdbc.update("UPDATE route_session SET status = ? WHERE id = ?", RouteSessionStatus.CANCELLED.getCode(),
                firstExcluded + 2);
        jdbc.update("UPDATE route_session SET status = ? WHERE id = ?", RouteSessionStatus.SALES_STOPPED.getCode(),
                firstExcluded + 3);
        jdbc.update("UPDATE route_session SET booking_deadline_at = ? WHERE id = ?",
                BOOKED_AT.atOffset(ZoneOffset.UTC).toLocalDateTime(), firstExcluded + 4);
        jdbc.update("UPDATE route_session SET inventory_ready = 0 WHERE id = ?", firstExcluded + 5);
        jdbc.update("UPDATE route_session SET price = 40.01 WHERE id = ?", firstExcluded + 6);

        mockUnavailableRecommendationModel();
        for (String endpoint : List.of(RECOMMEND, RECOMMEND_TOOLS)) {
            requestRecommendation(endpoint, PET_ID, "2035-03-03", 40)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.mode").value("RULE_FALLBACK"))
                    .andExpect(jsonPath("$.data.routes.length()").value(1))
                    .andExpect(jsonPath("$.data.routes[0].sessionId").value(Long.toString(firstSessionId)));
            requestRecommendation(endpoint, PET_ID, "2035-03-03", 38)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.mode").value("NO_CANDIDATES"))
                    .andExpect(jsonPath("$.data.routes").isEmpty());
        }
        verify(chatModel, times(2)).call(any(Prompt.class));
    }

    @Test
    void ignoresHistoricalNullDatesButFiltersCurrentOverlapsForTheExactPet() throws Exception {
        insertRoute(otherRouteId);
        long adjacentSessionId = routeId + 3;
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        addSession(secondSessionId, otherRouteId, FIRST_START.plusMinutes(15), FIRST_END.plusHours(1), 2);
        addSession(adjacentSessionId, otherRouteId, FIRST_END, FIRST_END.plusHours(1), 2);
        long orderId = booking.book(OWNER_ID, firstSessionId, PET_ID).orderId();
        jdbc.update("""
                INSERT INTO appointment_order
                    (id, user_id, pet_id, route_id, order_status, create_time, update_time, is_deleted)
                VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, 17_111L, OWNER_ID, PET_ID, otherRouteId, OrderStatus.WAIT_PAY.getCode());

        mockUnavailableRecommendationModel();
        for (String endpoint : List.of(RECOMMEND, RECOMMEND_TOOLS)) {
            requestRecommendation(endpoint, PET_ID, "2035-03-03", 40)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.routes.length()").value(1))
                    .andExpect(jsonPath("$.data.routes[0].sessionId").value(Long.toString(adjacentSessionId)));
            requestRecommendation(endpoint, OTHER_PET_ID, "2035-03-03", 40)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.routes.length()").value(3));
        }
        assertThat(orders.getById(orderId).getOrderStatus()).isEqualTo(OrderStatus.WAIT_PAY);
        assertSessionStock(firstSessionId, 1, 1);
        assertSessionStock(secondSessionId, 2, 2);
        assertSessionStock(adjacentSessionId, 2, 2);
    }

    @Test
    void rejectsForeignAndIneligiblePetsBeforeInvokingEitherRecommendationModel() throws Exception {
        insertUser(OUTSIDER_ID);
        long outsiderPetId = 12_198L;
        insertPet(OUTSIDER_ID, outsiderPetId);
        jdbc.update("UPDATE pet_info SET vaccine_status = 0 WHERE id = ?", OTHER_PET_ID);
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);

        for (String endpoint : List.of(RECOMMEND, RECOMMEND_TOOLS)) {
            requestRecommendation(endpoint, outsiderPetId, "2035-03-03", 40)
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value(ErrorCode.PET_NOT_FOUND.getCode()));
            requestRecommendation(endpoint, OTHER_PET_ID, "2035-03-03", 40)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(ErrorCode.PET_NOT_ELIGIBLE.getCode()));
        }
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test
    void ordinaryModelReturnsTheCanonicalSessionAtTheRequestedDate() throws Exception {
        long exactSessionId = 9_007_199_254_740_993L;
        addSession(exactSessionId, routeId, FIRST_START, FIRST_END, 2);
        when(chatModel.getDefaultOptions()).thenReturn(ChatOptions.builder().build());
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            assertThat(prompt.getContents()).contains("2035-03-03", Long.toString(exactSessionId))
                    .doesNotContain("Mochi", "\"userId\"");
            return modelText(modelSessionPair(routeId, exactSessionId));
        });

        requestRecommendation(RECOMMEND, PET_ID, "2035-03-03", 40)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("MODEL"))
                .andExpect(jsonPath("$.data.routes[0].sessionId").value(Long.toString(exactSessionId)))
                .andExpect(jsonPath("$.data.routes[0].title").value(ROUTE_TITLE))
                .andExpect(jsonPath("$.data.routes[0].price").value(38.50))
                .andExpect(jsonPath("$.data.routes[0].availableStock").value(2));
        assertSessionStock(exactSessionId, 2, 2);
        assertThat(orders.listOwnedOrders(OWNER_ID, null)).isEmpty();
    }

    @Test
    void rejectsModelFabricationAndCrossedRouteSessionPairs() throws Exception {
        insertRoute(otherRouteId);
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        addSession(secondSessionId, otherRouteId, FIRST_START, FIRST_END, 2);
        when(chatModel.getDefaultOptions()).thenReturn(ChatOptions.builder().build());
        String addedInventedField = """
                {"sessions":[{"routeId":"%d","sessionId":"%d","availableStock":999}]}
                """.formatted(routeId, firstSessionId);
        when(chatModel.call(any(Prompt.class))).thenReturn(modelText(modelSessionPair(routeId, secondSessionId)),
                modelText(modelSessionPair(routeId, 9_999_999L)), modelText(addedInventedField));

        for (int attempt = 0; attempt < 3; attempt++) {
            requestRecommendation(RECOMMEND, PET_ID, "2035-03-03", 40)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.mode").value("RULE_FALLBACK"))
                    .andExpect(jsonPath("$.data.fallbackReason").value("INVALID_RESPONSE"))
                    .andExpect(jsonPath("$.data.routes.length()").value(2))
                    .andExpect(jsonPath("$.data.routes[0].sessionId").value(Long.toString(firstSessionId)))
                    .andExpect(jsonPath("$.data.routes[0].routeId").value(Long.toString(routeId)))
                    .andExpect(jsonPath("$.data.routes[1].sessionId").value(Long.toString(secondSessionId)))
                    .andExpect(jsonPath("$.data.routes[1].routeId").value(Long.toString(otherRouteId)));
        }
    }

    @Test
    void toolReturnsOnlyIssuedPairsAndRejectsAnUnissuedPairFromTheSameRequest() throws Exception {
        insertRoute(otherRouteId);
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        addSession(secondSessionId, otherRouteId, FIRST_START, FIRST_END, 2);
        long previousDaySessionId = routeId + 3;
        LocalDateTime previousDay = LocalDateTime.parse("2035-03-02T15:45:00");
        addSession(previousDaySessionId, routeId, previousDay, previousDay.plusHours(1), 2);
        jdbc.update("UPDATE route_session SET price = 37.00 WHERE id = ?", firstSessionId);
        jdbc.update("UPDATE route_session SET price = 35.00 WHERE id = ?", previousDaySessionId);
        when(chatModel.getDefaultOptions()).thenReturn(ChatOptions.builder().build());
        AssistantMessage.ToolCall search = new AssistantMessage.ToolCall("search-real", "function",
                "searchAvailableRoutes", "{\"budget\":\"37\"}");
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            String toolData = toolResultText(prompt);
            if (toolData.isEmpty()) {
                return modelToolCall(search);
            }
            assertThat(toolData).contains(Long.toString(firstSessionId), "2035-03-03T01:00:00Z")
                    .doesNotContain(Long.toString(secondSessionId), Long.toString(previousDaySessionId), "Mochi");
            return modelText(modelSessionPair(routeId, firstSessionId));
        });

        requestRecommendation(RECOMMEND_TOOLS, PET_ID, "2035-03-03", 40)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("MODEL"))
                .andExpect(jsonPath("$.data.routes.length()").value(1))
                .andExpect(jsonPath("$.data.routes[0].sessionId").value(Long.toString(firstSessionId)))
                .andExpect(jsonPath("$.data.routes[0].price").value(37));

        doReturn(modelToolCall(search), modelText(modelSessionPair(otherRouteId, secondSessionId)))
                .when(chatModel).call(any(Prompt.class));
        requestRecommendation(RECOMMEND_TOOLS, PET_ID, "2035-03-03", 40)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("RULE_FALLBACK"))
                .andExpect(jsonPath("$.data.fallbackReason").value("INVALID_RESPONSE"));
        assertSessionStock(firstSessionId, 2, 2);
        assertSessionStock(secondSessionId, 2, 2);
        assertThat(orders.listOwnedOrders(OWNER_ID, null)).isEmpty();
    }

    @Test
    void toolCannotChangeTheAuthorizedPetOrExtendTheBudget() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        when(chatModel.getDefaultOptions()).thenReturn(ChatOptions.builder().build());
        AssistantMessage.ToolCall wrongPet = new AssistantMessage.ToolCall("outside-pet", "function",
                "getMyPetInfo", "{\"petId\":\"12102\"}");
        AssistantMessage.ToolCall overBudget = new AssistantMessage.ToolCall("over-budget", "function",
                "searchAvailableRoutes", "{\"budget\":\"41\"}");
        when(chatModel.call(any(Prompt.class))).thenReturn(modelToolCall(wrongPet), modelToolCall(overBudget));

        for (int attempt = 0; attempt < 2; attempt++) {
            requestRecommendation(RECOMMEND_TOOLS, PET_ID, "2035-03-03", 40)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.mode").value("RULE_FALLBACK"))
                    .andExpect(jsonPath("$.data.fallbackReason").value("MODEL_UNAVAILABLE"))
                    .andExpect(jsonPath("$.data.routes[0].sessionId").value(Long.toString(firstSessionId)));
        }
        verify(chatModel, times(2)).call(any(Prompt.class));
        assertSessionStock(firstSessionId, 2, 2);
    }

    private void mockUnavailableRecommendationModel() {
        when(chatModel.getDefaultOptions()).thenReturn(ChatOptions.builder().build());
        when(chatModel.call(any(Prompt.class))).thenThrow(new IllegalStateException("Offline model fixture"));
    }

    private ResultActions requestRecommendation(String endpoint, long petId, String date, int budget) throws Exception {
        return mvc.perform(post(endpoint).header("Authorization", bearer(OWNER_ID, UserRole.USER))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"budget":%d,"petId":"%d","requirements":"带宠物散步","date":"%s"}
                        """.formatted(budget, petId, date)));
    }

    private static String modelSessionPair(long route, long session) {
        return """
                {"sessions":[{"routeId":"%d","sessionId":"%d"}]}
                """.formatted(route, session);
    }

    private static ChatResponse modelText(String output) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(output))));
    }

    private static ChatResponse modelToolCall(AssistantMessage.ToolCall call) {
        AssistantMessage message = AssistantMessage.builder().content("").toolCalls(List.of(call)).build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    private static String toolResultText(Prompt prompt) {
        return prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast)
                .map(message -> message.getResponses().toString())
                .reduce("", String::concat);
    }

    @Test
    void createsAndPublishesTwoIndependentSessionsOnlyAsCurrentDatabaseAdmin() throws Exception {
        String forgedAdminRole = bearer(OWNER_ID, UserRole.ADMIN);
        mvc.perform(post(ADMIN_ROUTE_SESSIONS, routeId).contentType(MediaType.APPLICATION_JSON)
                        .content(sessionDefinition(FIRST_START, FIRST_END, 2)))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(ADMIN_ROUTE_SESSIONS, routeId).contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", forgedAdminRole)
                        .content(sessionDefinition(FIRST_START, FIRST_END, 2)))
                .andExpect(status().isForbidden());
        mvc.perform(get(ADMIN_ROUTE_SESSIONS, routeId).header("Authorization", forgedAdminRole))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM route_session", Integer.class)).isZero();

        String admin = insertAdmin();
        long first = createDraft(admin, FIRST_START, FIRST_END, 2);
        long second = createDraft(admin, FIRST_END, FIRST_END.plusHours(2), 3);
        assertThat(first).isNotEqualTo(second);
        mvc.perform(get(USER_SESSIONS, routeId).header("Authorization", bearer(OWNER_ID, UserRole.USER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sessions.length()").value(0));
        mvc.perform(post(ADMIN_SESSION + "/publish", first).header("Authorization", forgedAdminRole))
                .andExpect(status().isForbidden());
        publish(admin, first);
        publish(admin, second);

        mvc.perform(get(ADMIN_ROUTE_SESSIONS, routeId).header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2));
        mvc.perform(get(ADMIN_SESSION, first).header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(RouteSessionStatus.PUBLISHED.getCode()))
                .andExpect(jsonPath("$.data.activeOrders").value(0))
                .andExpect(jsonPath("$.data.totalStock").value(2));
        mvc.perform(get(USER_SESSIONS, routeId).param("date", "2035-03-03")
                        .header("Authorization", bearer(OWNER_ID, UserRole.USER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sessions[0].sessionId").value(Long.toString(first)))
                .andExpect(jsonPath("$.data.sessions[1].sessionId").value(Long.toString(second)));
        assertSessionStock(first, 2, 2);
        assertSessionStock(second, 3, 3);
        assertLegacyStock(LEGACY_CAPACITY);
    }

    @Test
    void rejectsBookingAmountOverridesAndOtherUsersPetsWithoutChangingStock() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        insertUser(OUTSIDER_ID);
        String owner = bearer(OWNER_ID, UserRole.USER);
        String outsider = bearer(OUTSIDER_ID, UserRole.USER);
        mvc.perform(post(BOOK_SESSION, firstSessionId).contentType(MediaType.APPLICATION_JSON)
                        .content(petBody(PET_ID)))
                .andExpect(status().isUnauthorized());
        requestBooking(owner, firstSessionId, "{\"petId\":\"" + PET_ID + "\",\"amount\":0.01}")
                .andExpect(status().isBadRequest());
        requestBooking(owner, firstSessionId, "{\"petId\":" + PET_ID + ".5}")
                .andExpect(status().isBadRequest());
        requestBooking(outsider, firstSessionId, petBody(PET_ID))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.PET_NOT_OWNED.getCode()));
        assertThat(orders.listOwnedOrders(OWNER_ID, null)).isEmpty();
        assertThat(orders.listOwnedOrders(OUTSIDER_ID, null)).isEmpty();
        assertSessionStock(firstSessionId, 2, 2);

        requestBooking(owner, firstSessionId, "{\"petId\":" + PET_ID + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orderId").isString())
                .andExpect(jsonPath("$.data.sessionId").value(Long.toString(firstSessionId)))
                .andExpect(jsonPath("$.data.amount").value(38.5))
                .andExpect(jsonPath("$.data.currency").value("CNY"))
                .andExpect(jsonPath("$.data.orderStatus").value(OrderStatus.WAIT_PAY.getCode()));
        assertSessionStock(firstSessionId, 1, 1);
    }

    @Test
    void preservesOrderSnapshotAndHistoricalNullsAfterSessionPriceAndRouteTitleChanges() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 3);
        insertUser(OUTSIDER_ID);
        long historicalId = 15_001L;
        jdbc.update("""
                INSERT INTO appointment_order
                    (id, user_id, pet_id, route_id, order_status, create_time, update_time, is_deleted)
                VALUES (?, ?, ?, ?, 2, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, historicalId, OWNER_ID, PET_ID, routeId);
        String owner = bearer(OWNER_ID, UserRole.USER);
        String admin = insertAdmin();
        String bookedId = responseData(requestBooking(owner, firstSessionId, petBody(PET_ID))
                .andExpect(status().isOk()).andReturn()).path("orderId").asText();
        requestBooking(owner, firstSessionId, petBody(OTHER_PET_ID)).andExpect(status().isOk());
        assertSessionStock(firstSessionId, 1, 1);

        editSession(admin, firstSessionId, "{\"totalStock\":1}").andExpect(status().isConflict());
        editSession(admin, firstSessionId, "{\"startsAt\":\"2035-03-03T01:15:00Z\"}")
                .andExpect(status().isConflict());
        assertSessionStock(firstSessionId, 1, 1);
        editSession(admin, firstSessionId, "{\"price\":67.50,\"totalStock\":4}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.price").value(67.5))
                .andExpect(jsonPath("$.data.availableStock").value(2));
        jdbc.update("UPDATE camp_route SET title = 'Updated route title' WHERE id = ?", routeId);
        assertSessionStock(firstSessionId, 2, 2);
        assertLegacyStock(LEGACY_CAPACITY);

        JsonNode orderPage = responseData(mvc.perform(get("/api/order/mine").header("Authorization", owner))
                .andExpect(status().isOk()).andReturn());
        assertThat(orderPage.path("orders").size()).isEqualTo(3);
        JsonNode current = orderRow(orderPage, bookedId);
        assertThat(current.path("sessionId").asText()).isEqualTo(Long.toString(firstSessionId));
        assertThat(current.path("orderAmount").decimalValue()).isEqualByComparingTo(SESSION_PRICE);
        assertThat(current.path("currency").asText()).isEqualTo("CNY");
        assertThat(current.path("routeTitleSnapshot").asText()).isEqualTo(ROUTE_TITLE);
        assertThat(current.path("sessionStartsAt").asText()).isEqualTo(FIRST_START.toInstant(ZoneOffset.UTC).toString());
        assertThat(current.path("sessionEndsAt").asText()).isEqualTo(FIRST_END.toInstant(ZoneOffset.UTC).toString());
        JsonNode historical = orderRow(orderPage, Long.toString(historicalId));
        for (String field : List.of("sessionId", "orderAmount", "currency",
                "routeTitleSnapshot", "sessionStartsAt", "sessionEndsAt")) {
            JsonNode value = historical.path(field);
            assertThat(value.isNull() || value.isMissingNode()).as("Historical %s stays unknown", field).isTrue();
        }
        mvc.perform(get("/api/order/mine").header("Authorization", bearer(OUTSIDER_ID, UserRole.USER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orders.length()").value(0));
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"WAIT_PAY", "PAID", "COMPLETED"})
    void mayStopSalesButCannotCancelOrMoveASessionWithAnEffectiveOrder(OrderStatus orderStatus) throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        String admin = insertAdmin();
        long orderId = booking.book(OWNER_ID, firstSessionId, PET_ID).orderId();
        if (orderStatus != OrderStatus.WAIT_PAY) {
            assertThat(orders.pay(orderId, OWNER_ID)).isTrue();
        }
        if (orderStatus == OrderStatus.COMPLETED) {
            assertThat(orders.complete(orderId)).isTrue();
        }
        mvc.perform(post(ADMIN_SESSION + "/stop-sales", firstSessionId).header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(RouteSessionStatus.SALES_STOPPED.getCode()))
                .andExpect(jsonPath("$.data.activeOrders").value(1));
        mvc.perform(post(ADMIN_SESSION + "/cancel", firstSessionId).header("Authorization", admin))
                .andExpect(status().isConflict());
        editSession(admin, firstSessionId, "{\"endsAt\":\"2035-03-03T03:30:00Z\"}")
                .andExpect(status().isConflict());
        assertThat(orders.getById(orderId).getOrderStatus()).isEqualTo(orderStatus);
        assertThat(releaseStates(orderId)).isEmpty();
        assertSessionStock(firstSessionId, 1, 1);
    }

    @Test
    void letsStoppedSessionOrdersPayOrCancelAndCancelsOnlyTheEmptySession() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 3);
        addSession(secondSessionId, routeId, FIRST_END, FIRST_END.plusHours(2), 1);
        String admin = insertAdmin();
        String owner = bearer(OWNER_ID, UserRole.USER);
        long payOrder = booking.book(OWNER_ID, firstSessionId, PET_ID).orderId();
        long cancelOrder = booking.book(OWNER_ID, firstSessionId, OTHER_PET_ID).orderId();
        mvc.perform(post(ADMIN_SESSION + "/stop-sales", firstSessionId).header("Authorization", admin))
                .andExpect(status().isOk());
        requestBooking(owner, firstSessionId, petBody(PET_ID)).andExpect(status().isConflict());
        mvc.perform(post("/api/order/{orderId}/pay", payOrder).header("Authorization", owner))
                .andExpect(status().isOk());
        mvc.perform(post("/api/order/{orderId}/cancel", cancelOrder).header("Authorization", owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value(true));
        mvc.perform(post(ADMIN_SESSION + "/cancel", secondSessionId).header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(RouteSessionStatus.CANCELLED.getCode()));
        requestBooking(owner, secondSessionId, petBody(OTHER_PET_ID)).andExpect(status().isConflict());
        assertThat(orders.getById(payOrder).getOrderStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(orders.getById(cancelOrder).getOrderStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(releaseStates(cancelOrder)).containsExactly(new ReleaseState(firstSessionId, "SUCCEEDED"));
        assertSessionStock(firstSessionId, 2, 2);
        assertSessionStock(secondSessionId, 1, 1);
        assertLegacyStock(LEGACY_CAPACITY);
    }

    @Test
    void withholdsNewlyPublishedSessionUntilDurableRecoveryInitializesRedis() throws Exception {
        String admin = insertAdmin();
        String owner = bearer(OWNER_ID, UserRole.USER);
        long sessionId = createDraft(admin, FIRST_START, FIRST_END, 2);
        InventoryGateway gateway = sessionInventory.gateway();
        String token = gateway.tryAcquireReconciliationLock(sessionId);
        assertThat(token).isNotNull();
        try {
            mvc.perform(post(ADMIN_SESSION + "/publish", sessionId).header("Authorization", admin))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.inventoryReady").value(false));
            mvc.perform(get(USER_SESSIONS, routeId).header("Authorization", owner))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.sessions.length()").value(0));
            requestBooking(owner, sessionId, petBody(PET_ID))
                    .andExpect(status().isServiceUnavailable());
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM inventory_compensation_task
                    WHERE session_id = ? AND task_type = 'SESSION_RECONCILE' AND task_status = 'PENDING'
                    """, Integer.class, sessionId)).isEqualTo(1);
        } finally {
            gateway.releaseReconciliationLock(sessionId, token);
        }
        recovery.retryDurableTasks();
        mvc.perform(get(USER_SESSIONS, routeId).param("date", "2035-03-03").header("Authorization", owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sessions[0].sessionId").value(Long.toString(sessionId)));
        assertSessionStock(sessionId, 2, 2);
    }

    @Test
    void reconcilesCapacityOfStoppedSessionAfterItsAbandonedReservationExpires() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        long abandonedOrderId = 17_002L;
        sessionInventory.gateway().reserve(firstSessionId, abandonedOrderId, 1);
        String pendingKey = "pettravel:session-inventory:{" + firstSessionId + "}:pending-reservations";
        redis.opsForZSet().add(pendingKey, Long.toString(abandonedOrderId), System.currentTimeMillis() - 1_000);
        assertSessionStock(firstSessionId, 2, 1);

        String admin = insertAdmin();
        mvc.perform(post(ADMIN_SESSION + "/stop-sales", firstSessionId).header("Authorization", admin))
                .andExpect(status().isOk());
        editSession(admin, firstSessionId, "{\"totalStock\":4}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.inventoryReady").value(false));
        assertSessionStock(firstSessionId, 4, 1);

        recovery.recoverExpiredReservations();
        recovery.retryDurableTasks();

        assertThat(redis.opsForZSet().score(pendingKey, Long.toString(abandonedOrderId))).isNull();
        assertSessionStock(firstSessionId, 4, 4);
        assertLegacyStock(LEGACY_CAPACITY);
        mvc.perform(get(ADMIN_SESSION, firstSessionId).header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.inventoryReady").value(true))
                .andExpect(jsonPath("$.data.status").value(RouteSessionStatus.SALES_STOPPED.getCode()));
    }

    @Test
    void periodicallyReconcilesAStoppedSessionEvenIfItsCapacityTaskAlreadyCompleted() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        String admin = insertAdmin();
        mvc.perform(post(ADMIN_SESSION + "/stop-sales", firstSessionId).header("Authorization", admin))
                .andExpect(status().isOk());
        InventoryGateway gateway = sessionInventory.gateway();
        String lock = gateway.tryAcquireReconciliationLock(firstSessionId);
        assertThat(lock).isNotNull();
        try {
            editSession(admin, firstSessionId, "{\"totalStock\":4}")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.inventoryReady").value(false));
            // 模拟旧工作实例的完成通知先于本次任务重试落库。
            assertThat(jdbc.update("""
                    UPDATE inventory_compensation_task SET task_status = 'SUCCEEDED'
                    WHERE session_id = ? AND task_type = 'SESSION_RECONCILE'
                    """, firstSessionId)).isEqualTo(1);
        } finally {
            gateway.releaseReconciliationLock(firstSessionId, lock);
        }
        assertSessionStock(firstSessionId, 4, 2);

        recovery.reconcileRedisWithMysql();

        assertSessionStock(firstSessionId, 4, 4);
        assertLegacyStock(LEGACY_CAPACITY);
    }

    @Test
    void stopsSalesBeforeAnInFlightBookingCanUseItsReservedSlot() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        String admin = insertAdmin();
        String owner = bearer(OWNER_ID, UserRole.USER);
        ExecutorService requester = Executors.newSingleThreadExecutor();
        TransactionStatus stopTransaction = beginReadCommitted();
        try {
            lockSessionForTest(firstSessionId);
            Future<Integer> bookingStatus = requester.submit(() -> requestBooking(owner, firstSessionId, petBody(PET_ID))
                    .andReturn().getResponse().getStatus());
            // 真实 MySQL 会话正在等待场次行锁，此时 Redis 已预扣且数据库还没有订单。
            awaitWaitingSessionLock();
            assertSessionStock(firstSessionId, 2, 1);
            assertThat(bookingStatus.isDone()).isFalse();
            mvc.perform(post(ADMIN_SESSION + "/stop-sales", firstSessionId).header("Authorization", admin))
                    .andExpect(status().isOk());
            transactionManager.commit(stopTransaction);

            assertThat(bookingStatus.get(15, TimeUnit.SECONDS)).isEqualTo(409);
            assertThat(orders.listOwnedOrders(OWNER_ID, null)).isEmpty();
            assertSessionStock(firstSessionId, 2, 2);
            assertLegacyStock(LEGACY_CAPACITY);
        } finally {
            endConcurrencyFixture(stopTransaction, requester);
        }
    }

    @Test
    void preservesBookingThatCommitsWhileAdministratorIsWaitingToStopSales() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        String admin = insertAdmin();
        String owner = bearer(OWNER_ID, UserRole.USER);
        long orderId = 17_001L;
        sessionInventory.gateway().reserve(firstSessionId, orderId, 1);
        ExecutorService requester = Executors.newSingleThreadExecutor();
        TransactionStatus bookingTransaction = beginReadCommitted();
        try {
            bookingTransactions.createBooking(orderId, OWNER_ID, routeId, firstSessionId, PET_ID);
            Future<Integer> stopStatus = requester.submit(() -> mvc.perform(post(ADMIN_SESSION + "/stop-sales",
                            firstSessionId).header("Authorization", admin)).andReturn().getResponse().getStatus());
            // 固定真实预约事务的提交顺序，避免依赖两个测试线程的随机调度。
            awaitWaitingSessionLock();
            assertThat(stopStatus.isDone()).isFalse();
            transactionManager.commit(bookingTransaction);

            assertThat(stopStatus.get(15, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(sessionReconciliation.resolveReservation(firstSessionId, orderId)).isTrue();
            requestBooking(owner, firstSessionId, petBody(OTHER_PET_ID)).andExpect(status().isConflict());
            mvc.perform(post("/api/order/{orderId}/pay", orderId).header("Authorization", owner))
                    .andExpect(status().isOk());
            assertThat(orders.getById(orderId).getOrderStatus()).isEqualTo(OrderStatus.PAID);
            assertSessionStock(firstSessionId, 1, 1);
            assertLegacyStock(LEGACY_CAPACITY);
        } finally {
            endConcurrencyFixture(bookingTransaction, requester);
        }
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
        assertThat(jdbc.queryForObject("SELECT payment_deadline_at_utc FROM appointment_order WHERE id = ?",
                LocalDateTime.class, historicalId)).isNull();
        assertThat(jdbc.queryForObject("SELECT payment_policy FROM appointment_order WHERE id = ?",
                String.class, historicalId)).isNull();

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

    private String insertAdmin() {
        insertUser(ADMIN_ID);
        jdbc.update("UPDATE sys_user SET role_type = ? WHERE id = ?", UserRole.ADMIN.getCode(), ADMIN_ID);
        return bearer(ADMIN_ID, UserRole.ADMIN);
    }

    private String sessionDefinition(LocalDateTime startsAt, LocalDateTime endsAt, int capacity) {
        return """
                {"startsAt":"%s","endsAt":"%s","bookingDeadlineAt":"%s","price":38.50,"totalStock":%d}
                """.formatted(startsAt.toInstant(ZoneOffset.UTC), endsAt.toInstant(ZoneOffset.UTC),
                        BOOKING_DEADLINE.toInstant(ZoneOffset.UTC), capacity);
    }

    private long createDraft(String admin, LocalDateTime startsAt, LocalDateTime endsAt, int capacity) throws Exception {
        MvcResult result = mvc.perform(post(ADMIN_ROUTE_SESSIONS, routeId).header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(sessionDefinition(startsAt, endsAt, capacity)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sessionId").isString())
                .andExpect(jsonPath("$.data.status").value(RouteSessionStatus.DRAFT.getCode()))
                .andExpect(jsonPath("$.data.inventoryReady").value(false))
                .andReturn();
        return Long.parseLong(responseData(result).path("sessionId").asText());
    }

    private void publish(String admin, long sessionId) throws Exception {
        mvc.perform(post(ADMIN_SESSION + "/publish", sessionId).header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.inventoryReady").value(true));
    }

    private ResultActions editSession(String admin, long sessionId, String body) throws Exception {
        return mvc.perform(patch(ADMIN_SESSION, sessionId).header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void agentConfirmationIsOwnerScopedIdempotentAndRecoversCommittedOrder() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        insertUser(OUTSIDER_ID);
        AgentFixture fixture = proposeTrip();
        assertSessionStock(firstSessionId, 2, 2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM appointment_order", Integer.class)).isZero();
        mvc.perform(post(fixture.path() + "/confirm").header("Authorization", bearer(OUTSIDER_ID, UserRole.USER))
                        .contentType(MediaType.APPLICATION_JSON).content(fixture.confirmation()))
                .andExpect(status().isNotFound());

        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            Callable<Integer> confirm = () -> {
                start.await();
                return agentConfirm(fixture).andReturn().getResponse().getStatus();
            };
            var first = pool.submit(confirm);
            var second = pool.submit(confirm);
            start.countDown();
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS))).containsOnly(200);
        } finally {
            pool.shutdownNow();
        }
        JsonNode replay = responseData(agentConfirm(fixture).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.task.state").value("BOOKED")).andReturn());
        String order = replay.path("proposal").path("orderId").asText();
        assertThat(order).matches("[0-9]+");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM appointment_order", Integer.class)).isEqualTo(1);
        assertSessionStock(firstSessionId, 1, 1);
        assertLegacyStock(LEGACY_CAPACITY);

        // 模拟订单已提交而 Agent 尚未写入最终状态的进程中断。
        jdbc.update("UPDATE ai_agent_task SET state='CONFIRMING' WHERE id=?", fixture.id());
        jdbc.update("UPDATE ai_agent_proposal SET state='CLAIMED' WHERE task_id=?", fixture.id());
        mvc.perform(get(fixture.path()).header("Authorization", bearer(OWNER_ID, UserRole.USER)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.proposal.orderId").value(order));
        assertSessionStock(firstSessionId, 1, 1);
    }

    @Test
    void agentChecksPriceUnderSessionLockAndRestoresRedisOnRejection() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        AgentFixture fixture = proposeTrip();
        TransactionStatus locked = beginReadCommitted();
        var worker = Executors.newSingleThreadExecutor();
        try {
            lockSessionForTest(firstSessionId);
            Future<Integer> confirmation = worker.submit(() ->
                    agentConfirm(fixture).andReturn().getResponse().getStatus());
            awaitWaitingSessionLock();
            jdbc.update("UPDATE route_session SET price=45 WHERE id=?", firstSessionId);
            transactionManager.commit(locked);
            assertThat(confirmation.get(15, TimeUnit.SECONDS)).isEqualTo(409);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM appointment_order", Integer.class)).isZero();
            assertSessionStock(firstSessionId, 2, 2);
        } finally {
            endConcurrencyFixture(locked, worker);
        }
    }

    @Test
    void agentRejectsExpiredAndRevokedOffersWithoutStockChanges() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        AgentFixture expired = proposeTrip();
        jdbc.update("UPDATE ai_agent_proposal SET expires_at=UTC_TIMESTAMP(6) WHERE task_id=?", expired.id());
        agentConfirm(expired).andExpect(status().isConflict());
        AgentFixture revoked = proposeTrip();
        mvc.perform(post(revoked.path() + "/cancel").header("Authorization", bearer(OWNER_ID, UserRole.USER))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":1}"))
                .andExpect(status().isOk());
        agentConfirm(revoked).andExpect(status().isConflict());
        assertSessionStock(firstSessionId, 2, 2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM appointment_order", Integer.class)).isZero();
    }

    @Test
    void agentRejectsTamperedPriceAndStockDriftAndExposesOnlyOwnedOrders() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 1);
        insertUser(OUTSIDER_ID);
        AgentFixture fixture = proposeTrip();
        mvc.perform(post(fixture.path() + "/confirm").header("Authorization", bearer(OWNER_ID, UserRole.USER))
                        .contentType(MediaType.APPLICATION_JSON).content(fixture.confirmation().replace("38.50", "1.00")))
                .andExpect(status().isConflict());
        long existing = booking.book(OWNER_ID, firstSessionId, OTHER_PET_ID).orderId();
        agentConfirm(fixture).andExpect(status().isConflict());
        assertSessionStock(firstSessionId, 0, 0);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM appointment_order", Integer.class)).isEqualTo(1);
        mvc.perform(get("/api/order/{id}", existing).header("Authorization", bearer(OWNER_ID, UserRole.USER)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(Long.toString(existing)));
        mvc.perform(get("/api/order/{id}", existing).header("Authorization", bearer(OUTSIDER_ID, UserRole.USER)))
                .andExpect(status().isNotFound());
    }

    @Test
    void agentPublishesPersistedSseStepsAndRecoversExpiredClaimsWithoutCreatingAnOrder() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        AgentFixture fixture = proposeTrip();
        String auth = bearer(OWNER_ID, UserRole.USER);
        MvcResult stream = mvc.perform(get(fixture.path() + "/events").header("Authorization", auth)
                        .accept(MediaType.TEXT_EVENT_STREAM)).andExpect(status().isOk()).andReturn();
        stream.getAsyncResult(7000);
        String frames = mvc.perform(asyncDispatch(stream)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString();
        assertThat(frames).contains("event:agent", "event:done", "searchAvailableRoutes", "FINISHED");
        long unusedOrderId = 820001;
        jdbc.update("""
                UPDATE ai_agent_proposal SET state='CLAIMED',confirm_key=?,order_id=?,confirm_until=UTC_TIMESTAMP(6)
                WHERE task_id=?
                """, UUID.randomUUID().toString(), unusedOrderId, fixture.id());
        jdbc.update("UPDATE ai_agent_task SET state='CONFIRMING' WHERE id=?", fixture.id());
        mvc.perform(get(fixture.path()).header("Authorization", auth)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.proposal.state").value("STALE"));
        agentConfirm(fixture).andExpect(status().isConflict());
        assertSessionStock(firstSessionId, 2, 2);
    }

    @Test
    void agentConfirmationAndCancellationHaveOneWinnerUnderRealLocks() throws Exception {
        addSession(firstSessionId, routeId, FIRST_START, FIRST_END, 2);
        AgentFixture fixture = proposeTrip();
        TransactionStatus locked = beginReadCommitted();
        var workers = Executors.newFixedThreadPool(2);
        try {
            lockSessionForTest(firstSessionId);
            Future<Integer> confirm = workers.submit(() -> agentConfirm(fixture).andReturn().getResponse().getStatus());
            awaitWaitingSessionLock();
            Future<Integer> cancel = workers.submit(() -> mvc.perform(post(fixture.path() + "/cancel")
                    .header("Authorization", bearer(OWNER_ID, UserRole.USER))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":1}"))
                    .andReturn().getResponse().getStatus());
            transactionManager.commit(locked);
            assertThat(confirm.get(15, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(cancel.get(15, TimeUnit.SECONDS)).isEqualTo(409);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM appointment_order", Integer.class)).isEqualTo(1);
            assertSessionStock(firstSessionId, 1, 1);
        } finally {
            endConcurrencyFixture(locked, workers);
        }
    }

    private AgentFixture proposeTrip() throws Exception {
        String auth = bearer(OWNER_ID, UserRole.USER);
        String base = "/api/ai/assistant/conversations";
        JsonNode conversation = responseData(mvc.perform(post(base).header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Agent fixture\"}"))
                .andExpect(status().isOk()).andReturn());
        base += "/" + conversation.path("id").asText() + "/agent/tasks";
        String goal = """
                {"requestId":"%s","goal":"宠物编号 %d，2035-03-03 09:00-12:00，预算 40 元，地区：Forest"}
                """.formatted(UUID.randomUUID(), PET_ID);
        JsonNode started = responseData(mvc.perform(post(base).header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON).content(goal))
                .andExpect(status().isOk()).andReturn());
        String id = started.path("task").path("id").asText();
        String path = base + "/" + id;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        JsonNode prepared;
        do {
            prepared = responseData(mvc.perform(get(path).header("Authorization", auth))
                    .andExpect(status().isOk()).andReturn());
            if (!prepared.path("task").path("state").asText().equals("PLANNING")) {
                break;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertThat(prepared.path("task").path("state").asText()).as(prepared.toString())
                .isEqualTo("AWAITING_CONFIRMATION");
        var offer = prepared.path("proposal");
        assertThat(offer.path("sessionId").asText()).isEqualTo(Long.toString(firstSessionId));
        String confirmation = """
                {"requestId":"%s","proposalId":"%s","revision":1,"petId":"%d","sessionId":"%d","amount":"38.50"}
                """.formatted(UUID.randomUUID(), offer.path("id").asText(), PET_ID, firstSessionId);
        return new AgentFixture(path, id, confirmation);
    }

    private ResultActions agentConfirm(AgentFixture fixture) throws Exception {
        return mvc.perform(post(fixture.path() + "/confirm").header("Authorization", bearer(OWNER_ID, UserRole.USER))
                .contentType(MediaType.APPLICATION_JSON).content(fixture.confirmation()));
    }

    private record AgentFixture(String path, String id, String confirmation) { }

    private ResultActions requestBooking(String token, long sessionId, String body) throws Exception {
        return mvc.perform(post(BOOK_SESSION, sessionId).header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String petBody(long petId) {
        return """
                {"petId":"%d"}
                """.formatted(petId);
    }

    private JsonNode responseData(MvcResult result) throws Exception {
        JsonNode body = json.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("code").asInt(-1)).isZero();
        return body.path("data");
    }

    private JsonNode orderRow(JsonNode orderPage, String id) {
        for (JsonNode order : orderPage.path("orders")) {
            if (id.equals(order.path("id").asText())) {
                return order;
            }
        }
        throw new AssertionError("Expected owned order missing: " + id);
    }

    private TransactionStatus beginReadCommitted() {
        DefaultTransactionDefinition definition = new DefaultTransactionDefinition();
        definition.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transactionManager.getTransaction(definition);
    }

    private void lockSessionForTest(long sessionId) {
        assertThat(jdbc.queryForObject("SELECT id FROM route_session WHERE id = ? FOR UPDATE",
                Long.class, sessionId)).isEqualTo(sessionId);
    }

    private void awaitWaitingSessionLock() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            boolean queryWaiting = jdbc.queryForList("SHOW FULL PROCESSLIST").stream()
                    .map(row -> row.get("Info"))
                    .filter(String.class::isInstance)
                    .map(query -> query.toString().toLowerCase(Locale.ROOT))
                    .anyMatch(query -> query.contains("route_session") && query.contains("for update"));
            if (queryWaiting) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Expected a real MySQL session row-lock wait");
    }

    private void endConcurrencyFixture(TransactionStatus transaction, ExecutorService requester) throws Exception {
        try {
            if (!transaction.isCompleted()) {
                transactionManager.rollback(transaction);
            }
        } finally {
            requester.shutdownNow();
            assertThat(requester.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    private String bearer(long id, UserRole tokenRole) {
        return "Bearer " + jwt.generateToken(id, "session-user-" + id, tokenRole);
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
