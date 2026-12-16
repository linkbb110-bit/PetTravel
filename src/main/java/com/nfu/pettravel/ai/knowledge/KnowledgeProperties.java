package com.nfu.pettravel.ai.knowledge;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties("pettravel.ai.knowledge")
public record KnowledgeProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("") String directory,
        @DefaultValue("") String embeddingModel,
        @DefaultValue("1536") int dimensions,
        @DefaultValue("0.65") double similarityThreshold,
        @DefaultValue("/v1/embeddings") String embeddingsPath,
        @DefaultValue("") String embeddingBaseUrl,
        @DefaultValue("") String indexFile,
        @DefaultValue("false") boolean warmup,
        @DefaultValue("16") int embeddingBatchSize) {

    @ConstructorBinding
    public KnowledgeProperties {
        if (dimensions < 1 || dimensions > 4096 || embeddingBatchSize < 1 || embeddingBatchSize > 16
                || !Double.isFinite(similarityThreshold)
                || similarityThreshold <= 0.5 || similarityThreshold > 1) {
            throw new IllegalArgumentException("Invalid knowledge embedding settings");
        }
        if (!embeddingsPath.startsWith("/") || embeddingsPath.startsWith("//") || embeddingsPath.contains("\\")
                || embeddingsPath.contains("?") || embeddingsPath.contains("#")) {
            throw new IllegalArgumentException("Embedding path must be relative to the configured service");
        }
    }

    public KnowledgeProperties(boolean enabled, String directory, String model, int dimensions, double threshold,
                               String path, String embeddingBaseUrl, String indexFile, boolean warmup) {
        this(enabled, directory, model, dimensions, threshold, path, embeddingBaseUrl, indexFile, warmup, 16);
    }

    public KnowledgeProperties(boolean enabled, String directory, String model, int dimensions, double threshold, String path) {
        this(enabled, directory, model, dimensions, threshold, path, "", "", false);
    }
}
