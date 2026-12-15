package com.nfu.pettravel.ai.assistant;

import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.utils.UserContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/ai/assistant/conversations")
@Validated
class AssistantController {
    private final AssistantHistory history;

    AssistantController(AssistantHistory history) {
        this.history = history;
    }

    @PostMapping
    ApiResponse<AssistantHistory.Conversation> create(@Valid @RequestBody Title request) {
        return ApiResponse.success(history.create(owner(), request.title().strip()));
    }

    @GetMapping
    ApiResponse<List<AssistantHistory.Conversation>> list() {
        return ApiResponse.success(history.list(owner()));
    }

    @PatchMapping("/{id}")
    ApiResponse<AssistantHistory.Conversation> rename(@PathVariable UUID id, @Valid @RequestBody Title request) {
        return ApiResponse.success(history.rename(owner(), id.toString(), request.title().strip()));
    }

    @DeleteMapping("/{id}")
    ApiResponse<Void> delete(@PathVariable UUID id) {
        history.delete(owner(), id.toString());
        return ApiResponse.success(null);
    }

    @GetMapping("/{id}/messages")
    ApiResponse<AssistantHistory.Page> messages(@PathVariable UUID id,
            @RequestParam(defaultValue = "9223372036854775807") @Positive long before,
            @RequestParam(defaultValue = "30") @Min(1) @Max(50) int size) {
        return ApiResponse.success(history.page(owner(), id.toString(), before, size));
    }

    static long owner() {
        Long user = UserContext.getUserId();
        if (user == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return user;
    }

    record Title(@NotBlank @Size(max = 80) String title) { }
}
