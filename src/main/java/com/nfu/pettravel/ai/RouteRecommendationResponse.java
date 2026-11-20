package com.nfu.pettravel.ai;

import java.math.BigDecimal;
import java.util.List;

public record RouteRecommendationResponse(Mode mode, FallbackReason fallbackReason, List<Route> routes) {
    public enum Mode { MODEL, RULE_FALLBACK, NO_CANDIDATES }
    public enum FallbackReason { NOT_CONFIGURED, MODEL_TIMEOUT, MODEL_UNAVAILABLE, INVALID_RESPONSE }
    /** Strings preserve snowflake IDs without floating-point rounding in models or JavaScript clients. */
    public record Route(String routeId, String title, BigDecimal price) { }
}
