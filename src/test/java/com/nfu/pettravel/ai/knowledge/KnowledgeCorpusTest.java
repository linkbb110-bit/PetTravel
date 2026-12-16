package com.nfu.pettravel.ai.knowledge;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeCorpusTest {
    @Test
    void unicodeAtATokenBoundaryAndShortTailRemainVerbatim() {
        var corpus = new KnowledgeCorpus(new KnowledgeProperties(false, "", "", 1536, 0.65, "/v1/embeddings"),
                new PathMatchingResourcePatternResolver());
        String text = "𠀀".repeat(120) + "尾";
        var document = new KnowledgeCorpus.Entry("unicode", "测试", "测试资料", "https://example.test/reference",
                "1", "2026-11-24", text);
        var chunks = corpus.split(java.util.List.of(document));
        assertThat(chunks.stream().map(org.springframework.ai.document.Document::getText)
                .collect(java.util.stream.Collectors.joining())).isEqualTo(text);
    }

    @Test
    void packagedCorpusContainsReviewedSourcesAndChunkMetadata() throws Exception {
        var corpus = new KnowledgeCorpus(new KnowledgeProperties(false, "", "", 1536, 0.65, "/v1/embeddings"),
                new PathMatchingResourcePatternResolver());
        var entries = corpus.read();
        assertThat(entries).extracting(KnowledgeCorpus.Entry::id)
                .containsExactly("pet-identification", "road-trip-safety", "travel-kit");
        assertThat(entries).allSatisfy(entry -> {
            assertThat(entry.sourceUrl()).isEqualTo("https://www.aspca.org/pet-care/general-pet-care/travel-safety-tips");
            assertThat(entry.updatedAt()).isEqualTo("2026-11-24");
        });
        var chunks = corpus.split(entries);
        assertThat(chunks).isNotEmpty().allSatisfy(chunk -> {
            assertThat(chunk.getMetadata()).containsKeys("documentId", "version", "sourceUrl", "chunkNumber");
            assertThat(chunk.getText()).isNotBlank();
        });
        assertThat(corpus.split(entries)).extracting(org.springframework.ai.document.Document::getId)
                .containsExactlyElementsOf(chunks.stream().map(org.springframework.ai.document.Document::getId).toList());
    }
}
