package com.nfu.pettravel.ai.knowledge;

import com.nfu.pettravel.ai.AiMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

final class InMemoryKnowledgeRetriever implements KnowledgeRetriever {
    private static final Logger LOG = LoggerFactory.getLogger(InMemoryKnowledgeRetriever.class);
    private static final String CHUNK_FORMAT = "pettravel-004-split-v1";

    private final KnowledgeCorpus corpus;
    private final CheckedEmbeddingModel model;
    private final KnowledgeProperties properties;
    private final String embeddingIdentity;
    private final KnowledgeIndexFile cache;
    private final AiMetrics metrics;
    private final ReentrantLock reload = new ReentrantLock();
    private Snapshot snapshot;
    private Build build;
    private Thread warmup;
    private volatile boolean closed;

    InMemoryKnowledgeRetriever(KnowledgeCorpus corpus, EmbeddingModel model, KnowledgeProperties properties) {
        this(corpus, model, properties, properties.embeddingModel(), null);
    }

    InMemoryKnowledgeRetriever(KnowledgeCorpus corpus, EmbeddingModel model, KnowledgeProperties properties,
                               String embeddingIdentity, AiMetrics metrics) {
        this.corpus = corpus;
        this.model = new CheckedEmbeddingModel(model, properties.dimensions(), metrics);
        this.properties = properties;
        this.embeddingIdentity = embeddingIdentity;
        this.metrics = metrics;
        this.cache = embeddingIdentity == null || properties.indexFile().isBlank()
                ? null : new KnowledgeIndexFile(Path.of(properties.indexFile()));
    }

    @Override
    public List<Document> retrieve(String question) throws IOException, InterruptedException {
        VectorStore index = refresh();
        checkInterrupted();
        var search = SearchRequest.builder().query(question).topK(4)
                .similarityThreshold(properties.similarityThreshold()).build();
        List<Document> result = index == null ? List.of()
                : metrics == null ? index.similaritySearch(search)
                : metrics.measure("retrieval", "knowledge", () -> index.similaritySearch(search));
        if (metrics != null) metrics.retrievalResults(result.size());
        return result;
    }

    synchronized void warmup() {
        if (closed || warmup != null || !properties.warmup()) return;
        warmup = new Thread(() -> {
            try {
                refresh();
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException failed) {
                LOG.warn("Knowledge index warmup did not complete");
            }
        }, "pettravel-knowledge-warmup");
        warmup.setDaemon(true);
        warmup.start();
    }

    synchronized void close() {
        closed = true;
        if (warmup != null) warmup.interrupt();
    }

    private VectorStore refresh() throws IOException, InterruptedException {
        reload.lockInterruptibly();
        try {
            checkInterrupted();
            var entries = corpus.read();
            byte[] manifest = KnowledgeCorpus.JSON.writeValueAsBytes(List.of(CHUNK_FORMAT,
                    embeddingIdentity == null ? "process-local" : embeddingIdentity, properties.dimensions(), entries));
            String fingerprint = HexFormat.of().formatHex(KnowledgeIndexFile.sha256(manifest));
            if (snapshot != null && fingerprint.equals(snapshot.fingerprint())) {
                build = null;
                return snapshot.index();
            }
            return rebuild(entries, fingerprint);
        } finally {
            reload.unlock();
        }
    }

    private VectorStore rebuild(List<KnowledgeCorpus.Entry> entries, String fingerprint) throws InterruptedException {
        long started = System.nanoTime();
        int embeddingCalls = 0;
        String outcome = "error";
        try {
            if (build == null || !fingerprint.equals(build.fingerprint())) {
                build = new Build(fingerprint, corpus.split(entries), new ArrayList<>());
            }
            List<Document> chunks = build.chunks();
            boolean restored = false;
            if (cache != null && build.vectors().isEmpty() && !chunks.isEmpty()) {
                var saved = cache.read(fingerprint, chunks.size(), properties.dimensions());
                saved.ifPresent(build.vectors()::addAll);
                restored = saved.isPresent();
            }
            while (build.vectors().size() < chunks.size()) {
                checkInterrupted();
                int offset = build.vectors().size();
                embeddingCalls++;
                // 供应商的单请求条数限制各不相同，失败续建继续从已校验向量的条数开始。
                int end = Math.min(offset + properties.embeddingBatchSize(), chunks.size());
                build.vectors().addAll(model.encodeBatch(chunks.subList(offset, end)));
            }
            checkInterrupted();
            VectorStore next = null;
            if (!chunks.isEmpty()) {
                next = SimpleVectorStore.builder(model).build();
                model.importDocuments(chunks, build.vectors(), next::add);
            }
            checkInterrupted();
            if (cache != null && !restored) {
                try {
                    cache.write(fingerprint, build.vectors(), properties.dimensions());
                } catch (IOException failed) {
                    LOG.warn("Knowledge index cache write failed");
                }
            }
            checkInterrupted();
            snapshot = new Snapshot(fingerprint, next);
            build = null;
            outcome = restored ? "restored" : "built";
            return next;
        } finally {
            if (metrics != null) metrics.duration("index", "knowledge", outcome, started);
            LOG.info("Knowledge index outcome={} elapsedMs={} embeddingCalls={}", outcome,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), embeddingCalls);
        }
    }

    private void checkInterrupted() throws InterruptedException {
        if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private record Snapshot(String fingerprint, VectorStore index) { }
    private record Build(String fingerprint, List<Document> chunks, List<float[]> vectors) { }
}
