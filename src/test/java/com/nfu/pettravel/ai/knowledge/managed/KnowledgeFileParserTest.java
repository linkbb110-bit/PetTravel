package com.nfu.pettravel.ai.knowledge.managed;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KnowledgeFileParserTest {
    private final KnowledgeFileParser parser = new KnowledgeFileParser();

    @Test
    void extractsPlainTextMarkdownDocxAndPdf() throws Exception {
        var text = "出行准备：水、牵引绳".getBytes(StandardCharsets.UTF_8);
        assertThat(parser.extract(parser.validate("携宠.txt", text), text)).contains("牵引绳");
        assertThat(parser.extract(parser.validate("携宠.markdown", text), text)).contains("出行准备");
        var docx = zip(Map.of("[Content_Types].xml", "<Types/>", "word/document.xml", """
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                <w:body><w:p><w:r><w:t>宠物最好携带饮水</w:t></w:r></w:p></w:body></w:document>
                """));
        assertThat(parser.extract(parser.validate("携宠.docx", docx), docx)).isEqualTo("宠物最好携带饮水");
        byte[] pdf = pdf();
        assertThat(parser.extract(parser.validate("travel.pdf", pdf), pdf)).contains("Travel safety");
    }

    @Test
    void rejectsSpoofedFormatsOversizedExpandedZipAndUnsafeNames(@TempDir Path root) throws Exception {
        assertThatThrownBy(() -> parser.validate("broken.pdf", "plain".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> parser.validate("../file.txt", new byte[]{65})).isInstanceOf(IOException.class);
        var oversized = zip(Map.of("[Content_Types].xml", "<Types/>", "word/document.xml", "a".repeat(8 * 1024 * 1024 + 1)));
        assertThatThrownBy(() -> parser.extract(KnowledgeFileParser.Format.DOCX, oversized))
                .isInstanceOf(IOException.class).hasMessageContaining("expansion");
        var files = new LocalKnowledgeFiles(root);
        UUID id = UUID.randomUUID();
        files.put(id, new byte[]{65});
        assertThat(files.read(id)).containsExactly((byte) 65);
        assertThatThrownBy(() -> files.put(id, new byte[]{66})).isInstanceOf(IOException.class);
    }

    private static byte[] zip(Map<String, String> contents) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (var entry : contents.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] pdf() throws IOException {
        try (var document = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            var page = new PDPage();
            document.addPage(page);
            try (var stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                stream.newLineAtOffset(10, 10);
                stream.showText("Travel safety");
                stream.endText();
            }
            document.save(bytes);
            return bytes.toByteArray();
        }
    }
}
