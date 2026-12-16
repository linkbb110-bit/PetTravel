package com.nfu.pettravel.member;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

@Component
class LocalMemberFileStore implements MemberFileStore {
    private final Path directory;

    LocalMemberFileStore(@Value("${pettravel.members.files:.local/member-files}") String directory) {
        this.directory = Path.of(directory).toAbsolutePath().normalize();
    }

    @Override
    public void write(UUID key, byte[] content) throws IOException {
        Files.createDirectories(directory);
        Files.write(path(key), content, StandardOpenOption.CREATE_NEW);
    }

    @Override
    public byte[] read(UUID key, int expected) throws IOException {
        try (var stream = Files.newInputStream(path(key), LinkOption.NOFOLLOW_LINKS)) {
            byte[] content = stream.readNBytes(expected + 1);
            if (content.length != expected) {
                throw new IOException("本地资质文件长度不符");
            }
            return content;
        }
    }

    private Path path(UUID key) {
        return directory.resolve(key + ".asset");
    }
}
