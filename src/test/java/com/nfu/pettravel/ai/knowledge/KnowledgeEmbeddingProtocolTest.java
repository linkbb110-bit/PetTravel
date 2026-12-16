package com.nfu.pettravel.ai.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.ai.AiModelProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeEmbeddingProtocolTest {
    @Test
    void testJvmExcludesRealProviderCredentialsAndDisablesAutomaticWarmup() {
        assertThat(System.getenv().containsKey("PETTRAVEL_AI_API_KEY")).isFalse();
        assertThat(System.getenv().containsKey("PETTRAVEL_AI_EMBEDDING_API_KEY")).isFalse();
        assertThat(System.getProperty("pettravel.ai.knowledge.warmup")).isEqualTo("false");
    }

    @Test
    void differentEmbeddingEndpointRequiresItsOwnCredential() {
        String chatOrigin = "https://chat.example.test";
        String embedOrigin = "https://embed.example.test";
        assertThat(KnowledgeConfiguration.embeddingKey(embedOrigin, chatOrigin, "", "chat-fixture")).isNull();
        assertThat(KnowledgeConfiguration.embeddingKey(embedOrigin, chatOrigin, "embed-fixture", "chat-fixture"))
                .isEqualTo("embed-fixture");
        assertThat(KnowledgeConfiguration.embeddingKey(chatOrigin, chatOrigin, "", "chat-fixture"))
                .isEqualTo("chat-fixture");
    }
    @Test
    void openAiAdapterSendsABatchAndCheckedModelMatchesResponseIndexes() throws Exception {
        assertEmbeddingProtocol(false);
    }

    @Test
    void embeddingEndpointCanDifferFromTheChatEndpoint() throws Exception {
        assertEmbeddingProtocol(true);
    }

    private void assertEmbeddingProtocol(boolean separate) throws Exception {
        var request = new AtomicReference<JsonNode>();
        var auth = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/embeddings", exchange -> {
            try (exchange) {
                request.set(new ObjectMapper().readTree(exchange.getRequestBody()));
                auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] body = """
                        {"model":"fixture-embedding","object":"list","data":[
                          {"object":"embedding","index":1,"embedding":[0,3,0]},
                          {"object":"embedding","index":0,"embedding":[2,0,0]}],
                          "usage":{"prompt_tokens":4,"total_tokens":4}}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String loopback = "http://127.0.0.1:" + server.getAddress().getPort();
            var properties = new AiModelProperties(true, "openai-compatible",
                    separate ? "http://127.0.0.1:1" : loopback, "unused-chat",
                    "/v1/chat/completions", Duration.ofSeconds(1), Duration.ofSeconds(3));
            var knowledge = new KnowledgeProperties(true, "", "fixture-embedding", 3, 0.65, "/embeddings",
                    separate ? loopback : "", "", false);
            var model = new CheckedEmbeddingModel(KnowledgeConfiguration.createEmbedding(properties, knowledge, "local-fixture-key"), 3);
            var vectors = model.embed(List.of("test carrier", "test kit"));
            assertThat(vectors.get(0)).containsExactly(1f, 0f, 0f);
            assertThat(vectors.get(1)).containsExactly(0f, 1f, 0f);
            assertThat(request.get().get("model").asText()).isEqualTo("fixture-embedding");
            assertThat(request.get().get("input").get(0).asText()).isEqualTo("test carrier");
            assertThat(request.get().get("input").get(1).asText()).isEqualTo("test kit");
            assertThat(auth.get()).isEqualTo("Bearer local-fixture-key");
        } finally {
            server.stop(0);
        }
    }
}
