package com.nfu.pettravel.ai.knowledge.managed;

import com.nfu.pettravel.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

final class KnowledgeIndexWorker {
    private static final Logger LOG = LoggerFactory.getLogger(KnowledgeIndexWorker.class);
    private static final int MAX_ATTEMPTS = 4;
    private static final int MYSQL_DEADLOCK = 1213;
    private static final int CLAIM_RETRIES = 2;
    private static final int CLAIM_WINDOW = 32;
    private static final int MAINTENANCE_BATCH = 16;
    private static final int MAX_CHUNKS = 240;
    private static final int BATCH = 10;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate shortTx;
    private final KnowledgeCatalog catalog;
    private final LocalKnowledgeFiles files;
    private final KnowledgeFileParser parser;
    private final Function<String, List<String>> splitter;
    private final ManagedEmbedding embedding;
    private final QdrantKnowledgeStore vectors;
    private ScheduledExecutorService executor;

    KnowledgeIndexWorker(JdbcTemplate jdbc, PlatformTransactionManager manager, KnowledgeCatalog catalog,
                         LocalKnowledgeFiles files, KnowledgeFileParser parser, Function<String, List<String>> splitter,
                         ManagedEmbedding embedding, QdrantKnowledgeStore vectors) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.shortTx = new TransactionTemplate(manager);
        this.shortTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.shortTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.catalog = catalog;
        this.files = files;
        this.parser = parser;
        this.splitter = splitter;
        this.embedding = embedding;
        this.vectors = vectors;
    }

    void launch(long workInitial, long maintenanceInitial) {
        // 知识处理使用自己的调度资源，模型等待不占用预约关单与交易补偿的调度线程。
        executor = Executors.newScheduledThreadPool(2, action -> {
            Thread thread = new Thread(action, "pettravel-managed-knowledge");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::scheduledIndex, workInitial, 1500, TimeUnit.MILLISECONDS);
        executor.scheduleWithFixedDelay(this::maintenance, maintenanceInitial, 60000, TimeUnit.MILLISECONDS);
    }

    void close() {
        if (executor != null) executor.shutdownNow();
    }

    void scheduledIndex() {
        try {
            indexOne();
        } catch (RuntimeException e) {
            LOG.warn("Knowledge index poll failed: {}", e.getClass().getSimpleName());
        }
    }

    boolean indexOne() {
        Job job = claim();
        if (job == null) return false;
        String stage = "FILE_PARSE";
        try {
            byte[] raw = files.read(job.version());
            if (!VectorProfile.sha256(raw).equals(job.hash())) throw new IOException("Staged checksum mismatch");
            String body = parser.extract(job.format(), raw);
            List<String> parts = splitter.apply(body).stream().filter(part -> !part.isBlank()).distinct().toList();
            if (parts.isEmpty() || parts.size() > MAX_CHUNKS || parts.stream().anyMatch(part -> part.length() > 1000)) {
                throw new IOException("Chunk limit reached");
            }
            List<UUID> ids = chunkIds(job.version(), parts);
            for (int start = 0; start < parts.size(); start += BATCH) {
                int end = Math.min(start + BATCH, parts.size());
                if (!checkpoint(job, start, parts.size())) return true;
                stage = "EMBEDDING";
                List<float[]> encoded = embedding.encode(parts.subList(start, end));
                if (!checkpoint(job, start, parts.size())) return true;
                stage = "VECTOR_WRITE";
                List<QdrantKnowledgeStore.Point> points = new ArrayList<>();
                for (int index = start; index < end; index++) {
                    points.add(new QdrantKnowledgeStore.Point(ids.get(index), job.book(), job.document(), job.version(),
                            job.generation(), encoded.get(index - start)));
                }
                vectors.upsert(embedding.profile(), points);
            }
            if (vectors.count(embedding.profile(), job.generation()) != parts.size()) {
                throw new IllegalStateException("Vector count mismatch");
            }
            stage = "COMMIT";
            complete(job, body, parts, ids);
        } catch (IOException | RuntimeException failed) {
            LOG.warn("Knowledge index failed: version={} stage={} type={}", job.version(), stage,
                    failed.getClass().getSimpleName());
            fail(job, stage);
        }
        return true;
    }

    private Job claim() {
        // 队列筛选不加锁。合并条件和排序可能扫描多条索引记录，只在认领候选时锁主键。
        var candidates = jdbc.queryForList("""
                SELECT j.version_id,v.document_id FROM kb_job j JOIN kb_version v ON v.id=j.version_id
                WHERE j.attempts<? AND ((j.state='PENDING' AND j.available_at<=UTC_TIMESTAMP(6))
                   OR (j.state='RUNNING' AND j.lease_until<=UTC_TIMESTAMP(6)))
                ORDER BY j.available_at,j.version_id LIMIT ?
                """, MAX_ATTEMPTS, CLAIM_WINDOW);
        for (var candidate : candidates) {
            String version = (String) candidate.get("version_id");
            String document = (String) candidate.get("document_id");
            Job claimed = claimWithRetry(version, document);
            if (claimed != null) return claimed;
        }
        return null;
    }

    private Job claimWithRetry(String version, String document) {
        for (int retry = 0; ; retry++) {
            try {
                return shortTx.execute(status -> claimCandidate(version, document));
            } catch (DataAccessException failure) {
                // execute 已完成数据库回滚。只重试 MySQL 明确回滚的死锁，模型和向量操作在认领提交之后。
                if (retry >= CLAIM_RETRIES || !(failure.getMostSpecificCause() instanceof SQLException cause)
                        || cause.getErrorCode() != MYSQL_DEADLOCK || !"40001".equals(cause.getSQLState())) {
                    throw failure;
                }
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(10, 21) * (1L << retry));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
        }
    }

    private Job claimCandidate(String version, String document) {
        // 与完成、删除、重建保持文档在任务之前。跳过被占用的主键，避免让其他文档排队。
        var owner = jdbc.queryForList("""
                SELECT book_id,state FROM kb_document WHERE id=? FOR UPDATE SKIP LOCKED
                """, document);
        if (owner.isEmpty() || "DELETED".equals(owner.get(0).get("state"))) return null;
        var rows = jdbc.queryForList("""
                SELECT generation,attempts FROM kb_job WHERE version_id=? AND attempts<?
                  AND ((state='PENDING' AND available_at<=UTC_TIMESTAMP(6))
                    OR (state='RUNNING' AND lease_until<=UTC_TIMESTAMP(6)))
                FOR UPDATE SKIP LOCKED
                """, version, MAX_ATTEMPTS);
        if (rows.isEmpty()) return null;
        var row = rows.get(0);
        var identity = KnowledgeCatalog.one(jdbc.queryForList("SELECT format,content_hash FROM kb_version WHERE id=?",
                version));
        if (row.get("generation") != null) retire(row.get("generation").toString());
        UUID generation = UUID.randomUUID();
        var profile = embedding.profile();
        jdbc.update("""
                INSERT INTO kb_generation(id,version_id,embedding_identity,dimensions,chunk_version,state,updated_at)
                VALUES (?,?,?,?,?,'BUILDING',UTC_TIMESTAMP(6))
                """, generation.toString(), version, profile.embeddingIdentity(), profile.dimensions(),
                profile.chunkVersion());
        jdbc.update("""
                UPDATE kb_job SET state='RUNNING',generation=?,attempts=attempts+1,processed=0,total=0,
                lease_until=UTC_TIMESTAMP(6)+INTERVAL 75 SECOND,error_code=NULL,updated_at=UTC_TIMESTAMP(6)
                WHERE version_id=?
                """, generation.toString(), version);
        return new Job(UUID.fromString(version), generation, UUID.fromString(document), uuid(owner.get(0).get("book_id")),
                KnowledgeFileParser.Format.valueOf((String) identity.get("format")),
                (String) identity.get("content_hash"), ((Number) row.get("attempts")).intValue() + 1);
    }

    private boolean checkpoint(Job job, int processed, int total) {
        return jdbc.update("""
                UPDATE kb_job SET processed=?,total=?,lease_until=UTC_TIMESTAMP(6)+INTERVAL 75 SECOND,
                    updated_at=UTC_TIMESTAMP(6)
                WHERE version_id=? AND generation=? AND state='RUNNING' AND lease_until>UTC_TIMESTAMP(6)
                """, processed, total, job.version().toString(), job.generation().toString()) == 1;
    }

    private List<UUID> chunkIds(UUID version, List<String> parts) {
        List<UUID> ids = new ArrayList<>();
        for (int index = 0; index < parts.size(); index++) {
            byte[] identity = (version + ":" + embedding.profile().chunkVersion() + ":" + (index + 1) + ":"
                    + parts.get(index)).getBytes(StandardCharsets.UTF_8);
            ids.add(UUID.nameUUIDFromBytes(identity));
        }
        return ids;
    }

    private void complete(Job job, String body, List<String> parts, List<UUID> ids) {
        tx.executeWithoutResult(status -> {
            // 按文档 → 任务的统一顺序提交，防止删除和迟到任务恢复已失效的文档。
            catalog.lockDocument(job.document());
            int changed = jdbc.update("""
                    UPDATE kb_job SET state='READY',processed=?,total=?,lease_until=NULL,error_code=NULL,updated_at=UTC_TIMESTAMP(6)
                    WHERE version_id=? AND generation=? AND state='RUNNING' AND lease_until>UTC_TIMESTAMP(6)
                    """, parts.size(), parts.size(), job.version().toString(), job.generation().toString());
            if (changed == 0) return;
            var prior = jdbc.queryForObject("SELECT ready_generation FROM kb_version WHERE id=?", String.class,
                    job.version().toString());
            jdbc.update("DELETE FROM kb_chunk WHERE version_id=?", job.version().toString());
            List<Object[]> insert = new ArrayList<>();
            for (int index = 0; index < parts.size(); index++) {
                insert.add(new Object[]{ids.get(index).toString(), job.version().toString(), index + 1, parts.get(index)});
            }
            jdbc.batchUpdate("INSERT INTO kb_chunk(id,version_id,ordinal,body) VALUES (?,?,?,?)", insert);
            jdbc.update("UPDATE kb_version SET body=?,ready_generation=? WHERE id=?", body,
                    job.generation().toString(), job.version().toString());
            jdbc.update("UPDATE kb_generation SET state='READY',updated_at=UTC_TIMESTAMP(6) WHERE id=?",
                    job.generation().toString());
            if (prior != null) retire(prior);
        });
    }

    private void fail(Job job, String error) {
        tx.executeWithoutResult(status -> {
            boolean finalFailure = "FILE_PARSE".equals(error) || job.attempt() >= MAX_ATTEMPTS;
            int changed = jdbc.update("""
                    UPDATE kb_job SET state=?,error_code=?,lease_until=NULL,available_at=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(6)),
                       updated_at=UTC_TIMESTAMP(6) WHERE version_id=? AND generation=? AND state='RUNNING'
                        AND lease_until>UTC_TIMESTAMP(6)
                    """, finalFailure ? "FAILED" : "PENDING", error, 5 * (1 << job.attempt()),
                    job.version().toString(), job.generation().toString());
            if (changed == 1) retire(job.generation().toString());
        });
    }

    void maintenance() {
        try {
            expireExhaustedLeases();
            reconcile();
            cleanup();
        } catch (RuntimeException e) {
            LOG.warn("Knowledge index maintenance deferred: {}", e.getClass().getSimpleName());
        }
    }

    private void expireExhaustedLeases() {
        // 维护线程独立处理终态，即使队列没有可认领任务也能回收过期租约。
        var expired = jdbc.queryForList("""
                SELECT version_id FROM kb_job WHERE state='RUNNING'
                  AND lease_until<=UTC_TIMESTAMP(6) AND attempts>=?
                ORDER BY lease_until,version_id LIMIT ?
                """, String.class, MAX_ATTEMPTS, MAINTENANCE_BATCH);
        for (String version : expired) {
            shortTx.executeWithoutResult(status -> {
                var eligible = jdbc.queryForList("""
                        SELECT version_id FROM kb_job WHERE version_id=? AND state='RUNNING'
                          AND lease_until<=UTC_TIMESTAMP(6) AND attempts>=? FOR UPDATE SKIP LOCKED
                        """, String.class, version, MAX_ATTEMPTS);
                if (!eligible.isEmpty()) {
                    jdbc.update("""
                            UPDATE kb_job SET state='FAILED',lease_until=NULL,error_code='LEASE_EXPIRED',
                              updated_at=UTC_TIMESTAMP(6) WHERE version_id=?
                            """, version);
                }
            });
        }
    }

    private boolean tryLockJob(String version) {
        return !jdbc.queryForList("SELECT version_id FROM kb_job WHERE version_id=? FOR UPDATE SKIP LOCKED",
                String.class, version).isEmpty();
    }

    private void retireAbandonedGenerations() {
        var candidates = jdbc.queryForList("""
                SELECT g.id,g.version_id FROM kb_generation g JOIN kb_job j ON j.version_id=g.version_id
                WHERE g.state='BUILDING' AND (j.generation IS NULL OR j.generation<>g.id
                   OR j.state<>'RUNNING' OR j.lease_until<=UTC_TIMESTAMP(6))
                ORDER BY g.updated_at,g.id LIMIT ?
                """, MAINTENANCE_BATCH);
        for (var candidate : candidates) {
            String version = (String) candidate.get("version_id");
            String generation = (String) candidate.get("id");
            shortTx.executeWithoutResult(status -> {
                // 先锁任务再判断该代租约，避免联表更新先锁向量代，也避免回收已续租的工作器。
                if (!tryLockJob(version)) return;
                jdbc.update("""
                        UPDATE kb_generation SET state='RETIRED',updated_at=UTC_TIMESTAMP(6)
                        WHERE id=? AND state='BUILDING' AND EXISTS (SELECT 1 FROM kb_job WHERE version_id=?
                          AND (generation IS NULL OR generation<>? OR state<>'RUNNING'
                               OR lease_until<=UTC_TIMESTAMP(6)))
                        """, generation, version, generation);
            });
        }
    }

    void reconcile() {
        var rows = jdbc.queryForList("""
                SELECT g.id,g.version_id,g.embedding_identity,g.dimensions,g.chunk_version,v.document_id
                FROM kb_generation g JOIN kb_version v ON v.ready_generation=g.id
                JOIN kb_document d ON d.active_version=v.id
                WHERE g.state='READY' AND d.state='PUBLISHED' ORDER BY g.updated_at LIMIT 8
                """);
        for (var row : rows) {
            String generation = row.get("id").toString();
            var expected = jdbc.queryForList("SELECT id FROM kb_chunk WHERE version_id=?", String.class, row.get("version_id"))
                    .stream().map(UUID::fromString).toList();
            var actual = vectors.indexedChunks(profile(row), uuid(generation));
            if (actual.size() == expected.size() && new HashSet<>(actual).equals(new HashSet<>(expected))) {
                jdbc.update("UPDATE kb_generation SET updated_at=UTC_TIMESTAMP(6) WHERE id=? AND state='READY'", generation);
                continue;
            }
            tx.executeWithoutResult(status -> {
                try {
                    catalog.lockDocument(uuid(row.get("document_id")));
                } catch (BusinessException removed) {
                    return;
                }
                // 和完成路径统一为文档、任务、版本、向量代。
                if (!tryLockJob(row.get("version_id").toString())) return;
                int changed = jdbc.update("UPDATE kb_version SET ready_generation=NULL WHERE id=? AND ready_generation=?",
                        row.get("version_id"), generation);
                if (changed == 0) return;
                retire(generation);
                jdbc.update("""
                        UPDATE kb_job SET state='PENDING',attempts=0,processed=0,total=0,generation=NULL,
                          error_code='RECONCILE',available_at=UTC_TIMESTAMP(6),updated_at=UTC_TIMESTAMP(6)
                        WHERE version_id=? AND state<>'RUNNING'
                        """, row.get("version_id"));
            });
        }
    }

    void cleanup() {
        // 只有不参与当前有效索引/任务的代才退役。向量删除即使重试也不会删到候选发布代。
        retireAbandonedGenerations();
        jdbc.update("""
                UPDATE kb_generation g JOIN kb_version v ON v.ready_generation=g.id
                JOIN kb_document d ON d.id=v.document_id JOIN kb_version live ON live.id=d.active_version
                SET g.state='RETIRED',g.updated_at=UTC_TIMESTAMP(6),v.ready_generation=NULL
                WHERE g.state='READY' AND v.revision<live.revision AND g.updated_at<UTC_TIMESTAMP(6)-INTERVAL 10 MINUTE
                """);
        var rows = jdbc.queryForList("""
                SELECT g.*,v.document_id FROM kb_generation g JOIN kb_version v ON v.id=g.version_id
                WHERE (g.state='RETIRED' AND g.updated_at<=UTC_TIMESTAMP(6)-INTERVAL 2 MINUTE)
                   OR (g.state='CLEANED' AND g.updated_at<=UTC_TIMESTAMP(6)-INTERVAL 1 DAY)
                ORDER BY g.updated_at LIMIT 16
                """);
        for (var row : rows) {
            UUID generation = uuid(row.get("id"));
            vectors.deleteVersion(profile(row), uuid(row.get("document_id")), uuid(row.get("version_id")), generation);
            jdbc.update("UPDATE kb_generation SET state='CLEANED',updated_at=UTC_TIMESTAMP(6) WHERE id=?",
                    generation.toString());
        }
        purgeRemovedSources();
    }

    private void purgeRemovedSources() {
        var versions = jdbc.queryForList("""
                SELECT v.id FROM kb_version v JOIN kb_document d ON d.id=v.document_id
                WHERE d.state='DELETED' AND d.updated_at<=UTC_TIMESTAMP(6)-INTERVAL 2 MINUTE
                  AND v.file_purged_at IS NULL AND NOT EXISTS (
                    SELECT 1 FROM kb_generation g WHERE g.version_id=v.id AND g.state<>'CLEANED')
                ORDER BY v.id LIMIT 16
                """, String.class);
        for (String id : versions) {
            if (!files.discard(UUID.fromString(id))) continue;
            tx.executeWithoutResult(status -> {
                jdbc.update("DELETE FROM kb_chunk WHERE version_id=?", id);
                jdbc.update("""
                        UPDATE kb_version SET body=NULL,ready_generation=NULL,file_purged_at=UTC_TIMESTAMP(6)
                        WHERE id=? AND file_purged_at IS NULL
                        """, id);
            });
        }
    }

    private void retire(String id) {
        jdbc.update("""
                UPDATE kb_generation SET state='RETIRED',updated_at=UTC_TIMESTAMP(6)
                WHERE id=? AND state<>'CLEANED'
                """, id);
    }

    private static UUID uuid(Object value) {
        return UUID.fromString(value.toString());
    }

    static VectorProfile profile(Map<String, Object> row) {
        return new VectorProfile((String) row.get("embedding_identity"), ((Number) row.get("dimensions")).intValue(),
                (String) row.get("chunk_version"));
    }

    private record Job(UUID version, UUID generation, UUID document, UUID book, KnowledgeFileParser.Format format,
                       String hash, int attempt) { }
}
