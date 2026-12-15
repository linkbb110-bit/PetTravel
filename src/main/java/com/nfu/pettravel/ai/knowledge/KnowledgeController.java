package com.nfu.pettravel.ai.knowledge;

import com.nfu.pettravel.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/ai/knowledge")
class KnowledgeController {
    private final KnowledgeService service;

    KnowledgeController(KnowledgeService service) {
        this.service = service;
    }

    @PostMapping("/ask")
    public ApiResponse<KnowledgeAnswer> ask(@Valid @RequestBody Question request) {
        return ApiResponse.success(service.ask(request.question()));
    }

    record Question(@NotBlank @Size(max = 500) String question) { }
}
