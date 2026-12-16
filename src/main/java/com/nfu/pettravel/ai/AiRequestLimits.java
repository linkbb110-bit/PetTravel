package com.nfu.pettravel.ai;

import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.utils.UserContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.List;

/** 在 JWT 之后按主体限制推理入口。Redis 原子计数与 TTL 防止多实例突破配额。 */
@Component
public class AiRequestLimits implements HandlerInterceptor {
    private static final DefaultRedisScript<Long> INCREMENT = new DefaultRedisScript<>("""
            local attempts=redis.call('INCR',KEYS[1])
            if attempts==1 then redis.call('EXPIRE',KEYS[1],60) end
            return attempts
            """, Long.class);

    private final StringRedisTemplate redis;
    private final AiMetrics metrics;
    private final int maximum;

    public AiRequestLimits(StringRedisTemplate redis, AiMetrics metrics,
                           @Value("${pettravel.ai.requests-per-minute:0}") int maximum) {
        if (maximum < 0 || maximum > 1000) {
            throw new IllegalArgumentException("AI request limit must be between 0 and 1000");
        }
        this.redis = redis;
        this.metrics = metrics;
        this.maximum = maximum;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse reply, Object handler) {
        String path = request.getRequestURI();
        Long user = UserContext.getUserId();
        // SSE 终止时的 Servlet 异步重派发属于原请求，不应再占用一次推理配额。
        if (maximum == 0 || user == null || request.getDispatcherType() != DispatcherType.REQUEST
                || !"POST".equals(request.getMethod())
                || !(path.endsWith("/stream") || path.endsWith("/recommend") || path.endsWith("/recommend/tools")
                || path.endsWith("/ask") || path.endsWith("/agent/tasks") || path.endsWith("/revise"))) {
            return true;
        }
        final Long used;
        try {
            used = redis.execute(INCREMENT, List.of("pettravel:ai:quota:" + user));
        } catch (DataAccessException unavailable) {
            metrics.result("admission", "UNAVAILABLE");
            throw new BusinessException(ErrorCode.AI_UNAVAILABLE);
        }
        if (used == null || used > maximum) {
            reply.setHeader("Retry-After", "60");
            metrics.result("admission", "RATE_LIMITED");
            throw new BusinessException(ErrorCode.AI_RATE_LIMITED);
        }
        metrics.result("admission", "ACCEPTED");
        return true;
    }
}
