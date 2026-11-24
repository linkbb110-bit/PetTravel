package com.nfu.pettravel.ai.knowledge;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("pettravel.ai.knowledge")
public record KnowledgeProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("") String directory,
        @DefaultValue("") String embeddingModel,
        @DefaultValue("1536") int dimensions,
        @DefaultValue("0.65") double similarityThreshold,
        @DefaultValue("/v1/embeddings") String embeddingsPath) {

    public KnowledgeProperties {
        if (dimensions < 1 || dimensions > 4096 || !Double.isFinite(similarityThreshold)
                || similarityThreshold <= 0.5 || similarityThreshold > 1) {
            throw new IllegalArgumentException("Invalid knowledge embedding settings");
        }
    }
}
