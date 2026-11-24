package com.nfu.pettravel.ai.knowledge;

import org.springframework.ai.document.Document;

import java.io.IOException;
import java.util.List;

/** Supplies a bounded set of evidence for this question. */
interface KnowledgeRetriever {
    List<Document> retrieve(String question) throws IOException, InterruptedException;
}
