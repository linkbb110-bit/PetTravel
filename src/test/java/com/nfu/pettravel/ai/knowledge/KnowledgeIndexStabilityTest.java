package com.nfu.pettravel.ai.knowledge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.*;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class KnowledgeIndexStabilityTest {
    @TempDir Path directory;

    @Test
    void configuredProviderBatchLimitIsAppliedToIndexRequests() throws Exception {
        var corpus = corpus();
        when(corpus.split(corpus.read())).thenReturn(IntStream.range(0, 21)
                .mapToObj(i -> new Document("装备分块" + i)).toList());
        var provider = mock(EmbeddingModel.class);
        var sizes = new java.util.ArrayList<Integer>();
        when(provider.call(any(EmbeddingRequest.class))).thenAnswer(invocation -> {
            EmbeddingRequest request = invocation.getArgument(0);
            int size = request.getInstructions().size();
            if (size > 10) {
                throw new IllegalArgumentException("Provider accepts at most 10 inputs");
            }
            sizes.add(size);
            return vectors(request);
        });
        var settings = new Binder(new MapConfigurationPropertySource(java.util.Map.of(
                "pettravel.ai.knowledge.embedding-batch-size", 10,
                "pettravel.ai.knowledge.dimensions", 3)))
                .bind("pettravel.ai.knowledge", Bindable.of(KnowledgeProperties.class)).get();

        assertThat(new InMemoryKnowledgeRetriever(corpus, provider, settings).retrieve("装备")).hasSize(4);
        assertThat(sizes).containsExactly(10, 10, 1, 1);
    }

    @Test
    void failedSecondBatchResumesWithoutReembeddingFirstBatch() throws Exception {
        var corpus = mock(KnowledgeCorpus.class);
        var entries = List.of(new KnowledgeCorpus.Entry("kit", "装备", "测试", "https://example.test", "1", "2026-11-24", "整理装备"));
        when(corpus.read()).thenReturn(entries);
        when(corpus.split(entries)).thenReturn(IntStream.range(0, 20)
                .mapToObj(i -> new Document("装备分块" + i)).toList());
        var provider = mock(EmbeddingModel.class);
        var firstBatchCalls = new AtomicInteger();
        var secondBatchCalls = new AtomicInteger();
        when(provider.call(any(EmbeddingRequest.class))).thenAnswer(invocation -> {
            EmbeddingRequest request = invocation.getArgument(0);
            if (request.getInstructions().size() == 16) firstBatchCalls.incrementAndGet();
            if (request.getInstructions().size() == 4 && secondBatchCalls.incrementAndGet() == 1) {
                throw new IllegalStateException("temporary fixture failure");
            }
            return vectors(request);
        });

        var index = new InMemoryKnowledgeRetriever(corpus, provider, properties());
        assertThatThrownBy(() -> index.retrieve("装备")).isInstanceOf(IllegalStateException.class);
        assertThat(index.retrieve("装备")).hasSize(4);
        assertThat(firstBatchCalls.get()).isEqualTo(1);
        assertThat(secondBatchCalls.get()).isEqualTo(2);
    }

    @Test
    void restoresOnlyCompleteMatchingSnapshotsAndRebuildsAfterCorruptionOrModelChange() throws Exception {
        var corpus = corpus();
        var provider = provider();
        var cachePath = directory.resolve("index.bin");
        var settings = new KnowledgeProperties(true, "", "mock-v1", 3, 0.65, "/v1/embeddings",
                "", cachePath.toString(), false);
        assertThat(new InMemoryKnowledgeRetriever(corpus, provider, settings, "service/a", null).retrieve("装备"))
                .extracting(Document::getId).containsExactly("kit:1:1");
        assertThat(Files.size(cachePath)).isPositive();
        clearInvocations(provider);

        var restarted = new InMemoryKnowledgeRetriever(corpus, provider, settings, "service/a", null);
        assertThat(restarted.retrieve("装备")).hasSize(1);
        verify(provider, never()).call(argThat(request -> request != null && request.getInstructions().contains("装备资料")));
        verify(provider).call(argThat(request -> request != null && request.getInstructions().equals(List.of("装备"))));

        clearInvocations(provider);
        assertThat(new InMemoryKnowledgeRetriever(corpus, provider, settings, "service/b", null).retrieve("装备")).hasSize(1);
        verify(provider).call(argThat(request -> request != null && request.getInstructions().contains("装备资料")));

        byte[] corrupt = Files.readAllBytes(cachePath);
        corrupt[corrupt.length - 1] ^= 1;
        Files.write(cachePath, corrupt);
        clearInvocations(provider);
        assertThat(new InMemoryKnowledgeRetriever(corpus, provider, settings, "service/b", null).retrieve("装备")).hasSize(1);
        verify(provider).call(argThat(request -> request != null && request.getInstructions().contains("装备资料")));
    }

    @Test
    void aDifferentDocumentVersionOrContentCannotRestoreThePreviousVectors() throws Exception {
        var corpus = corpus();
        var provider = provider();
        var settings = new KnowledgeProperties(true, "", "mock-v1", 3, 0.65, "/v1/embeddings",
                "", directory.resolve("index.bin").toString(), false);
        new InMemoryKnowledgeRetriever(corpus, provider, settings).retrieve("装备");
        var revised = List.of(new KnowledgeCorpus.Entry("kit", "装备", "测试",
                "https://example.test", "2", "2026-11-24", "更新装备资料"));
        when(corpus.read()).thenReturn(revised);
        when(corpus.split(revised)).thenReturn(List.of(new Document("kit:2:1", "更新装备资料", java.util.Map.of())));
        assertThat(new InMemoryKnowledgeRetriever(corpus, provider, settings).retrieve("装备"))
                .extracting(Document::getId).containsExactly("kit:2:1");
        verify(provider).call(argThat(request -> request != null && request.getInstructions().contains("更新装备资料")));
    }

    @Test
    void optionalCacheCannotOverwriteAnExistingCorpusOrUnrelatedFile() throws Exception {
        var corpus = corpus();
        var provider = provider();
        for (String name : List.of("published.md", "unrelated.bin")) {
            Path occupied = directory.resolve(name);
            Files.writeString(occupied, "已有数据");
            byte[] original = Files.readAllBytes(occupied);
            var settings = new KnowledgeProperties(true, "", "mock-v1", 3, 0.65, "/v1/embeddings",
                    "", occupied.toString(), false);
            assertThat(new InMemoryKnowledgeRetriever(corpus, provider, settings).retrieve("装备")).hasSize(1);
            assertThat(Files.readAllBytes(occupied)).isEqualTo(original);
        }
    }

    @Test
    void concurrentlyWaitingQueriesShareOneDocumentBuild() throws Exception {
        var corpus = corpus();
        var provider = provider();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            EmbeddingRequest request = invocation.getArgument(0);
            if (request.getInstructions().contains("装备资料")) {
                entered.countDown();
                assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
            }
            return vectors(request);
        }).when(provider).call(any(EmbeddingRequest.class));
        var index = new InMemoryKnowledgeRetriever(corpus, provider, properties());
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> index.retrieve("装备"));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var second = pool.submit(() -> index.retrieve("买什么"));
            release.countDown();
            assertThat(first.get(3, TimeUnit.SECONDS)).hasSize(1);
            assertThat(second.get(3, TimeUnit.SECONDS)).hasSize(1);
            verify(provider).call(argThat(request -> request != null && request.getInstructions().contains("装备资料")));
            verify(provider, times(3)).call(any(EmbeddingRequest.class));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void warmupBuildsOnSeparateThreadWithoutQueryEmbedding() throws Exception {
        var corpus = corpus();
        var provider = provider();
        var called = new CountDownLatch(1);
        doAnswer(invocation -> {
            EmbeddingRequest request = invocation.getArgument(0);
            assertThat(Thread.currentThread().getName()).isEqualTo("pettravel-knowledge-warmup");
            assertThat(request.getInstructions()).containsExactly("装备资料");
            called.countDown();
            return vectors(request);
        }).when(provider).call(any(EmbeddingRequest.class));
        var settings = new KnowledgeProperties(true, "", "mock-v1", 3, 0.65, "/v1/embeddings", "", "", true);
        var index = new InMemoryKnowledgeRetriever(corpus, provider, settings);
        try {
            index.warmup();
            assertThat(called.await(3, TimeUnit.SECONDS)).isTrue();
            verify(provider).call(any(EmbeddingRequest.class));
        } finally { index.close(); }
    }

    @Test
    void warmupStopsAfterCloseEvenIfTheProviderConsumesTheInterrupt() throws Exception {
        var corpus = corpus();
        var entries = corpus.read();
        when(corpus.split(entries)).thenReturn(IntStream.range(0, 20)
                .mapToObj(i -> new Document("装备分块" + i)).toList());
        var provider = provider();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = new java.util.concurrent.atomic.AtomicReference<Thread>();
        doAnswer(invocation -> {
            EmbeddingRequest request = invocation.getArgument(0);
            if (request.getInstructions().size() == 16) {
                worker.set(Thread.currentThread());
                started.countDown();
                while (release.getCount() != 0) {
                    try {
                        release.await();
                    } catch (InterruptedException ignored) {
                        // Simulate a provider that clears interruption before returning.
                    }
                }
            }
            return vectors(request);
        }).when(provider).call(any(EmbeddingRequest.class));
        var index = new InMemoryKnowledgeRetriever(corpus, provider,
                new KnowledgeProperties(true, "", "mock-v1", 3, 0.65, "/v1/embeddings", "", "", true));
        try {
            index.warmup();
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            index.close();
            release.countDown();
            worker.get().join(3_000);
            assertThat(worker.get().isAlive()).isFalse();
            verify(provider).call(any(EmbeddingRequest.class));
        } finally {
            release.countDown();
            index.close();
        }
    }

    private static KnowledgeCorpus corpus() throws Exception {
        var corpus = mock(KnowledgeCorpus.class);
        var entries = List.of(new KnowledgeCorpus.Entry("kit", "装备", "测试", "https://example.test", "1", "2026-11-24", "装备资料"));
        when(corpus.read()).thenReturn(entries);
        when(corpus.split(entries)).thenReturn(List.of(new Document("kit:1:1", "装备资料", java.util.Map.of())));
        return corpus;
    }

    private static EmbeddingModel provider() {
        var provider = mock(EmbeddingModel.class);
        when(provider.call(any(EmbeddingRequest.class))).thenAnswer(call -> vectors(call.getArgument(0)));
        return provider;
    }

    static KnowledgeProperties properties() {
        return new KnowledgeProperties(true, "", "mock-v1", 3, 0.65, "/v1/embeddings");
    }

    static EmbeddingResponse vectors(EmbeddingRequest request) {
        return new EmbeddingResponse(IntStream.range(0, request.getInstructions().size())
                .mapToObj(i -> new Embedding(new float[]{1, 0, 0}, i)).toList());
    }
}
