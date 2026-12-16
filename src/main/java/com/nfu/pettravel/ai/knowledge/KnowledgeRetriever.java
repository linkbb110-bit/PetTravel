package com.nfu.pettravel.ai.knowledge;

import org.springframework.ai.document.Document;

import java.io.IOException;
import java.util.List;

/** Supplies a bounded set of evidence for this question. */
public interface KnowledgeRetriever {
    List<Document> retrieve(String question) throws IOException, InterruptedException;

    default boolean stillVisible(List<String> ids) {
        return true;
    }
}
