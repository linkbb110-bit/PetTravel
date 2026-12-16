package com.nfu.pettravel.ai.knowledge;

import com.nfu.pettravel.ai.AiMetrics;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class CheckedEmbeddingModel implements EmbeddingModel {
    private final EmbeddingModel delegate;
    private final int dimensions;
    private final AiMetrics metrics;
    private Map<String, float[]> importVectors = Map.of();

    CheckedEmbeddingModel(EmbeddingModel delegate, int dimensions) {
        this(delegate, dimensions, null);
    }

    CheckedEmbeddingModel(EmbeddingModel delegate, int dimensions, AiMetrics metrics) {
        this.delegate = delegate;
        this.dimensions = dimensions;
        this.metrics = metrics;
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        return call(request, "query");
    }

    private EmbeddingResponse call(EmbeddingRequest request, String scope) {
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        if (metrics == null) return checkedResponse(request, delegate.call(request));
        return metrics.measure("embedding", scope, () -> {
            var response = delegate.call(request);
            var checked = checkedResponse(request, response);
            if (response.getMetadata() != null) metrics.tokens("embedding-" + scope, response.getMetadata().getUsage());
            return checked;
        });
    }

    private EmbeddingResponse checkedResponse(EmbeddingRequest request, EmbeddingResponse response) {
        int size = request.getInstructions().size();
        if (response == null || response.getResults().size() != size) throw invalidEmbedding();
        var ordered = new Embedding[size];
        for (Embedding item : response.getResults()) {
            int index = item.getIndex();
            if (index < 0 || index >= size || ordered[index] != null) throw invalidEmbedding();
            ordered[index] = new Embedding(normalize(item.getOutput()), index);
        }
        return new EmbeddingResponse(Arrays.asList(ordered));
    }

    @Override
    public float[] embed(Document document) {
        float[] vector = importVectors.get(document.getId());
        if (vector == null) throw invalidEmbedding();
        return vector;
    }

    List<float[]> encodeBatch(List<Document> chunks) {
        var inputs = chunks.stream().map(Document::getText).toList();
        return call(new EmbeddingRequest(inputs, org.springframework.ai.embedding.EmbeddingOptions.builder().build()), "index")
                .getResults().stream().map(Embedding::getOutput).toList();
    }

    // SimpleVectorStore calls embed(Document) per chunk. Supply its already validated vector.
    void importDocuments(List<Document> chunks, List<float[]> vectors, java.util.function.Consumer<List<Document>> add) {
        try {
            var pending = new HashMap<String, float[]>();
            for (int i = 0; i < chunks.size(); i++) pending.put(chunks.get(i).getId(), vectors.get(i));
            importVectors = pending;
            add.accept(chunks);
        } finally {
            importVectors = Map.of();
        }
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    private float[] normalize(float[] vector) {
        if (vector == null || vector.length != dimensions) throw invalidEmbedding();
        double normSquared = 0;
        for (float value : vector) {
            if (!Float.isFinite(value)) throw invalidEmbedding();
            normSquared += (double) value * value;
        }
        if (normSquared == 0) throw invalidEmbedding();
        double norm = Math.sqrt(normSquared);
        var normalized = new float[dimensions];
        for (int i = 0; i < vector.length; i++) normalized[i] = (float) (vector[i] / norm);
        return normalized;
    }

    private static IllegalArgumentException invalidEmbedding() {
        return new IllegalArgumentException("Invalid knowledge embedding");
    }
}
