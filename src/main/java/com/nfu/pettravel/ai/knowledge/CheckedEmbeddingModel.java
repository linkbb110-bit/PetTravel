package com.nfu.pettravel.ai.knowledge;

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
    private Map<String, float[]> importVectors = Map.of();

    CheckedEmbeddingModel(EmbeddingModel delegate, int dimensions) {
        this.delegate = delegate;
        this.dimensions = dimensions;
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        var response = delegate.call(request);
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

    // SimpleVectorStore calls embed(Document) per chunk. Supply each vector from the bounded batch.
    void importDocuments(List<Document> chunks, java.util.function.Consumer<List<Document>> add) {
        try {
            var pending = new HashMap<String, float[]>();
            for (int offset = 0; offset < chunks.size(); offset += 16) {
                var batch = chunks.subList(offset, Math.min(offset + 16, chunks.size()));
                var vectors = embed(batch.stream().map(Document::getText).toList());
                for (int i = 0; i < batch.size(); i++) pending.put(batch.get(i).getId(), vectors.get(i));
            }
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
