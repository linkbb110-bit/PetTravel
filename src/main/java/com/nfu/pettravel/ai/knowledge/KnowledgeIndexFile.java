package com.nfu.pettravel.ai.knowledge;

import java.io.IOException;
import java.io.DataInputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Locale;

/** Stores only vectors. The corpus is the authority for all document text and source metadata. */
final class KnowledgeIndexFile {
    private static final int MAGIC = 0x50544931; // PTI1
    private static final int DIGEST_BYTES = 32;
    private static final int HEADER_BYTES = Integer.BYTES * 3 + DIGEST_BYTES;
    private final Path file;

    KnowledgeIndexFile(Path file) {
        this.file = file.toAbsolutePath().normalize();
    }

    Optional<List<float[]>> read(String fingerprint, int count, int dimensions) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        int expected = size(count, dimensions);
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(expected + 1);
            if (bytes.length != expected) return Optional.empty();
            int payloadLength = expected - DIGEST_BYTES;
            byte[] checksum = sha256(Arrays.copyOf(bytes, payloadLength));
            if (!MessageDigest.isEqual(checksum, Arrays.copyOfRange(bytes, payloadLength, expected))) return Optional.empty();

            var buffer = ByteBuffer.wrap(bytes);
            if (buffer.getInt() != MAGIC || buffer.getInt() != count || buffer.getInt() != dimensions) return Optional.empty();
            byte[] identity = new byte[DIGEST_BYTES];
            buffer.get(identity);
            if (!MessageDigest.isEqual(identity, HexFormat.of().parseHex(fingerprint))) return Optional.empty();
            var vectors = new ArrayList<float[]>(count);
            for (int i = 0; i < count; i++) {
                var vector = new float[dimensions];
                double norm = 0;
                for (int j = 0; j < dimensions; j++) {
                    float value = buffer.getFloat();
                    if (!Float.isFinite(value)) return Optional.empty();
                    vector[j] = value;
                    norm += (double) value * value;
                }
                if (Math.abs(norm - 1) > 0.001) return Optional.empty();
                vectors.add(vector);
            }
            return Optional.of(vectors);
        } catch (IOException invalidOrMissing) {
            return Optional.empty();
        }
    }

    void write(String fingerprint, List<float[]> vectors, int dimensions) throws IOException {
        checkWritableTarget();
        var buffer = ByteBuffer.allocate(size(vectors.size(), dimensions));
        buffer.putInt(MAGIC).putInt(vectors.size()).putInt(dimensions).put(HexFormat.of().parseHex(fingerprint));
        for (float[] vector : vectors) {
            for (float value : vector) buffer.putFloat(value);
        }
        buffer.put(sha256(Arrays.copyOf(buffer.array(), buffer.position())));
        Path temporary = Files.createTempFile(file.getParent(), ".pettravel-index-", ".tmp");
        try {
            Files.write(temporary, buffer.array());
            checkWritableTarget();
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void checkWritableTarget() throws IOException {
        if (file.getParent() == null) throw new IOException("Missing index directory");
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".md") || name.endsWith(".txt")) throw new IOException("Index target is a document path");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Index target is not a regular file");
        try (var input = new DataInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS))) {
            if (input.readInt() != MAGIC) throw new IOException("Existing file is not a PetTravel index");
        }
    }

    private static int size(int count, int dimensions) {
        return HEADER_BYTES + count * dimensions * Float.BYTES + DIGEST_BYTES;
    }

    static byte[] sha256(byte[] content) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(content);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }
}
