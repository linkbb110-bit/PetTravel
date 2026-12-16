package com.nfu.pettravel.ai.assistant;

import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.utils.UserContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/ai/assistant/conversations")
@Validated
class AssistantController {
    private final AssistantHistory history;
    private final AssistantStream streams;

    AssistantController(AssistantHistory history, AssistantStream streams) {
        this.history = history;
        this.streams = streams;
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

    @PostMapping("/{id}/stream")
    ResponseEntity<SseEmitter> stream(@PathVariable UUID id, @Valid @RequestBody Send request) {
        String question = request.message().strip();
        if (AssistantMemory.bytes(question) > AssistantMemory.MAX_INPUT_BYTES
                || question.codePoints().anyMatch(code -> Character.isISOControl(code) && code != '\n' && code != '\t')) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT);
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .header("Cache-Control", "no-store").header("X-Accel-Buffering", "no")
                .body(streams.stream(owner(), id.toString(), request.requestId().toString(), question));
    }

    @PostMapping("/{id}/requests/{requestId}/stop")
    ApiResponse<AssistantHistory.Message> stop(@PathVariable UUID id, @PathVariable UUID requestId) {
        return ApiResponse.success(streams.stop(owner(), id.toString(), requestId.toString()));
    }

    static long owner() {
        Long user = UserContext.getUserId();
        if (user == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return user;
    }

    record Title(@NotBlank @Size(max = 80) String title) { }
    record Send(@NotNull UUID requestId, @NotBlank @Size(max = 1200) String message) { }
}
