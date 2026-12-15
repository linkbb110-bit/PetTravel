package com.nfu.pettravel.ai.knowledge.managed;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nfu.pettravel.exception.BusinessException;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;

@Testcontainers
class KnowledgeCatalogMysqlTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");
    private static DriverManagerDataSource data;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() {
        data = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(data);
        Flyway.configure().dataSource(data).target("20261215.01").load().migrate();
        jdbc.update("""
                INSERT INTO sys_user(id, username, password, role_type, status, create_time, update_time)
                VALUES (801, 'kb-owner', 'fixture', 1, 1, UTC_TIMESTAMP(), UTC_TIMESTAMP())
                """);
        Flyway.configure().dataSource(data).load().migrate();
    }

    @Test
    void migratesAnExistingDeploymentAndPreservesUsers() {
        assertThat(jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name LIKE 'kb_%'
                """, String.class)).contains("kb_book", "kb_document", "kb_version", "kb_chunk", "kb_job",
                "kb_generation", "kb_audit");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM sys_user WHERE id=801", Integer.class)).isOne();
    }

    @Test
    void receivesVersionsRejectsDuplicatesAndPreventsEarlyPublication(@TempDir Path directory) {
        var catalog = new KnowledgeCatalog(jdbc, new DataSourceTransactionManager(data),
                new LocalKnowledgeFiles(directory), new KnowledgeFileParser());
        var access = KnowledgeCatalog.Visibility.PUBLIC;
        var book = catalog.createBook(801, "中文出行", access);
        var first = catalog.receive(801, book, null, "初版", access, "本地资料", null, "travel.md",
                "携宠出行备好饮水".getBytes(StandardCharsets.UTF_8));
        assertThat(catalog.documents(book)).hasSize(1);
        assertThat(catalog.versions(first.document()).get(0)).containsEntry("index_state", "PENDING");
        assertThatThrownBy(() -> catalog.publish(801, first.document(), first.version()))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> catalog.receive(801, book, null, "重复", access, "本地资料", null, "travel.txt",
                "携宠出行备好饮水".getBytes(StandardCharsets.UTF_8))).isInstanceOf(BusinessException.class);
        var second = catalog.receive(801, book, first.document(), "更新", access, "本地资料", null, "travel.txt",
                "携宠出行随身带水和牵引绳".getBytes(StandardCharsets.UTF_8));
        assertThat(second.revision()).isEqualTo(2);
        assertThat(catalog.versions(first.document())).hasSize(2);
        catalog.hide(801, first.document(), true);
        assertThat(catalog.documents(book)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM kb_audit WHERE target_id=?", Integer.class,
                first.document().toString())).isOne();
    }
}
