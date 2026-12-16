package com.nfu.pettravel.interceptor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.service.TokenAuthenticationService;
import com.nfu.pettravel.utils.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.AsyncHandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@Component
public class JwtTokenInterceptor implements AsyncHandlerInterceptor {
    private static final String BEARER_PREFIX = "Bearer ";

    private final TokenAuthenticationService authenticationService;
    private final ObjectMapper objectMapper;

    public JwtTokenInterceptor(TokenAuthenticationService authenticationService, ObjectMapper objectMapper) {
        this.authenticationService = authenticationService;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        UserContext.removeUserId();
        String authorization = request.getHeader("Authorization");
        if (!StringUtils.hasText(authorization) || !authorization.startsWith(BEARER_PREFIX)) {
            writeFailure(response, ErrorCode.UNAUTHORIZED);
            return false;
        }
        String token = authorization.substring(BEARER_PREFIX.length()).trim();
        if (!StringUtils.hasText(token)) {
            writeFailure(response, ErrorCode.UNAUTHORIZED);
            return false;
        }
        try {
            var identity = authenticationService.authenticate(token);
            UserContext.setUser(identity.userId(), identity.role());
            return true;
        } catch (BusinessException rejected) {
            writeFailure(response, rejected.getErrorCode());
            return false;
        }
    }

    @Override
    public void afterCompletion(
            HttpServletRequest request, HttpServletResponse response, Object handler, Exception exception) {
        UserContext.removeUserId();
    }

    @Override
    public void afterConcurrentHandlingStarted(
            HttpServletRequest request, HttpServletResponse response, Object handler) {
        // SSE 释放 Servlet 请求线程时清理身份，生成线程使用已验证的显式用户 ID。
        UserContext.removeUserId();
    }

    private void writeFailure(HttpServletResponse response, ErrorCode errorCode) throws IOException {
        response.setStatus(errorCode.getHttpStatus().value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), ApiResponse.failure(errorCode));
    }
}
