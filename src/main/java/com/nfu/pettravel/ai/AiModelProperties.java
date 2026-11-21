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
        @DefaultValue("10s") Duration requestTimeout) {
    @ConstructorBinding
    public AiModelProperties {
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

    public Duration httpTimeout() {
        return requestTimeout.compareTo(readTimeout) < 0 ? requestTimeout : readTimeout;
    }
}
