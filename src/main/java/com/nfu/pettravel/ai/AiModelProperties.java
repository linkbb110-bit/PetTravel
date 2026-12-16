package com.nfu.pettravel.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.time.Duration;

@ConfigurationProperties("pettravel.ai")
public record AiModelProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("openai-compatible") String provider,
        @DefaultValue("https://api.openai.com") String baseUrl,
        @DefaultValue("") String model,
        @DefaultValue("/v1/chat/completions") String completionsPath,
        @DefaultValue("2s") Duration connectTimeout,
        @DefaultValue("8s") Duration readTimeout,
        @DefaultValue("10s") Duration requestTimeout,
        @DefaultValue("256") int completionTokens) {
    @ConstructorBinding
    public AiModelProperties {
        if (completionTokens < 32 || completionTokens > 2048) {
            throw new IllegalArgumentException("AI completion tokens must be between 32 and 2048");
        }
        if (connectTimeout == null || readTimeout == null
                || connectTimeout.toMillis() < 10 || connectTimeout.toMillis() > 10000
                || readTimeout.toMillis() < 10 || readTimeout.toMillis() > 30000
                || requestTimeout == null || requestTimeout.toMillis() < 10 || requestTimeout.toMillis() > 30000) {
            throw new IllegalArgumentException("AI timeouts must be within their supported bounds");
        }
    }

    public AiModelProperties(boolean enabled, String provider, String baseUrl, String model,
                             String completionsPath, Duration connectTimeout, Duration readTimeout) {
        this(enabled, provider, baseUrl, model, completionsPath, connectTimeout, readTimeout, Duration.ofSeconds(10));
    }

    public AiModelProperties(boolean enabled, String provider, String baseUrl, String model, String completionsPath,
                             Duration connectTimeout, Duration readTimeout, Duration requestTimeout) {
        this(enabled, provider, baseUrl, model, completionsPath, connectTimeout, readTimeout, requestTimeout, 256);
    }

    public Duration httpTimeout() {
        return requestTimeout.compareTo(readTimeout) < 0 ? requestTimeout : readTimeout;
    }
}
