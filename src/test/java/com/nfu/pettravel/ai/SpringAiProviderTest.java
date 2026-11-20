package com.nfu.pettravel.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClientException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class SpringAiProviderTest {
    private HttpServer server;
    private ExecutorService workers;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> path = new AtomicReference<>();

    @AfterEach
    void stopLocalServer() {
        if (server != null) server.stop(0);
        if (workers != null) workers.shutdownNow();
    }

    @Test
    void realSpringAiClientSendsChatCompletionAndDecodesStructuredContent() throws Exception {
        start(200, 0);
        String result = ranking(Duration.ofSeconds(2)).rank("{\"candidates\":[{\"routeId\":\"74\"}]}");
        assertThat(result).isEqualTo("{\"routeIds\":[\"74\"]}");
        assertThat(calls).hasValue(1);
        assertThat(path.get()).isEqualTo("/v1/chat/completions");
        assertThat(authorization.get()).isEqualTo("Bearer local-test-key");
        var request = new ObjectMapper().readTree(body.get());
        assertThat(request.get("model").asText()).isEqualTo("local-test-model");
        assertThat(request.get("max_tokens").asInt()).isEqualTo(256);
        assertThat(request.get("messages").get(0).get("role").asText()).isEqualTo("system");
        assertThat(request.get("messages").get(1).get("role").asText()).isEqualTo("user");
        assertThat(request.has("tools")).isFalse();
    }

    @Test
    void slowLocalProviderHitsReadTimeoutWithoutRetries() throws Exception {
        start(200, 500);
        long before = System.nanoTime();
        assertThatThrownBy(() -> ranking(Duration.ofMillis(100)).rank("{}"))
                .isInstanceOf(RestClientException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - before)).isLessThan(Duration.ofSeconds(5));
        assertThat(calls).hasValue(1);
    }

    @Test
    void unavailableLocalProviderIsAttemptedOnlyOnce() throws Exception {
        start(503, 0);
        assertThatThrownBy(() -> ranking(Duration.ofSeconds(2)).rank("{}")).isInstanceOf(RuntimeException.class);
        assertThat(calls).hasValue(1);
    }

    private SpringAiRouteRankingModel ranking(Duration readTimeout) {
        AiModelProperties properties = new AiModelProperties(true, "openai-compatible",
                "http://127.0.0.1:" + server.getAddress().getPort(), "local-test-model",
                "/v1/chat/completions", Duration.ofSeconds(2), readTimeout);
        return new SpringAiRouteRankingModel(AiModelConfiguration.createModel(properties, "local-test-key"));
    }

    private void start(int status, long delayMillis) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        workers = Executors.newCachedThreadPool();
        server.setExecutor(workers);
        server.createContext("/v1/chat/completions", exchange -> {
            calls.incrementAndGet();
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            path.set(exchange.getRequestURI().getPath());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                if (delayMillis > 0) Thread.sleep(delayMillis);
                String reply = status == 200 ? """
                        {"id":"local-test","object":"chat.completion","created":1,"model":"local-test-model",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"{\\"routeIds\\":[\\"74\\"]}"},
                         "finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                        """ : "{\"error\":{\"message\":\"local unavailable\",\"type\":\"server_error\"}}";
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
    }
}
