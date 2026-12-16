package com.nfu.pettravel.ai;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Component
public class AiMetrics {
    private final MeterRegistry registry;

    public AiMetrics(ObjectProvider<MeterRegistry> registries) {
        this.registry = registries.getIfUnique(SimpleMeterRegistry::new);
    }

    public <T> T measure(String operation, String scope, Supplier<T> task) {
        long started = System.nanoTime();
        String outcome = "error";
        try {
            T result = task.get();
            outcome = "ok";
            return result;
        } finally {
            duration(operation, scope, outcome, started);
        }
    }

    public ChatResponse chat(String scope, Supplier<ChatResponse> call) {
        var response = measure("chat", scope, call);
        if (response != null && response.getMetadata() != null) {
            tokens(scope, response.getMetadata().getUsage());
        }
        return response;
    }

    public void tokens(String scope, Usage usage) {
        if (usage == null) return;
        tokens(scope, "input", usage.getPromptTokens());
        tokens(scope, "output", usage.getCompletionTokens());
        tokens(scope, "total", usage.getTotalTokens());
    }

    private void tokens(String scope, String kind, Integer count) {
        if (count != null && count > 0) {
            registry.counter("pettravel.ai.tokens", "scope", scope, "kind", kind).increment(count);
        }
    }

    public void duration(String operation, String scope, String outcome, long started) {
        registry.timer("pettravel.ai." + operation, "scope", scope, "outcome", outcome)
                .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
    }

    public void result(String scope, String outcome) {
        registry.counter("pettravel.ai.result", "scope", scope, "outcome", outcome).increment();
    }

    public void retrievalResults(int count) {
        registry.summary("pettravel.ai.retrieval.results").record(count);
    }

    public MeterRegistry registry() {
        return registry;
    }
}
