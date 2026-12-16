package com.nfu.pettravel.ai.knowledge.managed;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 只存向量和回查标识。问答原文、版本状态以及可见范围保留在 MySQL。 */
final class QdrantKnowledgeStore {
    private static final String COLLECTIONS = "/collections/";
    private final RestClient client;

    QdrantKnowledgeStore(URI origin, String key) {
        if (!List.of("http", "https").contains(origin.getScheme()) || origin.getHost() == null
                || origin.getUserInfo() != null || origin.getQuery() != null || origin.getFragment() != null
                || !(origin.getPath().isEmpty() || origin.getPath().equals("/"))) {
            throw new IllegalArgumentException("Invalid Qdrant origin");
        }
        var http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(2)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(3));
        var builder = RestClient.builder().baseUrl(origin.toString()).requestFactory(factory);
        if (!key.isBlank()) builder.defaultHeader("api-key", key);
        this.client = builder.build();
    }

    boolean healthy() {
        try {
            return client.get().uri("/readyz").retrieve().toBodilessEntity().getStatusCode().value() == 200;
        } catch (RestClientException unavailable) {
            return false;
        }
    }

    void upsert(VectorProfile profile, List<Point> points) {
        if (points.isEmpty() || points.size() > 32) throw new IllegalArgumentException("Invalid vector batch");
        List<Map<String, Object>> payload = points.stream().map(point -> {
            validate(profile, point.vector());
            // 同代任务重复 upsert 使用同一个 point ID。不同任务代使用独立向量，避免迟到写覆盖。
            UUID physical = UUID.nameUUIDFromBytes((point.generation() + ":" + point.chunk())
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return Map.<String, Object>of("id", physical, "vector", point.vector(), "payload", Map.of(
                    "chunk", point.chunk(), "book", point.book(), "document", point.document(),
                    "version", point.version(), "generation", point.generation()));
        }).toList();
        ensure(profile);
        var result = client.put().uri(path(profile) + "/points?wait=true").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("points", payload)).retrieve().body(JsonNode.class);
        confirmWrite(result);
    }

    List<Hit> search(VectorProfile profile, float[] vector, List<UUID> generations, int limit, double threshold) {
        validate(profile, vector);
        if (generations.isEmpty()) return List.of();
        if (limit < 1 || limit > 100 || !Double.isFinite(threshold)) {
            throw new IllegalArgumentException("Invalid search options");
        }
        var filter = Map.of("must", List.of(Map.of("key", "generation", "match", Map.of("any", generations))));
        var response = post(profile, "/points/query", Map.of("query", vector, "filter", filter,
                "limit", limit, "score_threshold", threshold, "with_payload", List.of("chunk", "generation")));
        if (response == null || !response.path("result").path("points").isArray()) {
            throw new IllegalStateException("Invalid Qdrant response");
        }
        List<Hit> result = new ArrayList<>();
        for (var point : response.path("result").path("points")) {
            var payload = point.path("payload");
            result.add(new Hit(UUID.fromString(payload.path("chunk").asText()),
                    UUID.fromString(payload.path("generation").asText()), point.path("score").asDouble()));
        }
        return List.copyOf(result);
    }

    void deleteVersion(VectorProfile profile, UUID document, UUID version, UUID generation) {
        try {
            confirmWrite(post(profile, "/points/delete?wait=true", Map.of("filter", Map.of("must",
                    List.of(match("document", document), match("version", version), match("generation", generation))))));
        } catch (RestClientResponseException unavailable) {
            if (unavailable.getStatusCode().value() != 404) throw unavailable;
        }
    }

    long count(VectorProfile profile, UUID generation) {
        try {
            return post(profile, "/points/count", Map.of("exact", true,
                    "filter", Map.of("must", List.of(match("generation", generation)))))
                    .path("result").path("count").asLong();
        } catch (RestClientResponseException unavailable) {
            if (unavailable.getStatusCode().value() == 404) return 0;
            throw unavailable;
        }
    }

    List<UUID> indexedChunks(VectorProfile profile, UUID generation) {
        try {
            var response = post(profile, "/points/scroll", Map.of("limit", 256, "with_vector", false,
                    "with_payload", List.of("chunk"),
                    "filter", Map.of("must", List.of(match("generation", generation)))));
            if (response == null || !response.path("result").path("points").isArray()) {
                throw new IllegalStateException("Invalid Qdrant reconciliation response");
            }
            List<UUID> chunks = new ArrayList<>();
            for (var point : response.path("result").path("points")) {
                chunks.add(UUID.fromString(point.path("payload").path("chunk").asText()));
            }
            return List.copyOf(chunks);
        } catch (RestClientResponseException unavailable) {
            if (unavailable.getStatusCode().value() == 404) return List.of();
            throw unavailable;
        }
    }

    private void ensure(VectorProfile profile) {
        JsonNode collection;
        try {
            collection = info(profile);
        } catch (RestClientResponseException absent) {
            if (absent.getStatusCode().value() != 404) throw absent;
            try {
                client.put().uri(path(profile)).contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("vectors", Map.of("size", profile.dimensions(), "distance", "Cosine")))
                        .retrieve().toBodilessEntity();
            } catch (RestClientResponseException createdByPeer) {
                if (!List.of(400, 409).contains(createdByPeer.getStatusCode().value())) throw createdByPeer;
            }
            // 并发创建只以再次读取到的 Collection 结构为准。
            collection = info(profile);
        }
        var vectors = collection.path("result").path("config").path("params").path("vectors");
        if (vectors.path("size").asInt() != profile.dimensions()
                || !"Cosine".equalsIgnoreCase(vectors.path("distance").asText())) {
            throw new IllegalStateException("Qdrant collection schema mismatch");
        }
    }

    private JsonNode info(VectorProfile profile) {
        return client.get().uri(path(profile)).retrieve().body(JsonNode.class);
    }

    private JsonNode post(VectorProfile profile, String suffix, Map<String, ?> body) {
        return client.post().uri(path(profile) + suffix).contentType(MediaType.APPLICATION_JSON)
                .body(body).retrieve().body(JsonNode.class);
    }

    private static String path(VectorProfile profile) {
        return COLLECTIONS + profile.collection();
    }

    private static Map<String, Object> match(String key, UUID value) {
        return Map.of("key", key, "match", Map.of("value", value));
    }

    private static void confirmWrite(JsonNode response) {
        if (response == null || !"completed".equals(response.path("result").path("status").asText())) {
            throw new IllegalStateException("Qdrant write unconfirmed");
        }
    }

    static void validate(VectorProfile profile, float[] vector) {
        if (vector == null || vector.length != profile.dimensions()) {
            throw new IllegalArgumentException("Embedding dimension mismatch");
        }
        boolean nonzero = false;
        for (float component : vector) {
            if (!Float.isFinite(component)) throw new IllegalArgumentException("Invalid embedding");
            nonzero |= component != 0;
        }
        if (!nonzero) throw new IllegalArgumentException("Zero embedding");
    }

    record Point(UUID chunk, UUID book, UUID document, UUID version, UUID generation, float[] vector) { }
    record Hit(UUID chunk, UUID generation, double score) { }
}
