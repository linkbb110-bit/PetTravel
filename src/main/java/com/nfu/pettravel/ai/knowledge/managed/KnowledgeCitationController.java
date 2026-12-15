package com.nfu.pettravel.ai.knowledge.managed;

import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.utils.UserContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/ai/knowledge/citations")
@ConditionalOnProperty(prefix = "pettravel.ai.knowledge.managed", name = "enabled", havingValue = "true")
class KnowledgeCitationController {
    private final ManagedRetrieval retrieval;

    KnowledgeCitationController(ManagedRetrieval retrieval) {
        this.retrieval = retrieval;
    }

    @GetMapping("/{chunk}")
    ResponseEntity<ApiResponse<ManagedRetrieval.Citation>> find(@PathVariable UUID chunk) {
        if (UserContext.getUserId() == null) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(retrieval.citation(chunk, UserContext.getRole() == UserRole.ADMIN)));
    }
}
