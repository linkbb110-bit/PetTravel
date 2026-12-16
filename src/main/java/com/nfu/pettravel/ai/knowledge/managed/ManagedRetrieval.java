package com.nfu.pettravel.ai.knowledge.managed;

import com.nfu.pettravel.ai.knowledge.KnowledgeRetriever;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Qdrant 候选 ID 始终经 MySQL 当前发布版本、代号和可见范围二次确认。 */
public final class ManagedRetrieval implements KnowledgeRetriever {
    private static final int CANDIDATES = 40;
    private static final int MAX_GENERATIONS = 1000;
    private static final int RRF_CONSTANT = 60;
    private static final String JOINS = """
            FROM kb_chunk c JOIN kb_version v ON v.id=c.version_id
            JOIN kb_document d ON d.id=v.document_id AND d.active_version=v.id AND d.state='PUBLISHED'
            JOIN kb_book b ON b.id=d.book_id
            JOIN kb_generation g ON g.id=v.ready_generation AND g.state='READY'
            WHERE BINARY g.embedding_identity=BINARY ? AND g.dimensions=? AND g.chunk_version=?
              AND (?=1 OR (d.visibility='PUBLIC' AND b.visibility='PUBLIC'))
            """;
    private static final String SELECT_SOURCE = """
            SELECT c.id AS chunk_id,c.body,c.ordinal,v.revision,v.source,v.source_url,
                   DATE_FORMAT(v.created_at,'%Y-%m-%d') AS updated_at,d.id AS document_id,d.name AS title,
                   g.id AS generation,
            """;

    private final JdbcTemplate jdbc;
    private final QdrantKnowledgeStore vectors;
    private final ManagedEmbedding embedding;
    private final ManagedKnowledgeProperties properties;
    private final ManagedReranker reranker;

    ManagedRetrieval(JdbcTemplate jdbc, QdrantKnowledgeStore vectors, ManagedEmbedding embedding,
                     ManagedKnowledgeProperties properties, ManagedReranker reranker) {
        this.jdbc = jdbc;
        this.vectors = vectors;
        this.embedding = embedding;
        this.properties = properties;
        this.reranker = reranker;
    }

    @Override
    public List<Document> retrieve(String question) {
        return debug(question, null, false).hits().stream()
                .filter(hit -> !properties.deterministic() || hit.keywordMatches() != null).map(hit -> {
            var citation = hit.citation();
            return new Document(citation.chunkId().toString(), citation.body(), Map.of(
                    "documentId", citation.documentId().toString(), "title", citation.title(), "source", citation.source(),
                    "sourceUrl", citation.sourceUrl(), "version", Integer.toString(citation.version()),
                    "updatedAt", citation.updatedAt(), "chunkNumber", citation.ordinal()));
        }).toList();
    }

    @Override
    public boolean stillVisible(List<String> ids) {
        return authorized(ids.stream().map(UUID::fromString).toList(), null, false).size() == ids.size();
    }

    Citation citation(UUID chunk, boolean admin) {
        var found = authorized(List.of(chunk), null, admin).get(chunk);
        if (found == null) throw KnowledgeCatalog.notFound();
        return found.citation();
    }

    Debug debug(String question, UUID book, boolean admin) {
        if (question == null || question.isBlank() || question.length() > 500) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT);
        }
        long started = System.nanoTime();
        List<UUID> exposed = generations(book, admin);
        var vectorHits = List.<QdrantKnowledgeStore.Hit>of();
        boolean unavailable = false;
        long vectorStarted = System.nanoTime();
        if (!exposed.isEmpty()) {
            try {
                vectorHits = vectors.search(embedding.profile(), embedding.encode(List.of(question)).get(0), exposed,
                        CANDIDATES, properties.similarityThreshold());
            } catch (RuntimeException dependency) {
                // 向量库或模型失联时只使用通过权限校验的关键词证据。
                unavailable = true;
            }
        }
        long vectorMs = elapsed(vectorStarted);
        long keywordStarted = System.nanoTime();
        var terms = ManagedEmbedding.terms(question).stream().distinct().limit(16).toList();
        var keywords = keywords(terms, book, admin);
        long keywordMs = elapsed(keywordStarted);

        var vectorIds = vectorHits.stream().map(QdrantKnowledgeStore.Hit::chunk).distinct().toList();
        var stillAuthorized = authorized(vectorIds, book, admin);
        var vectorScores = new LinkedHashMap<UUID, Double>();
        var details = new HashMap<UUID, Candidate>();
        for (var hit : vectorHits) {
            var row = stillAuthorized.get(hit.chunk());
            if (row != null && hit.generation().equals(row.generation())
                    && Double.isFinite(hit.score()) && hit.score() >= properties.similarityThreshold()) {
                vectorScores.putIfAbsent(hit.chunk(), hit.score());
                details.put(hit.chunk(), row);
            }
        }
        var keywordScores = new LinkedHashMap<UUID, Integer>();
        for (var keyword : keywords) {
            keywordScores.put(keyword.citation().chunkId(), keyword.keywordMatches());
            details.putIfAbsent(keyword.citation().chunkId(), keyword);
        }
        List<UUID> vectorOrder = new ArrayList<>(vectorScores.keySet());
        List<UUID> keywordOrder = new ArrayList<>(keywordScores.keySet());
        var fused = fuse(vectorOrder, keywordOrder);
        List<Hit> initial = new ArrayList<>();
        for (var result : fused) {
            UUID id = result.id();
            initial.add(new Hit(details.get(id).citation(), vectorScores.get(id), keywordScores.get(id),
                    result.vectorRank(), result.keywordRank(), result.score(), null));
        }
        var ordered = rerank(question, initial);
        // 最终输出前再次查 MySQL。向量、关键词或重排期间发生下架时均不会返回旧候选。
        var selected = ordered.stream().limit(properties.topK()).toList();
        var current = authorized(selected.stream().map(hit -> hit.citation().chunkId()).toList(), book, admin);
        var hits = selected.stream().filter(hit -> {
            UUID id = hit.citation().chunkId();
            return current.containsKey(id) && current.get(id).generation().equals(details.get(id).generation());
        }).toList();
        return new Debug(hits, vectorMs, keywordMs, elapsed(started), unavailable);
    }

    private List<Hit> rerank(String question, List<Hit> initial) {
        if (reranker == null || initial.isEmpty()) return initial;
        try {
            var values = reranker.score(question, List.copyOf(initial));
            return initial.stream().map(hit -> {
                Double score = values.get(hit.citation().chunkId());
                if (score == null || !Double.isFinite(score)) return hit;
                return new Hit(hit.citation(), hit.vectorScore(), hit.keywordMatches(), hit.vectorRank(),
                        hit.keywordRank(), hit.rrfScore(), score);
            }).sorted(Comparator.comparing(Hit::rerankScore, Comparator.nullsLast(Comparator.reverseOrder())))
                    .toList();
        } catch (RuntimeException unavailable) {
            return initial;
        }
    }

    private List<UUID> generations(UUID book, boolean admin) {
        List<Object> args = parameters(admin);
        var ids = jdbc.queryForList("""
                SELECT DISTINCT g.id
                FROM kb_document d JOIN kb_book b ON b.id=d.book_id
                JOIN kb_version v ON v.id=d.active_version AND v.document_id=d.id
                JOIN kb_generation g ON g.id=v.ready_generation AND g.state='READY'
                WHERE d.state='PUBLISHED' AND BINARY g.embedding_identity=BINARY ? AND g.dimensions=?
                  AND g.chunk_version=? AND (?=1 OR (d.visibility='PUBLIC' AND b.visibility='PUBLIC'))
                """ + bookFilter(book, args) + " ORDER BY g.id LIMIT " + (MAX_GENERATIONS + 1),
                String.class, args.toArray());
        if (ids.size() > MAX_GENERATIONS) {
            throw new BusinessException(ErrorCode.KB_UNAVAILABLE, "可检索文档范围超过当前上限");
        }
        return ids.stream().map(UUID::fromString).toList();
    }

    private Map<UUID, Candidate> authorized(List<UUID> ids, UUID book, boolean admin) {
        if (ids.isEmpty()) return Map.of();
        List<Object> args = parameters(admin);
        String filter = bookFilter(book, args);
        ids.forEach(id -> args.add(id.toString()));
        String allowed = " AND c.id IN (" + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ")";
        var rows = query(SELECT_SOURCE + "0 AS keyword_matches " + JOINS + filter + allowed, args);
        Map<UUID, Candidate> result = new HashMap<>();
        rows.forEach(row -> result.put(row.citation().chunkId(), row));
        return result;
    }

    private List<Candidate> keywords(List<String> terms, UUID book, boolean admin) {
        if (terms.isEmpty()) return List.of();
        String score = String.join(" + ", java.util.Collections.nCopies(terms.size(),
                "IF(LOCATE(?, LOWER(c.body)) > 0, 1, 0)"));
        List<Object> args = new ArrayList<>(terms);
        args.addAll(parameters(admin));
        String filter = bookFilter(book, args);
        args.add(terms.size() <= 2 ? 1 : 2);
        return query(SELECT_SOURCE + score + " AS keyword_matches " + JOINS + filter
                + " HAVING keyword_matches>=? ORDER BY keyword_matches DESC,c.id LIMIT " + CANDIDATES, args);
    }

    private List<Candidate> query(String sql, List<Object> args) {
        return jdbc.query(sql, (row, number) -> new Candidate(
                new Citation(UUID.fromString(row.getString("chunk_id")), UUID.fromString(row.getString("document_id")),
                        row.getInt("ordinal"), row.getInt("revision"), row.getString("title"), row.getString("source"),
                        row.getString("source_url"), row.getString("updated_at"), row.getString("body")),
                UUID.fromString(row.getString("generation")), row.getInt("keyword_matches")), args.toArray());
    }

    private List<Object> parameters(boolean admin) {
        var profile = embedding.profile();
        return new ArrayList<>(List.of(profile.embeddingIdentity(), profile.dimensions(), profile.chunkVersion(), admin ? 1 : 0));
    }

    private static String bookFilter(UUID book, List<Object> parameters) {
        if (book == null) return "";
        parameters.add(book.toString());
        return " AND b.id=?";
    }

    static List<Fusion> fuse(List<UUID> vectors, List<UUID> keywords) {
        Map<UUID, Integer> vr = rank(vectors);
        Map<UUID, Integer> kr = rank(keywords);
        var keys = new java.util.TreeSet<>(vr.keySet());
        keys.addAll(kr.keySet());
        return keys.stream().map(key -> new Fusion(key, vr.get(key), kr.get(key), reciprocal(vr.get(key))
                + reciprocal(kr.get(key)))).sorted(Comparator.comparingDouble(Fusion::score).reversed()
                .thenComparing(Fusion::id)).toList();
    }

    private static Map<UUID, Integer> rank(List<UUID> ids) {
        Map<UUID, Integer> ranks = new LinkedHashMap<>();
        for (var id : ids) ranks.putIfAbsent(id, ranks.size() + 1);
        return ranks;
    }

    private static double reciprocal(Integer rank) {
        return rank == null ? 0 : 1.0 / (RRF_CONSTANT + rank);
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    public record Citation(UUID chunkId, UUID documentId, int ordinal, int version, String title, String source,
                           String sourceUrl, String updatedAt, String body) { }
    public record Hit(Citation citation, Double vectorScore, Integer keywordMatches, Integer vectorRank,
                      Integer keywordRank, double rrfScore, Double rerankScore) { }
    public record Debug(List<Hit> hits, long vectorMs, long keywordMs, long elapsedMs, boolean vectorUnavailable) { }
    record Fusion(UUID id, Integer vectorRank, Integer keywordRank, double score) { }
    private record Candidate(Citation citation, UUID generation, int keywordMatches) { }
}
