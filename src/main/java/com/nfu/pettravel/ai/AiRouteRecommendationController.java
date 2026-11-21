package com.nfu.pettravel.ai;

import com.nfu.pettravel.common.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/ai/routes")
public class AiRouteRecommendationController {
    private final AiRouteRecommendationService service;
    private final AiToolRecommendationService tools;

    public AiRouteRecommendationController(AiRouteRecommendationService service, AiToolRecommendationService tools) {
        this.service = service;
        this.tools = tools;
    }

    @PostMapping("/recommend")
    public ApiResponse<RouteRecommendationResponse> recommend(@Valid @RequestBody RouteRecommendationRequest request) {
        return ApiResponse.success(service.recommend(request));
    }

    @PostMapping("/recommend/tools")
    public ApiResponse<RouteRecommendationResponse> recommendWithTools(@Valid @RequestBody RouteRecommendationRequest request) {
        return ApiResponse.success(tools.recommend(request));
    }
}
