package com.nfu.pettravel.ai.knowledge.managed;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** Collection 身份包含 Embedding 来源与版本、向量维度、分块算法及距离度量。 */
record VectorProfile(String embeddingIdentity, int dimensions, String chunkVersion) {
    VectorProfile {
        Objects.requireNonNull(embeddingIdentity);
        Objects.requireNonNull(chunkVersion);
        if (embeddingIdentity.isBlank() || chunkVersion.isBlank() || dimensions < 1 || dimensions > 4096) {
            throw new IllegalArgumentException("Invalid vector identity");
        }
    }

    String collection() {
        return "pettravel_kb_" + sha256((embeddingIdentity.length() + ":" + embeddingIdentity + ":" + dimensions
                + ":" + chunkVersion + ":cosine").getBytes(StandardCharsets.UTF_8));
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
