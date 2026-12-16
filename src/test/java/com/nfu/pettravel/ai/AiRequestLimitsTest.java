package com.nfu.pettravel.ai;

import com.nfu.pettravel.utils.UserContext;
import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class AiRequestLimitsTest {
    @Test
    void servletRedispatchOfAnOpenStreamDoesNotConsumeTheQuotaAgain() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        var limiter = new AiRequestLimits(redis, mock(AiMetrics.class), 10);
        var request = new MockHttpServletRequest("POST", "/api/ai/assistant/conversations/test/stream");
        request.setDispatcherType(DispatcherType.ASYNC);
        UserContext.setUserId(77L);
        try {
            assertThat(limiter.preHandle(request, new MockHttpServletResponse(), new Object())).isTrue();
            verifyNoInteractions(redis);
        } finally {
            UserContext.removeUserId();
        }
    }
}
