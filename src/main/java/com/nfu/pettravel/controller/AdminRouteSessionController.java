package com.nfu.pettravel.controller;

import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.annotation.AdminOnly;
import com.nfu.pettravel.dto.RouteSessionWriteRequest;
import com.nfu.pettravel.service.RouteSessionManagementService;
import com.nfu.pettravel.service.RouteSessionManagementService.SessionView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 管理员场次管理入口，使用系统当前角色鉴权。
 *
 * @author Codex
 * @date 2026/12/11
 */
@RestController
@RequestMapping("/api/admin")
@AdminOnly
@Validated
public class AdminRouteSessionController {
    private final RouteSessionManagementService sessions;

    public AdminRouteSessionController(RouteSessionManagementService sessions) {
        this.sessions = sessions;
    }

    @GetMapping("/routes/{routeId}/sessions")
    public ApiResponse<List<SessionView>> list(
            @PathVariable @Positive long routeId, @RequestParam(required = false) @Positive Long before) {
        return ApiResponse.success(sessions.list(routeId, before));
    }

    @PostMapping("/routes/{routeId}/sessions")
    public ApiResponse<SessionView> create(
            @PathVariable @Positive long routeId, @Valid @RequestBody RouteSessionWriteRequest body) {
        return get(sessions.create(routeId, body));
    }

    @GetMapping("/sessions/{sessionId}")
    public ApiResponse<SessionView> get(@PathVariable @Positive long sessionId) {
        return ApiResponse.success(sessions.get(sessionId));
    }

    @PatchMapping("/sessions/{sessionId}")
    public ApiResponse<SessionView> update(
            @PathVariable @Positive long sessionId, @Valid @RequestBody RouteSessionWriteRequest body) {
        sessions.update(sessionId, body);
        return get(sessionId);
    }

    @PostMapping("/sessions/{sessionId}/publish")
    public ApiResponse<SessionView> publish(@PathVariable @Positive long sessionId) {
        sessions.publish(sessionId);
        return get(sessionId);
    }

    @PostMapping("/sessions/{sessionId}/stop-sales")
    public ApiResponse<SessionView> stopSales(@PathVariable @Positive long sessionId) {
        sessions.stopSales(sessionId);
        return get(sessionId);
    }

    @PostMapping("/sessions/{sessionId}/cancel")
    public ApiResponse<SessionView> cancel(@PathVariable @Positive long sessionId) {
        sessions.cancel(sessionId);
        return get(sessionId);
    }
}
