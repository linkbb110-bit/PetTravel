package com.nfu.pettravel.ai.knowledge;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.SimpleVectorStore;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

final class InMemoryKnowledgeRetriever implements KnowledgeRetriever {
    private final KnowledgeCorpus corpus;
    private final EmbeddingModel model;
    private final int dimensions;
    private final double threshold;
    private final ReentrantLock reload = new ReentrantLock();
    private Snapshot snapshot;

    InMemoryKnowledgeRetriever(KnowledgeCorpus corpus, EmbeddingModel model, KnowledgeProperties properties) {
        this.corpus = corpus;
        this.model = model;
        this.dimensions = properties.dimensions();
        this.threshold = properties.similarityThreshold();
    }

    @Override
    public List<Document> retrieve(String question) throws IOException, InterruptedException {
        VectorStore index = refresh();
        if (index == null) return List.of();
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        return index.similaritySearch(SearchRequest.builder().query(question).topK(4).similarityThreshold(threshold).build());
    }

    private VectorStore refresh() throws IOException, InterruptedException {
        reload.lockInterruptibly();
        try {
            List<KnowledgeCorpus.Entry> entries = corpus.read();
            if (snapshot != null && entries.equals(snapshot.entries())) return snapshot.index();
            List<Document> chunks = corpus.split(entries);
            VectorStore next = null;
            if (!chunks.isEmpty()) {
                var checked = new CheckedEmbeddingModel(model, dimensions);
                next = SimpleVectorStore.builder(checked).build();
                checked.importDocuments(chunks, next::add);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            snapshot = new Snapshot(entries, next);
            return next;
        } finally {
            reload.unlock();
        }
    }

    private record Snapshot(List<KnowledgeCorpus.Entry> entries, VectorStore index) { }
}
