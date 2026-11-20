package com.nfu.pettravel.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("pettravel.ai")
public record AiModelProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("openai-compatible") String provider,
        @DefaultValue("https://api.openai.com") String baseUrl,
        @DefaultValue("") String model,
        @DefaultValue("/v1/chat/completions") String completionsPath,
        @DefaultValue("2s") Duration connectTimeout,
        @DefaultValue("8s") Duration readTimeout) {
    public AiModelProperties {
        if (connectTimeout == null || readTimeout == null
                || connectTimeout.toMillis() < 10 || connectTimeout.toMillis() > 10000
                || readTimeout.toMillis() < 10 || readTimeout.toMillis() > 30000) {
            throw new IllegalArgumentException("AI connect/read timeouts must be within their supported bounds");
        }
    }
}
