package com.nfu.pettravel.ai.knowledge;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

@Component
public final class KnowledgeCorpus {
    private static final int MAX_FILES = 24;
    private static final int MAX_BYTES = 16_384;
    private static final int MAX_CHUNKS = 120;
    private static final int MAX_PASSAGE_CHARS = 600;
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final KnowledgeProperties properties;
    private final ResourcePatternResolver resources;
    private final TokenTextSplitter splitter = TokenTextSplitter.builder()
            .withChunkSize(100)
            .withMinChunkSizeChars(35)
            .withMinChunkLengthToEmbed(0)
            .withMaxNumChunks(MAX_CHUNKS)
            .withPunctuationMarks(List.of('。', '！', '？', '.', '!', '?', '\n'))
            .build();

    KnowledgeCorpus(KnowledgeProperties properties, ResourcePatternResolver resources) {
        this.properties = properties;
        this.resources = resources;
    }

    List<Entry> read() throws IOException {
        var entries = new TreeMap<String, Entry>();
        if (properties.directory().isBlank()) {
            var packaged = resources.getResources("classpath*:knowledge/pet-travel/*");
            if (packaged.length > MAX_FILES) throw invalidCorpus();
            for (Resource resource : packaged) {
                if (isDocument(resource.getFilename())) {
                    try (InputStream input = resource.getInputStream()) {
                        add(entries, parse(input));
                    }
                }
            }
        } else {
            Path directory = Path.of(properties.directory());
            try (var files = Files.list(directory)) {
                var documents = files.filter(file -> isDocument(file.getFileName().toString()))
                        .limit(MAX_FILES + 1L).toList();
                if (documents.size() > MAX_FILES) throw invalidCorpus();
                for (Path file : documents) {
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw invalidCorpus();
                    try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                        add(entries, parse(input));
                    }
                }
            }
        }
        var seenContent = new HashSet<String>();
        return entries.values().stream().filter(entry -> seenContent.add(entry.body())).toList();
    }

    List<Document> split(List<Entry> entries) {
        List<Document> chunks = new ArrayList<>();
        for (Entry entry : entries) {
            var unique = new HashSet<String>();
            int number = 0;
            for (String text : splitBody(entry.body())) {
                if (text.isBlank() || !unique.add(text)) continue;
                if (text.length() > MAX_PASSAGE_CHARS || chunks.size() >= MAX_CHUNKS) throw invalidCorpus();
                int ordinal = ++number;
                String id = entry.id() + ":" + entry.version() + ":" + ordinal;
                chunks.add(new Document(id, text, Map.of(
                        "documentId", entry.id(), "title", entry.title(), "source", entry.source(),
                        "sourceUrl", entry.sourceUrl(), "version", entry.version(), "updatedAt", entry.updatedAt(),
                        "chunkNumber", ordinal)));
            }
        }
        return List.copyOf(chunks);
    }

    public List<String> splitBody(String body) {
        var passages = splitter.split(List.of(new Document(body))).stream()
                .map(document -> document.getText().strip()).filter(text -> !text.isBlank()).toList();
        if (preservesBody(body, passages)) return passages;

        // A token boundary may split the UTF-8 bytes of a character. Use original code points in that case.
        List<String> exact = new ArrayList<>();
        int start = 0;
        while (start < body.length()) {
            int length = Math.min(240, body.codePointCount(start, body.length()));
            int end = body.offsetByCodePoints(start, length);
            String original = body.substring(start, end).strip();
            if (!original.isBlank()) exact.add(original);
            start = end;
        }
        return exact;
    }

    private boolean preservesBody(String body, List<String> passages) {
        int offset = 0;
        for (String text : passages) {
            int start = body.indexOf(text, offset);
            if (text.length() > MAX_PASSAGE_CHARS || start < 0 || !body.substring(offset, start).isBlank()) {
                return false;
            }
            offset = start + text.length();
        }
        return body.substring(offset).isBlank();
    }

    private static void add(Map<String, Entry> entries, Entry entry) {
        Entry existing = entries.putIfAbsent(entry.id(), entry);
        if (existing != null && !existing.equals(entry)) throw invalidCorpus();
    }

    private static Entry parse(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw invalidCorpus();
        String raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        if (raw.startsWith("\uFEFF")) raw = raw.substring(1);
        raw = raw.replace("\r\n", "\n").replace('\r', '\n');
        int delimiter = raw.indexOf("\n---\n", 4);
        if (!raw.startsWith("---\n") || delimiter < 0 || delimiter > 2048) throw invalidCorpus();
        var meta = JSON.readTree(raw.substring(4, delimiter));
        if (!meta.isObject() || meta.size() != 6) throw invalidCorpus();

        String id = field(meta, "id", 64);
        String version = field(meta, "version", 24);
        if (!id.matches("[a-z0-9][a-z0-9-]*") || !version.matches("[a-zA-Z0-9][a-zA-Z0-9._-]*")) {
            throw invalidCorpus();
        }
        String sourceUrl = field(meta, "sourceUrl", 400);
        URI uri = URI.create(sourceUrl);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) throw invalidCorpus();
        String updatedAt = LocalDate.parse(field(meta, "updatedAt", 10)).toString();
        String body = raw.substring(delimiter + 5).lines().map(String::stripTrailing)
                .collect(java.util.stream.Collectors.joining("\n")).strip().replaceAll("\n{3,}", "\n\n");
        if (body.isBlank() || body.codePoints().anyMatch(KnowledgeCorpus::disallowedCharacter)) throw invalidCorpus();
        return new Entry(id, field(meta, "title", 120), field(meta, "source", 120), sourceUrl, version, updatedAt, body);
    }

    static boolean disallowedCharacter(int codePoint) {
        return (Character.isISOControl(codePoint) && codePoint != '\n' && codePoint != '\t')
                || Character.getType(codePoint) == Character.FORMAT || Character.getType(codePoint) == Character.SURROGATE;
    }

    private static String field(com.fasterxml.jackson.databind.JsonNode metadata, String key, int maxLength) {
        var node = metadata.path(key);
        String value = node.textValue();
        if (value == null || value.isBlank() || value.length() > maxLength
                || value.codePoints().anyMatch(cp -> Character.isISOControl(cp) || disallowedCharacter(cp))) {
            throw invalidCorpus();
        }
        return value;
    }

    private static boolean isDocument(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".md") || lower.endsWith(".txt");
    }

    private static IllegalArgumentException invalidCorpus() {
        return new IllegalArgumentException("Invalid knowledge corpus");
    }

    record Entry(String id, String title, String source, String sourceUrl, String version, String updatedAt, String body) { }
}
