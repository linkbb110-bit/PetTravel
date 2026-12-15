package com.nfu.pettravel.ai.knowledge.managed;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.nio.file.Path;

@ConfigurationProperties("pettravel.ai.knowledge.managed")
record ManagedKnowledgeProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("http://127.0.0.1:16334") URI qdrantUrl,
        @DefaultValue(".local/knowledge-files") Path directory,
        @DefaultValue("true") boolean deterministic,
        @DefaultValue("") String embeddingRevision,
        @DefaultValue("192") int deterministicDimensions,
        @DefaultValue("4") int topK,
        @DefaultValue("0.45") double similarityThreshold) {
    ManagedKnowledgeProperties {
        if (deterministicDimensions < 32 || deterministicDimensions > 1024 || topK < 1 || topK > 12
                || !Double.isFinite(similarityThreshold) || similarityThreshold < 0 || similarityThreshold > 1) {
            throw new IllegalArgumentException("Invalid managed knowledge settings");
        }
    }
}
