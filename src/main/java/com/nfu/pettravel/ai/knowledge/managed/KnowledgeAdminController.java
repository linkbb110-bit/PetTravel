package com.nfu.pettravel.ai.knowledge.managed;

import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.common.annotation.AdminOnly;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.utils.UserContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@AdminOnly
@RestController
@RequestMapping("/api/admin/knowledge")
@ConditionalOnProperty(prefix = "pettravel.ai.knowledge.managed", name = "enabled", havingValue = "true")
class KnowledgeAdminController {
    private final KnowledgeCatalog catalog;
    private final QdrantKnowledgeStore vectors;
    private final ManagedRetrieval retrieval;

    KnowledgeAdminController(KnowledgeCatalog catalog, QdrantKnowledgeStore vectors, ManagedRetrieval retrieval) {
        this.catalog = catalog;
        this.vectors = vectors;
        this.retrieval = retrieval;
    }

    @GetMapping("/health")
    ApiResponse<Map<String, Boolean>> health() {
        return ApiResponse.success(Map.of("qdrant", vectors.healthy()));
    }

    @PostMapping("/debug")
    ApiResponse<ManagedRetrieval.Debug> debug(@Valid @RequestBody Search request) {
        return ApiResponse.success(retrieval.debug(request.question(), request.book(), true));
    }

    @GetMapping("/books")
    ApiResponse<List<Map<String, Object>>> books() {
        return ApiResponse.success(catalog.books());
    }

    @GetMapping("/audit")
    ApiResponse<List<Map<String, Object>>> audit() {
        return ApiResponse.success(catalog.auditEvents());
    }

    @PostMapping("/books")
    ApiResponse<UUID> create(@Valid @RequestBody Book book) {
        return ApiResponse.success(catalog.createBook(owner(), book.name(), book.visibility()));
    }

    @PatchMapping("/books/{id}")
    ApiResponse<Void> update(@PathVariable UUID id, @Valid @RequestBody Book book) {
        catalog.updateBook(owner(), id, book.name(), book.visibility());
        return ApiResponse.success();
    }

    @GetMapping("/books/{id}/documents")
    ApiResponse<List<Map<String, Object>>> documents(@PathVariable UUID id) {
        return ApiResponse.success(catalog.documents(id));
    }

    @PostMapping("/books/{id}/documents")
    ApiResponse<KnowledgeCatalog.Upload> upload(@PathVariable UUID id, @RequestParam(required = false) UUID document,
            @RequestParam String title, @RequestParam KnowledgeCatalog.Visibility visibility, @RequestParam String source,
            @RequestParam(required = false) String sourceUrl, @RequestParam MultipartFile file) throws IOException {
        if (file.getSize() > KnowledgeFileParser.MAX_BYTES) throw new BusinessException(ErrorCode.FILE_INVALID);
        return ApiResponse.success(catalog.receive(owner(), id, document, title, visibility, source, sourceUrl,
                file.getOriginalFilename(), file.getBytes()));
    }

    @GetMapping("/documents/{id}/versions")
    ApiResponse<List<Map<String, Object>>> versions(@PathVariable UUID id) {
        return ApiResponse.success(catalog.versions(id));
    }

    @GetMapping("/versions/{id}")
    ApiResponse<Map<String, Object>> preview(@PathVariable UUID id) {
        return ApiResponse.success(catalog.preview(id));
    }

    @PostMapping("/documents/{id}/publish/{version}")
    ApiResponse<Void> publish(@PathVariable UUID id, @PathVariable UUID version) {
        catalog.publish(owner(), id, version);
        return ApiResponse.success();
    }

    @PatchMapping("/documents/{id}/visibility")
    ApiResponse<Void> visibility(@PathVariable UUID id, @Valid @RequestBody Visibility request) {
        catalog.documentVisibility(owner(), id, request.visibility());
        return ApiResponse.success();
    }

    @PostMapping("/documents/{id}/hide")
    ApiResponse<Void> hide(@PathVariable UUID id) {
        catalog.hide(owner(), id, false);
        return ApiResponse.success();
    }

    @DeleteMapping("/documents/{id}")
    ApiResponse<Void> delete(@PathVariable UUID id) {
        catalog.hide(owner(), id, true);
        return ApiResponse.success();
    }

    @PostMapping("/versions/{id}/reindex")
    ApiResponse<Void> reindex(@PathVariable UUID id) {
        catalog.reindex(owner(), id);
        return ApiResponse.success();
    }

    private static long owner() {
        Long owner = UserContext.getUserId();
        if (owner == null) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        return owner;
    }

    record Book(@NotBlank @Size(max = 100) String name, @NotNull KnowledgeCatalog.Visibility visibility) { }
    record Visibility(@NotNull KnowledgeCatalog.Visibility visibility) { }
    record Search(@NotBlank @Size(max = 500) String question, UUID book) { }
}
