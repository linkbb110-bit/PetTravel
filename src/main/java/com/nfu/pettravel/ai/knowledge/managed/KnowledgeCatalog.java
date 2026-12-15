package com.nfu.pettravel.ai.knowledge.managed;

import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class KnowledgeCatalog {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final LocalKnowledgeFiles files;
    private final KnowledgeFileParser parser;

    KnowledgeCatalog(JdbcTemplate jdbc, PlatformTransactionManager manager,
                     LocalKnowledgeFiles files, KnowledgeFileParser parser) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.files = files;
        this.parser = parser;
    }

    UUID createBook(long actor, String name, Visibility visibility) {
        UUID id = UUID.randomUUID();
        transaction.executeWithoutResult(status -> {
            jdbc.update("""
                    INSERT INTO kb_book VALUES (?, ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    """, id.toString(), label(name, 100), visibility.name());
            audit(actor, "BOOK_CREATE", id);
        });
        return id;
    }

    void updateBook(long actor, UUID id, String name, Visibility visibility) {
        transaction.executeWithoutResult(status -> {
            lockBook(id);
            jdbc.update("UPDATE kb_book SET name=?, visibility=?, updated_at=UTC_TIMESTAMP(6) WHERE id=?",
                    label(name, 100), visibility.name(), id.toString());
            audit(actor, "BOOK_UPDATE", id);
        });
    }

    List<Map<String, Object>> books() {
        return jdbc.queryForList("""
                SELECT b.id, b.name, b.visibility, b.updated_at,
                    (SELECT COUNT(*) FROM kb_document d WHERE d.book_id=b.id AND d.state<>'DELETED') AS documents,
                    (SELECT COUNT(*) FROM kb_document d JOIN kb_chunk c ON c.version_id=d.active_version
                       WHERE d.book_id=b.id AND d.state='PUBLISHED') AS chunks,
                    (SELECT COUNT(*) FROM kb_document d JOIN kb_version v ON v.document_id=d.id
                       JOIN kb_job j ON j.version_id=v.id WHERE d.book_id=b.id AND j.state='FAILED') AS failures
                FROM kb_book b ORDER BY b.updated_at DESC, b.id LIMIT 100
                """);
    }

    List<Map<String, Object>> auditEvents() {
        return jdbc.queryForList("""
                SELECT actor_id,action,target_id,created_at FROM kb_audit ORDER BY id DESC LIMIT 100
                """);
    }

    List<Map<String, Object>> documents(UUID book) {
        return jdbc.queryForList("""
                SELECT d.id, d.name, d.visibility, d.state, d.active_version, d.updated_at,
                       v.id AS latest_version, v.revision, v.format, v.byte_size, v.content_hash, j.state AS index_state,
                       j.processed, j.total, j.error_code
                FROM kb_document d
                LEFT JOIN kb_version v ON v.id=(SELECT x.id FROM kb_version x WHERE x.document_id=d.id
                                                ORDER BY x.revision DESC LIMIT 1)
                LEFT JOIN kb_job j ON j.version_id=v.id
                WHERE d.book_id=? AND d.state<>'DELETED' ORDER BY d.updated_at DESC, d.id LIMIT 200
                """, book.toString());
    }

    List<Map<String, Object>> versions(UUID document) {
        return jdbc.queryForList("""
                SELECT v.id, v.revision, v.filename, v.format, v.byte_size, v.content_hash, v.source, v.source_url,
                       v.ready_generation, v.created_at, j.state AS index_state, j.processed, j.total, j.attempts, j.error_code
                FROM kb_version v JOIN kb_job j ON j.version_id=v.id JOIN kb_document d ON d.id=v.document_id
                WHERE d.id=? AND d.state<>'DELETED' ORDER BY v.revision DESC LIMIT 100
                """, document.toString());
    }

    Map<String, Object> preview(UUID version) {
        var result = jdbc.queryForList("""
                SELECT v.id, d.id AS document, d.name, v.revision, v.body, v.source, v.source_url, j.state AS index_state
                FROM kb_version v JOIN kb_document d ON d.id=v.document_id JOIN kb_job j ON j.version_id=v.id
                WHERE v.id=? AND d.state<>'DELETED'
                """, version.toString());
        Map<String, Object> preview = new java.util.LinkedHashMap<>(one(result));
        preview.put("chunks", jdbc.queryForList("SELECT id, ordinal, body FROM kb_chunk WHERE version_id=? ORDER BY ordinal",
                version.toString()));
        return preview;
    }

    Upload receive(long actor, UUID book, UUID document, String title, Visibility visibility, String source,
                   String sourceUrl, String filename, byte[] raw) {
        String normalizedTitle = label(title, 150);
        String normalizedSource = label(source, 160);
        String link = sourceUrl(sourceUrl);
        KnowledgeFileParser.Format format;
        UUID version = UUID.randomUUID();
        try {
            format = parser.validate(filename, raw);
        } catch (IOException invalid) {
            throw new BusinessException(ErrorCode.FILE_INVALID, "知识文件格式、名称或大小不符合要求");
        }
        try {
            files.put(version, raw);
        } catch (IOException unavailable) {
            throw new BusinessException(ErrorCode.KB_UNAVAILABLE, "知识文件存储暂不可用");
        }

        UUID docId = document == null ? UUID.randomUUID() : document;
        String hash = VectorProfile.sha256(raw);
        try {
            return transaction.execute(status -> {
                lockBook(book);
                Integer duplicates = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM kb_version v JOIN kb_document d ON d.id=v.document_id
                        WHERE d.book_id=? AND d.state<>'DELETED' AND v.content_hash=?
                        """, Integer.class, book.toString(), hash);
                if (duplicates != null && duplicates > 0) {
                    throw new BusinessException(ErrorCode.KB_CONFLICT, "知识库已有相同内容");
                }
                if (document == null) {
                    jdbc.update("""
                            INSERT INTO kb_document(id, book_id, name, visibility, state, created_at, updated_at)
                            VALUES (?, ?, ?, ?, 'DRAFT', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                            """, docId.toString(), book.toString(), normalizedTitle, visibility.name());
                } else {
                    var existing = lockDocument(docId);
                    if (!book.toString().equals(existing.get("book_id"))) throw notFound();
                    // 覆盖文档的显示权限须走单独管理动作，上传失败版本不能改变当前发布文档的权限。
                    jdbc.update("UPDATE kb_document SET updated_at=UTC_TIMESTAMP(6) WHERE id=?", docId.toString());
                }
                int revision = jdbc.queryForObject("SELECT COALESCE(MAX(revision),0)+1 FROM kb_version WHERE document_id=?",
                        Integer.class, docId.toString());
                jdbc.update("""
                        INSERT INTO kb_version(id, document_id, revision, filename, format, byte_size, content_hash, source,
                                               source_url, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6))
                        """, version.toString(), docId.toString(), revision, filename, format.name(), raw.length, hash,
                        normalizedSource, link);
                jdbc.update("""
                        INSERT INTO kb_job(version_id, state, available_at, updated_at)
                        VALUES (?, 'PENDING', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                        """, version.toString());
                audit(actor, "UPLOAD", version);
                return new Upload(docId, version, revision);
            });
        } catch (RuntimeException failed) {
            // 提交结果可能不明确，只有确认版本未登记时才删除文件。
            try {
                Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM kb_version WHERE id=?", Integer.class, version.toString());
                if (rows != null && rows == 0) files.discard(version);
            } catch (RuntimeException unavailable) {
                // 数据库恢复前保守保留原件。
            }
            throw failed;
        }
    }

    void documentVisibility(long actor, UUID doc, Visibility access) {
        transaction.executeWithoutResult(status -> {
            lockDocument(doc);
            jdbc.update("UPDATE kb_document SET visibility=?,updated_at=UTC_TIMESTAMP(6) WHERE id=?", access.name(),
                    doc.toString());
            audit(actor, "DOCUMENT_VISIBILITY", doc);
        });
    }

    void publish(long actor, UUID doc, UUID version) {
        transaction.executeWithoutResult(status -> {
            lockDocument(doc);
            var ready = one(jdbc.queryForList("""
                    SELECT v.ready_generation, g.state FROM kb_version v
                    LEFT JOIN kb_generation g ON g.id=v.ready_generation
                    WHERE v.document_id=? AND v.id=?
                    """, doc.toString(), version.toString()));
            if (!"READY".equals(ready.get("state"))) {
                throw new BusinessException(ErrorCode.KB_CONFLICT, "版本索引尚未完成");
            }
            jdbc.update("""
                    UPDATE kb_document SET active_version=?, state='PUBLISHED', updated_at=UTC_TIMESTAMP(6) WHERE id=?
                    """, version.toString(), doc.toString());
            audit(actor, "PUBLISH", version);
        });
    }

    void hide(long actor, UUID doc, boolean deleted) {
        transaction.executeWithoutResult(status -> {
            lockDocument(doc);
            jdbc.update("UPDATE kb_document SET state=?,active_version=NULL,updated_at=UTC_TIMESTAMP(6) WHERE id=?",
                    deleted ? "DELETED" : "HIDDEN", doc.toString());
            if (deleted) {
                jdbc.update("""
                        UPDATE kb_job j JOIN kb_version v ON v.id=j.version_id
                        SET j.state='CANCELLED',j.lease_until=NULL,j.updated_at=UTC_TIMESTAMP(6)
                        WHERE v.document_id=?
                        """, doc.toString());
                jdbc.update("""
                        UPDATE kb_generation g JOIN kb_version v ON v.id=g.version_id
                        SET g.state='RETIRED',g.updated_at=UTC_TIMESTAMP(6) WHERE v.document_id=? AND g.state<>'CLEANED'
                        """, doc.toString());
            }
            audit(actor, deleted ? "DELETE" : "HIDE", doc);
        });
    }

    void reindex(long actor, UUID version) {
        transaction.executeWithoutResult(status -> {
            var row = one(jdbc.queryForList("SELECT document_id FROM kb_version WHERE id=?", version.toString()));
            lockDocument(UUID.fromString((String) row.get("document_id")));
            int changed = jdbc.update("""
                    UPDATE kb_job SET state='PENDING', attempts=0, lease_until=NULL, processed=0, total=0,
                      generation=NULL, available_at=UTC_TIMESTAMP(6), error_code=NULL, updated_at=UTC_TIMESTAMP(6)
                    WHERE version_id=? AND (state<>'RUNNING' OR lease_until<=UTC_TIMESTAMP(6))
                    """, version.toString());
            if (changed == 0) throw new BusinessException(ErrorCode.KB_CONFLICT, "索引任务正在运行");
            audit(actor, "REINDEX", version);
        });
    }

    private void lockBook(UUID id) {
        one(jdbc.queryForList("SELECT id FROM kb_book WHERE id=? FOR UPDATE", id.toString()));
    }

    Map<String, Object> lockDocument(UUID id) {
        return one(jdbc.queryForList("""
                SELECT id,book_id,state FROM kb_document WHERE id=? AND state<>'DELETED' FOR UPDATE
                """, id.toString()));
    }

    private void audit(long actor, String action, UUID target) {
        jdbc.update("INSERT INTO kb_audit(actor_id,action,target_id,created_at) VALUES (?,?,?,UTC_TIMESTAMP(6))",
                actor, action, target.toString());
    }

    static Map<String, Object> one(List<Map<String, Object>> entries) {
        if (entries.isEmpty()) throw notFound();
        return entries.get(0);
    }

    static BusinessException notFound() {
        return new BusinessException(ErrorCode.KB_NOT_FOUND);
    }

    private static String label(String value, int maximum) {
        if (value == null || value.isBlank() || value.length() > maximum
                || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT);
        }
        return value.strip();
    }

    private static String sourceUrl(String text) {
        if (text == null || text.isBlank()) return "";
        String value = label(text, 400);
        try {
            URI uri = URI.create(value);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null) {
                return uri.toString();
            }
        } catch (IllegalArgumentException malformed) {
            // 以业务参数错误返回。
        }
        throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "来源链接必须是有效 HTTPS 地址");
    }

    enum Visibility { PUBLIC, ADMIN }
    record Upload(UUID document, UUID version, int revision) { }
}
