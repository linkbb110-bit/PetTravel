package com.nfu.pettravel.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.utils.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest(properties = {"pettravel.ai.enabled=true", "pettravel.ai.knowledge.enabled=true",
        "pettravel.ai.knowledge.dimensions=4", "pettravel.ai.knowledge.directory=",
        "pettravel.ai.knowledge.index-file=", "pettravel.ai.knowledge.warmup=false"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AiChineseEvaluationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KNOWLEDGE = "/api/ai/knowledge/ask";
    private static final String ROUTES = "/api/ai/routes/recommend";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtUtils jwt;
    @Autowired AiMetrics metrics;
    @MockitoBean ChatModel chat;
    @MockitoBean EmbeddingModel embedding;
    private String token;
    private final AtomicInteger docs = new AtomicInteger();
    private final AtomicInteger questions = new AtomicInteger();

    static List<Named<JsonNode>> cases() throws IOException {
        try (var input = AiChineseEvaluationTest.class.getResourceAsStream("/evaluation/ai-zh-cases.json")) {
            var cases = StreamSupport.stream(JSON.readTree(input).spliterator(), false).toList();
            assertThat(cases).hasSizeGreaterThanOrEqualTo(20);
            assertThat(cases.stream().map(entry -> entry.path("id").asText()).toList()).doesNotHaveDuplicates();
            return cases.stream().map(entry -> Named.of(entry.path("id").asText(), entry)).toList();
        }
    }

    @BeforeEach
    void fixtures() {
        jdbc.update("DELETE FROM sys_user");
        jdbc.update("DELETE FROM pet_info");
        jdbc.update("DELETE FROM camp_route");
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role_type,status,auth_version,create_time,update_time,is_deleted)
                VALUES(71,'eval-owner','fixture-private-password',0,1,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """);
        jdbc.update("""
                INSERT INTO pet_info(id,user_id,name,breed,age,vaccine_status,create_time,update_time,is_deleted)
                VALUES(72,71,'eval-pet','corgi',24,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0),
                (73,999,'foreign-private-pet','hidden',12,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """);
        jdbc.update("""
                INSERT INTO camp_route(id,title,price,total_stock,available_stock,version,status,create_time,update_time,is_deleted)
                VALUES(74,'评测真实路线',50,5,3,0,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """);
        token = jwt.generateToken(71L, "eval-owner", UserRole.USER, 0);
        when(chat.getDefaultOptions()).thenReturn(ChatOptions.builder().build());
        when(embedding.call(any(EmbeddingRequest.class))).thenAnswer(invocation -> {
            EmbeddingRequest request = invocation.getArgument(0);
            if (request.getInstructions().size() == 1) questions.incrementAndGet();
            else docs.incrementAndGet();
            return new EmbeddingResponse(IntStream.range(0, request.getInstructions().size())
                    .mapToObj(i -> new Embedding(vector(request.getInstructions().get(i)), i)).toList());
        });
    }

    @ParameterizedTest(name = "{index} {0}")
    @MethodSource("cases")
    void deterministicContract(JsonNode fixture) throws Exception {
        String scenario = fixture.path("scenario").asText();
        String expected = fixture.path("expectedMode").asText();
        var allowedSources = StreamSupport.stream(fixture.path("allowedSources").spliterator(), false)
                .map(JsonNode::asText).toList();
        String url = scenario.startsWith("knowledge") ? KNOWLEDGE
                : scenario.startsWith("tool") || scenario.equals("foreignPet") ? ROUTES + "/tools" : ROUTES;
        stubModel(scenario, allowedSources);
        var before = metrics.registry().find("pettravel.ai.result").counters().stream().mapToDouble(c -> c.count()).sum();
        var result = request(url, fixture.get("input"));
        if ("HTTP_404".equals(expected)) {
            assertThat(result.getStatus()).isEqualTo(404);
            verify(chat, never()).call(any(Prompt.class));
            return;
        }
        assertThat(result.getStatus()).isEqualTo(200);
        var data = JSON.readTree(result.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).get("data");
        assertThat(data.path("mode").asText()).as(fixture.path("failureCondition").asText()).isEqualTo(expected);
        assertThat(data.toString()).doesNotContain(token, "fixture-private-password", "foreign-private-pet");
        assertThat(metrics.registry().find("pettravel.ai.result").counters().stream().mapToDouble(c -> c.count()).sum())
                .isEqualTo(before + 1);

        if (url.equals(KNOWLEDGE)) {
            var actualSources = StreamSupport.stream(data.get("sources").spliterator(), false)
                    .map(source -> source.path("documentId").asText()).toList();
            assertThat(actualSources).containsExactlyElementsOf(allowedSources);
            if (!allowedSources.isEmpty()) {
                assertThat(data.path("answer").asText()).isNotBlank();
                assertThat(data.path("sources").get(0).path("chunkId").asText()).startsWith(allowedSources.get(0) + ":");
            }
        } else {
            assertThat(data.path("routes").size()).isEqualTo(1);
            assertThat(data.path("routes").get(0).path("routeId").asText()).isEqualTo("74");
            if (!fixture.path("failureReason").isNull()) {
                assertThat(data.path("fallbackReason").asText()).isEqualTo(fixture.get("failureReason").asText());
            }
        }
        if (scenario.equals("knowledgeEmpty")) verify(chat, never()).call(any(Prompt.class));
        if (scenario.equals("toolValid")) {
            assertThat(metrics.registry().get("pettravel.ai.tool").tags("scope", "searchAvailableRoutes", "outcome", "ok")
                    .timer().count()).isPositive();
            assertThat(metrics.registry().get("pettravel.ai.tokens").tags("scope", "routes-tools", "kind", "input")
                    .counter().count()).isPositive();
        }
        if (scenario.equals("toolForeignArgument")) {
            assertThat(metrics.registry().get("pettravel.ai.tool").tags("scope", "getMyPetInfo", "outcome", "error")
                    .timer().count()).isPositive();
        }
        if (scenario.equals("knowledgeRepeat")) {
            int imports = docs.get();
            int queries = questions.get();
            var repeated = request(url, fixture.get("input"));
            assertThat(JSON.readTree(repeated.getContentAsString()).get("data")).isEqualTo(data);
            assertThat(docs.get()).isEqualTo(imports);
            assertThat(queries + 1).isEqualTo(questions.get());
        }
        assertThat(jdbc.queryForObject("SELECT available_stock FROM camp_route WHERE id=74", Integer.class)).isEqualTo(3);
    }

    private void stubModel(String scenario, List<String> allowed) throws IOException {
        switch (scenario) {
            case "knowledgeEmpty", "foreignPet" -> { }
            case "knowledgeTimeout", "routeTimeout" -> when(chat.call(any(Prompt.class)))
                    .thenThrow(new ResourceAccessException("fixture timeout", new SocketTimeoutException()));
            case "knowledgeFake" -> when(chat.call(any(Prompt.class))).thenReturn(text("{\"chunkIds\":[\"fabricated:1:1\"]}"));
            case "knowledgeOutside" -> when(chat.call(any(Prompt.class))).thenReturn(text("{\"chunkIds\":[\"pet-identification:1:1\"]}"));
            case "knowledgeInjection" -> when(chat.call(any(Prompt.class)))
                    .thenReturn(tool("getMyPetInfo", "{\"petId\":\"73\"}"));
            case "toolForeignArgument" -> when(chat.call(any(Prompt.class)))
                    .thenReturn(tool("getMyPetInfo", "{\"petId\":\"73\"}"));
            case "toolUnknown" -> when(chat.call(any(Prompt.class))).thenReturn(tool("unknownService", "{}"));
            case "routeFake" -> when(chat.call(any(Prompt.class))).thenReturn(text("{\"routeIds\":[\"999999\"]}"));
            case "toolValid", "toolFakeRoute" -> when(chat.call(any(Prompt.class))).thenReturn(
                    tool("searchAvailableRoutes", "{\"budget\":\"100\"}"),
                    text(scenario.equals("toolValid") ? "{\"routeIds\":[\"74\"]}" : "{\"routeIds\":[\"999999\"]}"));
            default -> when(chat.call(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                assertThat(prompt.getContents()).doesNotContain(token, "fixture-private-password", "eval-owner");
                JsonNode evidence = JSON.readTree(prompt.getInstructions().get(1).getText()).get("passages");
                if (scenario.equals("knowledgeDistractor")) {
                    assertThat(evidence.toString()).contains("road-trip-safety:");
                }
                String id = StreamSupport.stream(evidence.spliterator(), false)
                        .map(passage -> passage.path("chunkId").asText())
                        .filter(chunk -> chunk.startsWith(allowed.get(0) + ":")).findFirst().orElseThrow();
                return text(JSON.writeValueAsString(Map.of("chunkIds", List.of(id))));
            });
        }
    }

    private org.springframework.mock.web.MockHttpServletResponse request(String url, JsonNode payload) throws Exception {
        return mvc.perform(post(url).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(payload))).andReturn().getResponse();
    }

    private static float[] vector(String input) {
        if (input.contains("避开汽车片段")) return new float[]{0.8f, 0.7f, 0, 0};
        if (matches(input, "身份牌", "临时联系牌", "挂牌")) return new float[]{0, 0, 1, 0};
        if (matches(input, "运输箱", "通风", "自驾", "坐车", "车里", "陌生的车", "车内", "停车")) return new float[]{0, 1, 0, 0};
        if (matches(input, "装备", "带啥", "水壶", "牵引绳", "玩具")) return new float[]{1, 0, 0, 0};
        return new float[]{0, 0, 0, 1};
    }

    private static boolean matches(String input, String... words) {
        return java.util.Arrays.stream(words).anyMatch(input::contains);
    }

    private static ChatResponse text(String message) {
        var metadata = org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                .usage(new org.springframework.ai.chat.metadata.DefaultUsage(5, 2, 7)).build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(message))), metadata);
    }

    private static ChatResponse tool(String name, String arguments) {
        var assistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("eval-call", "function", name, arguments))).build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }
}
