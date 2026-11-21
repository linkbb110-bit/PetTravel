package com.nfu.pettravel.ai;

import com.fasterxml.jackson.databind.*;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.utils.JwtUtils;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.*;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"pettravel.ai.enabled=true", "pettravel.ai.model=local-tool-model", "pettravel.ai.request-timeout=5s", "pettravel.ai.read-timeout=700ms"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AiToolProtocolTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<JsonNode> REQUESTS = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final AtomicReference<Throwable> FAILURE = new AtomicReference<>();
    private static final AtomicBoolean SLOW_BODY = new AtomicBoolean();
    private static final HttpServer SERVER = start();
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtUtils jwt;

    @TestConfiguration(proxyBeanMethods = false)
    static class Provider {
        @Bean ChatModel localModel(AiModelProperties properties) { return AiModelConfiguration.createModel(properties, "local-tool-only-key"); }
    }
    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("pettravel.ai.base-url", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort());
    }
    @AfterAll static void cleanup() { SERVER.stop(0); }

    @BeforeEach
    void data() {
        REQUESTS.clear(); FAILURE.set(null); SLOW_BODY.set(false);
        jdbc.update("DELETE FROM sys_user"); jdbc.update("DELETE FROM pet_info"); jdbc.update("DELETE FROM camp_route");
        jdbc.update("INSERT INTO sys_user(id,username,password,role_type,status,auth_version,create_time,update_time,is_deleted) VALUES(71,'wire-owner','private-password',0,1,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)");
        jdbc.update("INSERT INTO pet_info(id,user_id,name,breed,age,vaccine_status,create_time,update_time,is_deleted) VALUES(72,71,'private-pet-name','corgi',24,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)");
        jdbc.update("INSERT INTO camp_route(id,title,price,total_stock,available_stock,version,status,create_time,update_time,is_deleted) VALUES(74,'真实路线',50,5,3,0,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)");
    }

    @Test
    void openAiWireProtocolAdvertisesToolsAndReturnsFrameworkToolMessages() throws Exception {
        String token = jwt.generateToken(71L, "wire-owner", UserRole.USER, 0);
        mvc.perform(post("/api/ai/routes/recommend/tools").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"budget\":100,\"petId\":72,\"requirements\":\"轻松散步\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.mode").value("MODEL"))
                .andExpect(jsonPath("$.data.routes[0].routeId").value("74"))
                .andExpect(jsonPath("$.data.routes[0].title").value("真实路线"));
        assertThat(FAILURE.get()).isNull(); assertThat(REQUESTS).hasSize(2);
        assertThat(REQUESTS.get(0).get("tools").size()).isEqualTo(2);
        assertThat(REQUESTS.toString()).doesNotContain("pettravelSession", "private-password", "private-pet-name", token, "local-tool-only-key");
        var messages = REQUESTS.get(1).get("messages");
        List<String> ids = new ArrayList<>();
        for (JsonNode message : messages) {
            if (message.path("role").asText().equals("tool")) {
                ids.add(message.path("tool_call_id").asText());
                String content = message.path("content").asText();
                assertThat(content).doesNotContain("userId", "name", "password");
            }
        }
        assertThat(ids).containsExactly("pet-1", "routes-1");
        assertThat(messages.toString()).contains("corgi", "真实路线");
        assertThat(jdbc.queryForObject("SELECT available_stock FROM camp_route WHERE id=74", Integer.class)).isEqualTo(3);
    }

    @Test
    void slowBodyDeadlineRetainsTimeoutClassificationBeforeTheOverallDeadline() throws Exception {
        SLOW_BODY.set(true);
        mvc.perform(post("/api/ai/routes/recommend/tools")
                        .header("Authorization", "Bearer " + jwt.generateToken(71L, "wire-owner", UserRole.USER, 0))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"budget\":100,\"petId\":72,\"requirements\":\"散步\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.fallbackReason").value("MODEL_TIMEOUT"));
        assertThat(REQUESTS).hasSize(1);
    }

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/chat/completions", exchange -> {
                boolean slow = SLOW_BODY.get();
                try {
                    REQUESTS.add(JSON.readTree(exchange.getRequestBody()));
                    boolean first = REQUESTS.size() == 1;
                    Map<String, Object> message = new LinkedHashMap<>();
                    message.put("role", "assistant");
                    message.put("content", first ? "" : "{\"routeIds\":[\"74\"]}");
                    if (first) message.put("tool_calls", List.of(
                            Map.of("id", "pet-1", "type", "function", "function", Map.of("name", "getMyPetInfo", "arguments", "{\"petId\":\"72\"}")),
                            Map.of("id", "routes-1", "type", "function", "function", Map.of("name", "searchAvailableRoutes", "arguments", "{\"budget\":\"100\"}"))));
                    byte[] body = JSON.writeValueAsBytes(Map.of("id", "local-wire", "object", "chat.completion", "created", 1,
                            "model", "local-tool-model", "choices", List.of(Map.of("index", 0, "message", message, "finish_reason", first ? "tool_calls" : "stop"))));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    if (slow) {
                        for (int offset = 0; offset < body.length; offset += 5) {
                            exchange.getResponseBody().write(body, offset, Math.min(5, body.length - offset));
                            exchange.getResponseBody().flush(); Thread.sleep(20);
                        }
                    } else exchange.getResponseBody().write(body);
                } catch (IOException disconnected) { if (!slow) FAILURE.set(disconnected);
                } catch (Throwable failure) { FAILURE.set(failure); }
                finally { exchange.close(); }
            });
            server.start(); return server;
        } catch (IOException failure) { throw new ExceptionInInitializerError(failure); }
    }
}
