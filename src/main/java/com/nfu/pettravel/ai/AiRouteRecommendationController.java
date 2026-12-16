package com.nfu.pettravel.ai;

import com.nfu.pettravel.common.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/ai/routes")
public class AiRouteRecommendationController {
    private final AiRouteRecommendationService service;
    private final AiToolRecommendationService tools;
    private final AiMetrics metrics;

    public AiRouteRecommendationController(AiRouteRecommendationService service, AiToolRecommendationService tools, AiMetrics metrics) {
        this.service = service;
        this.tools = tools;
        this.metrics = metrics;
    }

    @PostMapping("/recommend")
    public ApiResponse<RouteRecommendationResponse> recommend(@Valid @RequestBody RouteRecommendationRequest request) {
        return observe("routes", () -> service.recommend(request));
    }

    @PostMapping("/recommend/tools")
    public ApiResponse<RouteRecommendationResponse> recommendWithTools(@Valid @RequestBody RouteRecommendationRequest request) {
        return observe("routes-tools", () -> tools.recommend(request));
    }

    private ApiResponse<RouteRecommendationResponse> observe(String scope, java.util.function.Supplier<RouteRecommendationResponse> request) {
        try {
            var response = request.get();
            metrics.result(scope, response.fallbackReason() == null ? response.mode().name() : response.fallbackReason().name());
            return ApiResponse.success(response);
        } catch (RuntimeException failure) {
            metrics.result(scope, "ERROR");
            throw failure;
        }
    }
}
