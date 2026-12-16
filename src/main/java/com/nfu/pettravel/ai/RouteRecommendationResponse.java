package com.nfu.pettravel.ai;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.List;

public record RouteRecommendationResponse(Mode mode, FallbackReason fallbackReason, List<Route> routes) {
    public enum Mode { MODEL, RULE_FALLBACK, NO_CANDIDATES }
    public enum FallbackReason { NOT_CONFIGURED, MODEL_TIMEOUT, MODEL_UNAVAILABLE, INVALID_RESPONSE }
    /** 以字符串传输长整型 ID，场次字段只在场次级推荐中返回。 */
    public record Route(String routeId, String title, BigDecimal price,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String sessionId,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String startsAt,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String endsAt,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Integer availableStock) {
        public Route(String routeId, String title, BigDecimal price) {
            this(routeId, title, price, null, null, null, null);
        }

        CandidateKey key() {
            return new CandidateKey(routeId, sessionId);
        }
    }

    /** 候选身份由路线及场次组合确定，旧模式只使用路线编号。 */
    record CandidateKey(String routeId, String sessionId) { }
}
