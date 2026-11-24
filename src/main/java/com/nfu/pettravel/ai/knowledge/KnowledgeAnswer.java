package com.nfu.pettravel.ai.knowledge;

import java.util.List;

public record KnowledgeAnswer(Mode mode, String answer, List<Source> sources) {
    public enum Mode { ANSWERED, INSUFFICIENT_KNOWLEDGE, NOT_CONFIGURED, TIMEOUT, UNAVAILABLE, INVALID_RESPONSE }

    public record Source(String documentId, String chunkId, int chunkNumber, String title, String source,
                         String sourceUrl, String version, String updatedAt) { }
}
