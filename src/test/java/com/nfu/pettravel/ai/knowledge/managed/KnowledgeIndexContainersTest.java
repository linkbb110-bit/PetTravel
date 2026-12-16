package com.nfu.pettravel.ai.knowledge.managed;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class KnowledgeIndexContainersTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");
    @Container
    static final GenericContainer<?> QDRANT = new GenericContainer<>("qdrant/qdrant:v1.16.3")
            .withExposedPorts(6333).withEnv("QDRANT__TELEMETRY_DISABLED", "true").waitingFor(Wait.forHttp("/readyz"));
    static DriverManagerDataSource data;
    @TempDir
    Path directory;

    @BeforeAll
    static void migrateEmptyDatabase() {
        data = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(data).load().migrate();
        new JdbcTemplate(data).execute("CREATE TABLE kb_claim_retry_probe (id INT PRIMARY KEY,touches INT NOT NULL) ENGINE=InnoDB");
    }

    @Test
    void concurrentClaimIsUniqueAndDeleteCleansOnlyOwnedGeneration() throws Exception {
        var f = fixture();
        var upload = upload(f, null, "准备宠物饮水与装备一");
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(f.worker()::indexOne);
            var b = pool.submit(f.worker()::indexOne);
            assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        } finally {
            pool.shutdownNow();
        }
        assertThat(job(f, upload).get("state")).isEqualTo("READY");
        UUID generation = generation(f, upload);
        assertThat(f.vectors().count(f.embedding().profile(), generation)).isOne();
        f.catalog().publish(801, upload.document(), upload.version());
        f.catalog().hide(801, upload.document(), true);
        assertThat(f.vectors().count(f.embedding().profile(), generation)).isOne();
        f.jdbc().update("UPDATE kb_generation SET updated_at=UTC_TIMESTAMP(6)-INTERVAL 3 MINUTE WHERE id=?",
                generation.toString());
        f.jdbc().update("UPDATE kb_document SET updated_at=UTC_TIMESTAMP(6)-INTERVAL 3 MINUTE WHERE id=?",
                upload.document().toString());
        f.worker().cleanup();
        assertThat(f.vectors().count(f.embedding().profile(), generation)).isZero();
        assertThat(directory.resolve(upload.version() + ".bin")).doesNotExist();
        assertThat(f.jdbc().queryForObject("SELECT COUNT(*) FROM kb_chunk WHERE version_id=?", Integer.class,
                upload.version().toString())).isZero();
    }

    @Test
    void liveLeaseLockDoesNotBlockExpirySweepOrOtherClaims() throws Exception {
        var f = fixture();
        var live = upload(f, null, "正在续租的任务");
        var exhausted = upload(f, null, "已经耗尽重试次数的任务");
        var pending = upload(f, null, "另一个可以认领的任务");
        var blocked = f.jdbc().update("""
                UPDATE kb_job SET state='RUNNING',attempts=1,lease_until=UTC_TIMESTAMP(6)+INTERVAL 10 MINUTE
                WHERE version_id=?
                """, live.version().toString());
        assertThat(blocked).isOne();
        expire(f, exhausted, 4);
        var pool = Executors.newFixedThreadPool(3);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            var holder = pool.submit(() -> new TransactionTemplate(f.manager()).executeWithoutResult(status -> {
                f.jdbc().queryForObject("SELECT version_id FROM kb_job WHERE version_id=? FOR UPDATE",
                        String.class, live.version().toString());
                locked.countDown();
                await(release);
            }));
            await(locked);
            var work = pool.submit(f.worker()::indexOne);
            var maintenance = pool.submit(f.worker()::maintenance);
            assertThat(work.get(10, TimeUnit.SECONDS)).isTrue();
            maintenance.get(10, TimeUnit.SECONDS);
            assertThat(job(f, live)).containsEntry("state", "RUNNING").containsEntry("attempts", 1);
            assertThat(job(f, exhausted)).containsEntry("state", "FAILED").containsEntry("error_code", "LEASE_EXPIRED");
            assertThat(job(f, pending)).containsEntry("state", "READY").containsEntry("attempts", 1);
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void separateWorkersRepeatedlyClaimDistinctJobsOnce() throws Exception {
        var f = fixture();
        var pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 8; round++) {
                var jobs = new ArrayList<KnowledgeCatalog.Upload>();
                for (int slot = 0; slot < 4; slot++) {
                    jobs.add(upload(f, null, "并发索引任务 " + round + "-" + slot));
                }
                var ready = new CountDownLatch(4);
                var start = new CountDownLatch(1);
                var runs = new ArrayList<Future<Boolean>>();
                for (int slot = 0; slot < 4; slot++) {
                    runs.add(pool.submit(() -> {
                        ready.countDown();
                        await(start);
                        return f.worker().indexOne();
                    }));
                }
                await(ready);
                start.countDown();
                for (var run : runs) {
                    assertThat(run.get(10, TimeUnit.SECONDS)).isTrue();
                }
                for (var upload : jobs) {
                    assertThat(job(f, upload)).containsEntry("state", "READY").containsEntry("attempts", 1);
                    assertThat(f.vectors().count(f.embedding().profile(), generation(f, upload))).isOne();
                }
                assertThat(f.worker().indexOne()).isFalse();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void exhaustedLeaseFailsWithoutAnyClaimableJob() {
        var f = fixture();
        var upload = upload(f, null, "重启后也必须清理的过期任务");
        expire(f, upload, 4);
        f.worker().maintenance();
        assertThat(job(f, upload)).containsEntry("state", "FAILED").containsEntry("attempts", 4)
                .containsEntry("error_code", "LEASE_EXPIRED").containsEntry("lease_until", null);
        assertThat(f.worker().indexOne()).isFalse();
    }

    @Test
    void expiredWorkerCannotOverwriteGenerationRecoveredByNewWorker() throws Exception {
        var f = fixture();
        var upload = upload(f, null, "租约恢复的出行资料");
        var encoding = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var stale = new ManagedEmbedding(f.embedding().profile(), text -> {
            encoding.countDown();
            await(resume);
            return f.embedding().encode(text);
        });
        var pool = Executors.newSingleThreadExecutor();
        try {
            var old = pool.submit(f.worker(f.jdbc(), stale, f.vectors())::indexOne);
            await(encoding);
            UUID oldGeneration = generation(f, upload);
            expire(f, upload, 1);
            assertThat(f.worker().indexOne()).isTrue();
            UUID current = generation(f, upload);
            assertThat(current).isNotEqualTo(oldGeneration);
            f.catalog().publish(801, upload.document(), upload.version());
            resume.countDown();
            assertThat(old.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(job(f, upload)).containsEntry("state", "READY").containsEntry("attempts", 2);
            assertThat(active(f, upload)).isEqualTo(upload.version().toString());
            assertThat(generation(f, upload)).isEqualTo(current);
            assertThat(f.vectors().count(f.embedding().profile(), current)).isOne();
            assertThat(f.vectors().count(f.embedding().profile(), oldGeneration)).isZero();
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void deadlockedClaimRollsBackBeforeRetryAndIndexesOnlyOnce() throws Exception {
        var f = fixture();
        var upload = upload(f, null, "认领死锁后安全重试");
        String version = upload.version().toString();
        f.jdbc().update("""
                INSERT INTO kb_claim_retry_probe(id,touches) VALUES
                (1,0),(2,0),(3,0),(4,0),(5,0),(6,0),(7,0),(8,0)
                """);
        var lockedProbe = new CountDownLatch(1);
        var firstInsert = new CountDownLatch(1);
        var firstGeneration = new AtomicReference<String>();
        var encodes = new AtomicInteger();
        var deadlock = new AtomicReference<SQLException>();
        var access = new JdbcTemplate(data) {
            @Override
            public int update(String sql, Object... args) {
                int changed = super.update(sql, args);
                if (sql.stripLeading().startsWith("INSERT INTO kb_generation")
                        && firstGeneration.compareAndSet(null, args[0].toString())) {
                    firstInsert.countDown();
                    try {
                        super.update("UPDATE kb_claim_retry_probe SET touches=touches+1 WHERE id=1");
                    } catch (DataAccessException error) {
                        if (error.getMostSpecificCause() instanceof SQLException cause) {
                            deadlock.set(cause);
                        }
                        throw error;
                    }
                }
                return changed;
            }
        };
        var model = new ManagedEmbedding(f.embedding().profile(), text -> {
            encodes.incrementAndGet();
            return f.embedding().encode(text);
        });
        var pool = Executors.newSingleThreadExecutor();
        try {
            var blocker = pool.submit(() -> new TransactionTemplate(f.manager()).executeWithoutResult(status -> {
                // 多次实际写入使 InnoDB 选择工作器作为较小事务的死锁牺牲者。
                f.jdbc().update("UPDATE kb_claim_retry_probe SET touches=touches+1 WHERE id BETWEEN 1 AND 8");
                lockedProbe.countDown();
                await(firstInsert);
                f.jdbc().queryForObject("SELECT version_id FROM kb_job WHERE version_id=? FOR UPDATE", String.class,
                        version);
            }));
            await(lockedProbe);
            assertThat(f.worker(access, model, f.vectors()).indexOne()).isTrue();
            blocker.get(10, TimeUnit.SECONDS);
            assertThat((Throwable) deadlock.get()).isNotNull();
            assertThat(deadlock.get().getErrorCode()).isEqualTo(1213);
            assertThat(deadlock.get().getSQLState()).isEqualTo("40001");
            assertThat(f.jdbc().queryForObject("SELECT COUNT(*) FROM kb_generation WHERE id=?", Integer.class,
                    firstGeneration.get())).isZero();
            assertThat(job(f, upload)).containsEntry("state", "READY").containsEntry("attempts", 1);
            assertThat(encodes.get()).isOne();
            assertThat(f.vectors().count(f.embedding().profile(), generation(f, upload))).isOne();
        } finally {
            pool.shutdownNow();
        }
    }


    @Test
    void failedEmbeddingAndUnavailableVectorBackendKeepOldPublishedVersion() {
        var f = fixture();
        var first = upload(f, null, "旧安全装备二");
        f.worker().indexOne();
        f.catalog().publish(801, first.document(), first.version());
        var updated = upload(f, first.document(), "更新后的安全清单二");
        var bad = new ManagedEmbedding(f.embedding().profile(), text -> { throw new IllegalStateException("fixture"); });
        f.worker(f.jdbc(), bad, f.vectors()).indexOne();
        assertThat(job(f, updated)).containsEntry("state", "PENDING").containsEntry("error_code", "EMBEDDING");
        assertThat(active(f, updated)).isEqualTo(first.version().toString());
        due(f, updated);
        f.worker(f.jdbc(), f.embedding(), new QdrantKnowledgeStore(URI.create("http://127.0.0.1:1"), "")).indexOne();
        assertThat(job(f, updated)).containsEntry("error_code", "VECTOR_WRITE");
        assertThat(active(f, updated)).isEqualTo(first.version().toString());
        due(f, updated);
        // 创建新工作器模拟进程重启，直接读取原有数据库任务与本地原件。
        f.worker().indexOne();
        f.catalog().publish(801, updated.document(), updated.version());
        assertThat(active(f, updated)).isEqualTo(updated.version().toString());
    }

    @Test
    void sqlFailureAfterVectorWriteLeavesAnUnpublishedGenerationAndCanRecover() {
        var f = fixture();
        var upload = upload(f, null, "持久化事务测试三");
        var abort = new AtomicBoolean(true);
        var failing = new JdbcTemplate(data) {
            @Override
            public int[] batchUpdate(String sql, List<Object[]> arguments) {
                if (sql.startsWith("INSERT INTO kb_chunk") && abort.getAndSet(false)) {
                    throw new IllegalStateException("fixture transaction failure");
                }
                return super.batchUpdate(sql, arguments);
            }
        };
        f.worker(failing, f.embedding(), f.vectors()).indexOne();
        assertThat(job(f, upload)).containsEntry("error_code", "COMMIT").containsEntry("state", "PENDING");
        assertThat(active(f, upload)).isNull();
        assertThat(f.jdbc().queryForObject("SELECT COUNT(*) FROM kb_chunk WHERE version_id=?", Integer.class,
                upload.version().toString())).isZero();
        f.jdbc().update("""
                UPDATE kb_job SET state='RUNNING',lease_until=UTC_TIMESTAMP(6)-INTERVAL 5 SECOND WHERE version_id=?
                """, upload.version().toString());
        assertThat(f.worker().indexOne()).isTrue();
        assertThat(job(f, upload).get("state")).isEqualTo("READY");
    }

    @Test
    void chineseHybridSearchAndReferencesRecheckActiveVisibility() {
        var f = fixture();
        var upload = upload(f, null, "装备清单包括饮水、携宠用品和牵引绳。");
        f.worker().indexOne();
        var settings = new ManagedKnowledgeProperties(true, URI.create("http://127.0.0.1"), directory,
                true, "", 192, 4, .15);
        var reader = new ManagedRetrieval(f.jdbc(), f.vectors(), f.embedding(), settings, null);
        assertThat(reader.debug("装备清单饮水", f.book(), false).hits()).isEmpty();
        f.catalog().publish(801, upload.document(), upload.version());
        var hits = reader.debug("装备清单饮水", f.book(), false).hits();
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).keywordMatches()).isGreaterThanOrEqualTo(2);
        assertThat(hits.get(0).keywordRank()).isEqualTo(1);
        assertThat(hits.get(0).vectorRank()).isEqualTo(1);
        assertThat(hits.get(0).rrfScore()).isEqualTo(2.0 / 61);
        UUID chunk = hits.get(0).citation().chunkId();
        assertThat(reader.citation(chunk, false).body()).contains("牵引绳");
        assertThat(reader.debug("天体物理火星", f.book(), false).hits()).isEmpty();
        var offline = new ManagedRetrieval(f.jdbc(),
                new QdrantKnowledgeStore(URI.create("http://127.0.0.1:1"), ""), f.embedding(), settings, null);
        assertThat(offline.debug("装备清单饮水", f.book(), false))
                .satisfies(result -> {
                    assertThat(result.vectorUnavailable()).isTrue();
                    assertThat(result.hits()).hasSize(1);
                    assertThat(result.hits().get(0).vectorScore()).isNull();
                });
        f.catalog().documentVisibility(801, upload.document(), KnowledgeCatalog.Visibility.ADMIN);
        assertThat(reader.debug("装备清单饮水", f.book(), false).hits()).isEmpty();
        assertThat(reader.stillVisible(List.of(chunk.toString()))).isFalse();
        assertThatThrownBy(() -> reader.citation(chunk, false)).isInstanceOf(com.nfu.pettravel.exception.BusinessException.class);
        assertThat(reader.citation(chunk, true).version()).isOne();
        f.catalog().hide(801, upload.document(), false);
        assertThatThrownBy(() -> reader.citation(chunk, true)).isInstanceOf(com.nfu.pettravel.exception.BusinessException.class);
        assertThat(f.vectors().count(f.embedding().profile(), generation(f, upload))).isOne();
    }

    @Test
    void reconcilesWrongChunkIdsEvenWhenPointCountMatches() {
        var f = fixture();
        var upload = upload(f, null, "清点围栏和物品的对账测试");
        f.worker().indexOne();
        f.catalog().publish(801, upload.document(), upload.version());
        var prior = generation(f, upload);
        f.vectors().deleteVersion(f.embedding().profile(), upload.document(), upload.version(), prior);
        f.vectors().upsert(f.embedding().profile(), List.of(new QdrantKnowledgeStore.Point(UUID.randomUUID(), f.book(),
                upload.document(), upload.version(), prior, f.embedding().encode(List.of("容器模拟错配")).get(0))));
        assertThat(f.vectors().count(f.embedding().profile(), prior)).isOne();
        f.worker().reconcile();
        assertThat(job(f, upload)).containsEntry("state", "PENDING").containsEntry("error_code", "RECONCILE");
        assertThat(f.jdbc().queryForObject("SELECT ready_generation FROM kb_version WHERE id=?", String.class,
                upload.version().toString())).isNull();
        assertThat(f.worker().indexOne()).isTrue();
        assertThat(generation(f, upload)).isNotEqualTo(prior);
        assertThat(f.vectors().count(f.embedding().profile(), generation(f, upload))).isOne();
    }

    private static void expire(Fixture f, KnowledgeCatalog.Upload upload, int attempts) {
        assertThat(f.jdbc().update("""
                UPDATE kb_job SET state='RUNNING',attempts=?,lease_until=UTC_TIMESTAMP(6)-INTERVAL 5 SECOND
                WHERE version_id=?
                """, attempts, upload.version().toString())).isOne();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while coordinating database concurrency", interrupted);
        }
    }


    private Fixture fixture() {
        var jdbc = new JdbcTemplate(data);
        // 上个用例的任务已进入终态，只清理本测试库中的遗留待执行任务。
        jdbc.update("UPDATE kb_job SET state='CANCELLED' WHERE state IN ('PENDING','RUNNING')");
        var manager = new DataSourceTransactionManager(data);
        var files = new LocalKnowledgeFiles(directory);
        var parser = new KnowledgeFileParser();
        var catalog = new KnowledgeCatalog(jdbc, manager, files, parser);
        return new Fixture(jdbc, manager, files, parser, catalog,
                catalog.createBook(801, "容器知识库", KnowledgeCatalog.Visibility.PUBLIC),
                ManagedEmbedding.deterministic(192), new QdrantKnowledgeStore(
                URI.create("http://" + QDRANT.getHost() + ":" + QDRANT.getMappedPort(6333)), ""));
    }

    private static KnowledgeCatalog.Upload upload(Fixture f, UUID document, String text) {
        return f.catalog().receive(801, f.book(), document, "出行准备", KnowledgeCatalog.Visibility.PUBLIC,
                "容器样例", "", "sample.txt", text.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Object> job(Fixture f, KnowledgeCatalog.Upload upload) {
        return f.jdbc().queryForMap("SELECT * FROM kb_job WHERE version_id=?", upload.version().toString());
    }

    private static UUID generation(Fixture f, KnowledgeCatalog.Upload upload) {
        return UUID.fromString((String) job(f, upload).get("generation"));
    }

    private static String active(Fixture f, KnowledgeCatalog.Upload upload) {
        return f.jdbc().queryForObject("SELECT active_version FROM kb_document WHERE id=?", String.class,
                upload.document().toString());
    }

    private static void due(Fixture f, KnowledgeCatalog.Upload upload) {
        f.jdbc().update("UPDATE kb_job SET available_at=UTC_TIMESTAMP(6) WHERE version_id=?", upload.version().toString());
    }

    private record Fixture(JdbcTemplate jdbc, DataSourceTransactionManager manager, LocalKnowledgeFiles files,
                           KnowledgeFileParser parser, KnowledgeCatalog catalog, UUID book, ManagedEmbedding embedding,
                           QdrantKnowledgeStore vectors) {
        KnowledgeIndexWorker worker() {
            return worker(jdbc, embedding, vectors);
        }

        KnowledgeIndexWorker worker(JdbcTemplate access, ManagedEmbedding model, QdrantKnowledgeStore store) {
            return new KnowledgeIndexWorker(access, manager, catalog, files, parser, List::of, model, store);
        }
    }
}
