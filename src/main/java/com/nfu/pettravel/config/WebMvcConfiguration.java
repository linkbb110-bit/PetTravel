package com.nfu.pettravel.config;

import com.nfu.pettravel.interceptor.JwtTokenInterceptor;
import com.nfu.pettravel.ai.AiRequestLimits;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebMvcConfiguration implements WebMvcConfigurer {

    private final JwtTokenInterceptor jwtTokenInterceptor;

    private final AiRequestLimits aiRequestLimits;

    public WebMvcConfiguration(JwtTokenInterceptor jwtTokenInterceptor, AiRequestLimits aiRequestLimits) {
        this.jwtTokenInterceptor = jwtTokenInterceptor;
        this.aiRequestLimits = aiRequestLimits;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(jwtTokenInterceptor)
                .addPathPatterns("/api/**") // 拦截所有 /api 开头的请求
                .excludePathPatterns("/api/user/login") // 放行登录接口
                .excludePathPatterns("/api/user/register")
                .excludePathPatterns("/api/payments/webhooks/simulator") // 使用独立的网关签名鉴权
                .excludePathPatterns("/doc.html", "/webjars/**", "/v3/api-docs/**"); // 放行 Knife4j 文档资源
        registry.addInterceptor(aiRequestLimits).addPathPatterns("/api/ai/**");
    }
}
