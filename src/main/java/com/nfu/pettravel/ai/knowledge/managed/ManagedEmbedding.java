package com.nfu.pettravel.ai.knowledge.managed;

import org.springframework.ai.embedding.EmbeddingModel;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Pattern;

record ManagedEmbedding(VectorProfile profile, Function<List<String>, List<float[]>> encoder) {
    static final String CHUNK_VERSION = "tokens100-exact-v1";
    private static final Pattern WORDS = Pattern.compile("\\p{IsHan}+|[\\p{L}\\p{Nd}]+");

    List<float[]> encode(List<String> text) {
        List<float[]> vectors = encoder.apply(text);
        if (vectors == null || vectors.size() != text.size()) {
            throw new IllegalStateException("Embedding count mismatch");
        }
        vectors.forEach(vector -> QdrantKnowledgeStore.validate(profile, vector));
        return vectors;
    }

    static ManagedEmbedding deterministic(int dimensions) {
        return new ManagedEmbedding(new VectorProfile("local-fixture:chinese-hash-v1", dimensions, CHUNK_VERSION),
                batch -> batch.stream().map(text -> vector(text, dimensions)).toList());
    }

    static ManagedEmbedding configured(String identity, int dimensions, EmbeddingModel model) {
        return new ManagedEmbedding(new VectorProfile(identity, dimensions, CHUNK_VERSION),
                text -> {
                    if (model == null) throw new IllegalStateException("No embedding service");
                    return model.embed(text);
                });
    }

    static List<String> terms(String value) {
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        var matcher = WORDS.matcher(normalized);
        List<String> terms = new ArrayList<>();
        while (matcher.find()) {
            String word = matcher.group();
            if (Character.UnicodeScript.of(word.codePointAt(0)) == Character.UnicodeScript.HAN) {
                int[] points = word.codePoints().toArray();
                if (points.length == 1) terms.add(word);
                for (int index = 1; index < points.length; index++) terms.add(new String(points, index - 1, 2));
            } else {
                terms.add(word);
            }
        }
        return terms;
    }

    private static float[] vector(String text, int dimensions) {
        var vector = new float[dimensions];
        List<String> terms = terms(text);
        if (terms.isEmpty()) terms = List.of(text.strip());
        for (String term : terms) vector[Math.floorMod(term.hashCode(), dimensions)]++;
        return vector;
    }
}
