package com.nfu.pettravel.ai.knowledge.managed;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ManagedRankingTest {
    @Test
    void reciprocalRankFusionUsesPositionsAndDeduplicates() {
        var both = UUID.fromString("00000000-0000-0000-0000-000000000001");
        var vectorOnly = UUID.randomUUID();
        var keywordOnly = UUID.randomUUID();
        var fused = ManagedRetrieval.fuse(List.of(vectorOnly, both, both), List.of(keywordOnly, both));
        assertThat(fused).hasSize(3);
        assertThat(fused.get(0).id()).isEqualTo(both);
        assertThat(fused.get(0).vectorRank()).isEqualTo(2);
        assertThat(fused.get(0).keywordRank()).isEqualTo(2);
        assertThat(fused.get(0).score()).isEqualTo(2.0 / 62);
    }

    @Test
    void hanBigramsAndNormalizedLatinKeepQueryTermsUseful() {
        assertThat(ManagedEmbedding.terms("饮水装备 ＰＥＴ-Travel"))
                .containsExactly("饮水", "水装", "装备", "pet", "travel");
    }
}
