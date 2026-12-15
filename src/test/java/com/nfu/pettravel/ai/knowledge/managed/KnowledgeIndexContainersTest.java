package com.nfu.pettravel.ai.knowledge.managed;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
