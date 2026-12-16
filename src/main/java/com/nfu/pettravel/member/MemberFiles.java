package com.nfu.pettravel.member;

import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.UUID;

/** 资质图片仅使用服务端生成的文件名，重新编码后存储，避免保留原始元数据。 */
@Service
class MemberFiles {
    private static final int MAX_LENGTH = 3 * 1024 * 1024;
    private static final long MAX_PIXELS = 4_000_000L;
    private final JdbcTemplate jdbc;
    private final MemberFileStore files;

    MemberFiles(JdbcTemplate jdbc, MemberFileStore files) {
        this.jdbc = jdbc;
        this.files = files;
    }

    UUID upload(long owner, MultipartFile incoming) {
        if (incoming.isEmpty() || incoming.getSize() > MAX_LENGTH) {
            throw new BusinessException(ErrorCode.FILE_INVALID);
        }
        Image normalized = normalize(incoming);
        UUID id = UUID.randomUUID();
        try {
            files.write(id, normalized.bytes());
        } catch (IOException failure) {
            throw new BusinessException(ErrorCode.UPLOAD_FAILED);
        }
        try {
            jdbc.update("""
                    INSERT INTO member_file(id,user_id,media_type,length_bytes,created_at)
                    VALUES (?,?,?,?,UTC_TIMESTAMP(6))
                    """, id.toString(), owner, normalized.type(), normalized.bytes().length);
        } catch (RuntimeException failure) {
            // JDBC 写入失败时保留待核查文件，避免提交结果未知时删掉已登记内容。
            throw new BusinessException(ErrorCode.UPLOAD_FAILED);
        }
        return id;
    }

    Image download(long owner, boolean admin, UUID id) {
        var metadata = jdbc.query("""
                SELECT f.media_type,f.length_bytes FROM member_file f WHERE f.id=?
                AND (f.user_id=? OR (? AND EXISTS (
                    SELECT 1 FROM pet_qualification q JOIN pet_info p ON p.id=q.pet_id
                    WHERE q.file_id=f.id AND p.is_deleted=0 AND q.state<>'INVALIDATED')))
                """, (rs, row) -> new Metadata(rs.getString(1), rs.getInt(2)), id.toString(), owner, admin)
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.KB_NOT_FOUND, "文件不存在"));
        try {
            return new Image(metadata.type(), files.read(id, metadata.length()));
        } catch (IOException failure) {
            throw new BusinessException(ErrorCode.KB_NOT_FOUND, "文件不可用");
        }
    }

    static Image normalize(MultipartFile incoming) {
        try (var stream = incoming.getInputStream(); var pixels = new MemoryCacheImageInputStream(stream)) {
            var readers = ImageIO.getImageReaders(pixels);
            if (!readers.hasNext()) {
                throw new BusinessException(ErrorCode.FILE_INVALID);
            }
            var reader = readers.next();
            try {
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!format.equals("png") && !format.equals("jpeg")) {
                    throw new BusinessException(ErrorCode.FILE_INVALID);
                }
                reader.setInput(pixels, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS) {
                    throw new BusinessException(ErrorCode.FILE_INVALID);
                }
                try (var result = new ByteArrayOutputStream();
                     var output = new MemoryCacheImageOutputStream(result)) {
                    if (!ImageIO.write(reader.read(0), format, output)) {
                        throw new BusinessException(ErrorCode.FILE_INVALID);
                    }
                    output.flush();
                    byte[] body = result.toByteArray();
                    if (body.length == 0 || body.length > MAX_LENGTH) {
                        throw new BusinessException(ErrorCode.FILE_INVALID);
                    }
                    return new Image("image/" + format, body);
                }
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException failure) {
            throw new BusinessException(ErrorCode.FILE_INVALID);
        }
    }

    private record Metadata(String type, int length) { }
    record Image(String type, byte[] bytes) { }
}
