package com.nfu.pettravel.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.utils.JwtUtils;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.*;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.system.*;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"pettravel.ai.enabled=true", "pettravel.ai.model=local-test-model",
        "pettravel.ai.request-timeout=800ms", "pettravel.ai.read-timeout=2s"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class AiProviderEndpointTest {
    private static final ExecutorService WORKERS = Executors.newCachedThreadPool();
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final AtomicReference<Reply> REPLY = new AtomicReference<>();
    private static final HttpServer SERVER = start();
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtUtils jwt;
    private String bearer;
    private int orderCount;

    @TestConfiguration(proxyBeanMethods = false)
    static class LocalProvider {
        @Bean ChatModel localModel(AiModelProperties properties) {
            return AiModelConfiguration.createModel(properties, "local-test-key");
        }
    }

    @DynamicPropertySource
    static void provider(DynamicPropertyRegistry properties) {
        properties.add("pettravel.ai.base-url", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort());
    }

    @AfterAll
    static void cleanup() { SERVER.stop(0); WORKERS.shutdownNow(); }

    @BeforeEach
    void data() {
        CALLS.set(0);
        REPLY.set(new Reply(200, "{\"routeIds\":[\"74\"]}", false, false));
        jdbc.update("DELETE FROM sys_user");
        jdbc.update("DELETE FROM pet_info");
        jdbc.update("DELETE FROM camp_route");
        jdbc.update("INSERT INTO sys_user(id,username,password,role_type,status,auth_version,is_deleted,create_time,update_time) VALUES(71,'owner','unused',0,1,0,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO pet_info(id,user_id,name,breed,age,vaccine_status,is_deleted,create_time,update_time) VALUES(72,71,'private-pet','corgi',24,1,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO camp_route(id,title,price,total_stock,available_stock,version,status,is_deleted,create_time,update_time) VALUES(74,'真实路线',50,5,3,0,1,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        orderCount = jdbc.queryForObject("SELECT COUNT(*) FROM appointment_order", Integer.class);
        bearer = "Bearer " + jwt.generateToken(71L, "owner", UserRole.USER, 0);
    }

    @Test
    void realHttpAdapterReturnsCanonicalRouteAndSafeUsageTelemetry(CapturedOutput output) throws Exception {
        perform().andExpect(status().isOk()).andExpect(jsonPath("$.data.mode").value("MODEL"))
                .andExpect(jsonPath("$.data.routes[0].routeId").value("74"))
                .andExpect(jsonPath("$.data.routes[0].title").value("真实路线"))
                .andExpect(jsonPath("$.data.routes[0].price").value(50));
        assertThat(output).contains("AI model call", "model=local-test-model", "promptTokens=7", "completionTokens=3", "totalTokens=10")
                .doesNotContain("local-test-key", bearer, "private-pet", "private-travel-request");
        unchanged();
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 429, 500, 503})
    void providerErrorsAreControlledAndNeverRetried(int status, CapturedOutput output) throws Exception {
        REPLY.set(new Reply(status, "sensitive-provider-diagnostic", false, false));
        var result = fallback("MODEL_UNAVAILABLE").andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("sensitive-provider-diagnostic", "local-test-key");
        assertThat(output).doesNotContain("sensitive-provider-diagnostic", "local-test-key", bearer,
                "private-pet", "private-travel-request");
        unchanged();
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-json", "{\"routeIds\":[\"999999\"]}"})
    void invalidContentAndUnknownIdSafelyFallBack(String content) throws Exception {
        REPLY.set(new Reply(200, content, false, false));
        fallback("INVALID_RESPONSE");
        unchanged();
    }

    @Test
    void delayedHeadersRespectTheWholeRequestBudget() throws Exception {
        REPLY.set(new Reply(200, "{\"routeIds\":[\"74\"]}", true, false));
        long start = System.nanoTime();
        fallback("MODEL_TIMEOUT");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1500));
        unchanged();
    }

    @Test
    void tricklingBodyCannotKeepTheRequestAliveIndefinitely() throws Exception {
        REPLY.set(new Reply(200, "{\"routeIds\":[\"74\"]}", false, true));
        long start = System.nanoTime();
        fallback("MODEL_TIMEOUT");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1500));
        unchanged();
    }

    @Test
    void redirectsCannotForwardAuthorizationOrTriggerASecondCall() throws Exception {
        REPLY.set(new Reply(302, "", false, false));
        fallback("MODEL_UNAVAILABLE");
        unchanged();
    }

    private ResultActions perform() throws Exception {
        return mvc.perform(post("/api/ai/routes/recommend").header("Authorization", bearer)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"budget\":100,\"petId\":72,\"requirements\":\"private-travel-request\"}"));
    }

    private ResultActions fallback(String reason) throws Exception {
        return perform().andExpect(status().isOk()).andExpect(jsonPath("$.data.mode").value("RULE_FALLBACK"))
                .andExpect(jsonPath("$.data.fallbackReason").value(reason))
                .andExpect(jsonPath("$.data.routes[0].routeId").value("74"));
    }

    private void unchanged() {
        assertThat(CALLS).hasValue(1);
        assertThat(jdbc.queryForObject("SELECT available_stock FROM camp_route WHERE id=74", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM appointment_order", Integer.class)).isEqualTo(orderCount);
    }

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(WORKERS);
            server.createContext("/", exchange -> {
                CALLS.incrementAndGet();
                Reply reply = REPLY.get();
                exchange.getRequestBody().readAllBytes();
                try {
                    if (reply.delayHeaders()) Thread.sleep(1700);
                    byte[] bytes = (reply.status() == 200 ? new ObjectMapper().writeValueAsString(Map.of(
                            "id", "local-test", "model", "local-test-model", "choices", new Object[]{Map.of("index", 0,
                                    "message", Map.of("role", "assistant", "content", reply.content()), "finish_reason", "stop")},
                            "usage", Map.of("prompt_tokens", 7, "completion_tokens", 3, "total_tokens", 10)))
                            : "{\"error\":{\"message\":\"sensitive-provider-diagnostic\"}}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    if (reply.status() == 429) exchange.getResponseHeaders().set("Retry-After", "60");
                    if (reply.status() == 302) exchange.getResponseHeaders().set("Location", "/redirect-trap");
                    exchange.sendResponseHeaders(reply.status(), bytes.length);
                    if (reply.trickle()) {
                        for (int offset = 0; offset < bytes.length; offset += 5) {
                            exchange.getResponseBody().write(bytes, offset, Math.min(5, bytes.length - offset));
                            exchange.getResponseBody().flush();
                            Thread.sleep(40);
                        }
                    } else exchange.getResponseBody().write(bytes);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (IOException disconnected) {
                    // Expected when the client cancels a timed-out response.
                } finally { exchange.close(); }
            });
            server.start();
            return server;
        } catch (IOException failure) { throw new ExceptionInInitializerError(failure); }
    }

    private record Reply(int status, String content, boolean delayHeaders, boolean trickle) { }
}
