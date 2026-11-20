package com.nfu.pettravel.ai;

import com.nfu.pettravel.common.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/ai/routes")
public class AiRouteRecommendationController {
    private final AiRouteRecommendationService service;

    public AiRouteRecommendationController(AiRouteRecommendationService service) {
        this.service = service;
    }

    @PostMapping("/recommend")
    public ApiResponse<RouteRecommendationResponse> recommend(@Valid @RequestBody RouteRecommendationRequest request) {
        return ApiResponse.success(service.recommend(request));
    }
}
