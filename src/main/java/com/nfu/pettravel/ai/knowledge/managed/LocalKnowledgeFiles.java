package com.nfu.pettravel.ai.knowledge.managed;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** 文件位置由服务端生成，元数据和上传名称不参与路径计算。 */
final class LocalKnowledgeFiles {
    private final Path root;

    LocalKnowledgeFiles(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    void put(UUID version, byte[] bytes) throws IOException {
        Files.createDirectories(root);
        if (Files.isSymbolicLink(root)) throw new IOException("Invalid storage root");
        Files.write(path(version), bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
    }

    byte[] read(UUID version) throws IOException {
        if (Files.isSymbolicLink(root)) throw new IOException("Invalid storage root");
        try (var stream = Files.newInputStream(path(version), LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = stream.readNBytes(KnowledgeFileParser.MAX_BYTES + 1);
            if (bytes.length > KnowledgeFileParser.MAX_BYTES) throw new IOException("Stored file exceeds limit");
            return bytes;
        }
    }

    boolean discard(UUID version) {
        try {
            if (Files.isSymbolicLink(root)) return false;
            Files.deleteIfExists(path(version));
            return true;
        } catch (IOException cleanupFailure) {
            // 清理失败不覆盖原始持久化异常。孤立文件可通过版本 ID 进行运维核对。
            return false;
        }
    }

    private Path path(UUID version) {
        return root.resolve(version.toString() + ".bin");
    }
}
