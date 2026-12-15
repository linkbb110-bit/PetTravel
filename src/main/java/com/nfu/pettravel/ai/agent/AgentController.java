package com.nfu.pettravel.ai.agent;

import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.utils.UserContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

import static com.nfu.pettravel.ai.agent.AgentTypes.Task;
import static com.nfu.pettravel.ai.agent.AgentTypes.View;

@RestController
@RequestMapping("/api/ai/assistant/conversations/{conversation}/agent/tasks")
@Validated
class AgentController {
    private final AgentStore store;
    private final AgentWorkflow workflow;

    AgentController(AgentStore store, AgentWorkflow workflow) {
        this.store = store;
        this.workflow = workflow;
    }

    @PostMapping
    ApiResponse<View> start(@PathVariable UUID conversation, @Valid @RequestBody Start request) {
        return ApiResponse.success(workflow.start(owner(), conversation.toString(),
                request.requestId().toString(), request.goal()));
    }

    @GetMapping
    ApiResponse<List<Task>> list(@PathVariable UUID conversation) {
        return ApiResponse.success(store.list(owner(), conversation.toString()));
    }

    @GetMapping("/{id}")
    ApiResponse<View> get(@PathVariable UUID conversation, @PathVariable UUID id) {
        return ApiResponse.success(checked(owner(), conversation, id));
    }

    @PostMapping("/{id}/revise")
    ApiResponse<View> revise(@PathVariable UUID conversation, @PathVariable UUID id,
                             @Valid @RequestBody Revision request) {
        long owner = owner();
        checked(owner, conversation, id);
        return ApiResponse.success(workflow.revise(owner, id.toString(), request.revision(),
                request.clarification(), request.petId()));
    }

    @PostMapping("/{id}/cancel")
    ApiResponse<View> cancel(@PathVariable UUID conversation, @PathVariable UUID id,
                             @Valid @RequestBody Version request) {
        long owner = owner();
        checked(owner, conversation, id);
        return ApiResponse.success(store.cancel(owner, id.toString(), request.revision()));
    }

    View checked(long owner, UUID conversation, UUID task) {
        View view = store.view(owner, task.toString());
        if (!conversation.toString().equals(view.task().conversationId())) {
            throw new BusinessException(ErrorCode.AI_CONVERSATION_NOT_FOUND);
        }
        return view;
    }

    private long owner() {
        Long owner = UserContext.getUserId();
        if (owner == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return owner;
    }

    record Start(@NotNull UUID requestId, @NotBlank @Size(max = 1200) String goal) { }
    record Revision(@Positive int revision, @NotBlank @Size(max = 1200) String clarification,
                    @Pattern(regexp = "[1-9][0-9]{0,18}") String petId) { }
    record Version(@Positive int revision) { }
}
