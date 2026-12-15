package com.nfu.pettravel.ai.knowledge.managed;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.io.ScratchFile;
import org.apache.pdfbox.text.PDFTextStripper;
import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.SAXParserFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.zip.ZipInputStream;

final class KnowledgeFileParser {
    static final int MAX_BYTES = 1024 * 1024;
    static final int MAX_TEXT = 48_000;
    private static final int MAX_ZIP_OUTPUT = 8 * 1024 * 1024;
    private static final int MAX_ZIP_ENTRIES = 80;
    private static final long PDF_MEMORY_BYTES = 2L * 1024 * 1024;
    private static final long PDF_CACHE_BYTES = 24L * 1024 * 1024;
    private static final String WORD_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    enum Format { TXT, MD, DOCX, PDF }

    Format validate(String name, byte[] bytes) throws IOException {
        if (name == null || name.isBlank() || name.length() > 150 || name.contains("/")
                || name.contains("\\") || name.codePoints().anyMatch(Character::isISOControl)
                || bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IOException("Invalid file name or size");
        }
        int extension = name.lastIndexOf('.');
        if (extension <= 0) throw new IOException("Missing file type");
        Format format;
        try {
            String suffix = name.substring(extension + 1).toUpperCase(Locale.ROOT);
            format = "MARKDOWN".equals(suffix) ? Format.MD : Format.valueOf(suffix);
        } catch (IllegalArgumentException unsupported) {
            throw new IOException("Unsupported file type");
        }
        switch (format) {
            case TXT, MD -> {
                var text = decode(bytes);
                if (text.isBlank() || text.indexOf('\0') >= 0) throw new IOException("Invalid text");
            }
            case DOCX -> { if (!startsWith(bytes, "PK\u0003\u0004")) throw new IOException("Invalid DOCX header"); }
            case PDF -> { if (!startsWith(bytes, "%PDF-")) throw new IOException("Invalid PDF header"); }
        }
        return format;
    }

    String extract(Format format, byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) throw new IOException("Invalid file size");
        String text = switch (format) {
            case TXT, MD -> decode(bytes);
            case DOCX -> docx(bytes);
            case PDF -> IsolatedPdfText.extract(bytes);
        };
        text = text.replace("\r\n", "\n").replace('\r', '\n').codePoints()
                .filter(cp -> (cp == '\n' || cp == '\t' || !Character.isISOControl(cp))
                        && Character.getType(cp) != Character.FORMAT)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString().strip();
        if (text.isBlank() || text.length() > MAX_TEXT) throw new IOException("Missing text or text limit exceeded");
        return text;
    }

    private static String decode(byte[] bytes) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    private static boolean startsWith(byte[] bytes, String header) {
        byte[] signature = header.getBytes(StandardCharsets.ISO_8859_1);
        return java.util.Arrays.mismatch(bytes, 0, Math.min(bytes.length, signature.length),
                signature, 0, signature.length) == -1;
    }

    private String docx(byte[] bytes) throws IOException {
        byte[] xml = null;
        boolean packageManifest = false;
        var entries = new HashSet<String>();
        int remaining = MAX_ZIP_OUTPUT;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String name = entry.getName();
                if (entries.size() >= MAX_ZIP_ENTRIES || !entries.add(name) || name.length() > 180
                        || name.startsWith("/") || name.contains("\\") || name.contains(":")
                        || java.util.Arrays.asList(name.split("/")).contains("..")
                        || name.toLowerCase(Locale.ROOT).endsWith(".bin")) {
                    throw new IOException("DOCX entry rejected");
                }
                // 不落盘解压，所有条目的解压总量均计入预算。
                byte[] part = zip.readNBytes(remaining + 1);
                if (part.length > remaining) throw new IOException("DOCX expansion limit");
                remaining -= part.length;
                if ("word/document.xml".equals(name)) xml = part;
                if ("[Content_Types].xml".equals(name)) packageManifest = true;
            }
        }
        if (xml == null || !packageManifest) throw new IOException("DOCX document missing");
        return parseWordXml(xml);
    }

    private String parseWordXml(byte[] xml) throws IOException {
        var output = new BoundedText();
        try {
            var parser = SAXParserFactory.newInstance();
            parser.setNamespaceAware(true);
            parser.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            parser.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            var reader = parser.newSAXParser();
            reader.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            reader.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            reader.parse(new ByteArrayInputStream(xml), new DefaultHandler() {
                private boolean text;
                @Override
                public void startElement(String uri, String local, String qualified, Attributes attributes) {
                    if (WORD_NS.equals(uri) && "t".equals(local)) text = true;
                }
                @Override
                public void characters(char[] chars, int start, int length) throws SAXException {
                    try {
                        if (text) output.write(chars, start, length);
                    } catch (IOException limit) {
                        throw new SAXException(limit);
                    }
                }
                @Override
                public void endElement(String uri, String local, String qualified) throws SAXException {
                    if (!WORD_NS.equals(uri)) return;
                    if ("t".equals(local)) text = false;
                    if ("p".equals(local)) {
                        try { output.write('\n'); }
                        catch (IOException limit) { throw new SAXException(limit); }
                    }
                }
            });
        } catch (SAXException | javax.xml.parsers.ParserConfigurationException malformed) {
            throw new IOException("Invalid DOCX text", malformed);
        }
        return output.text.toString();
    }

    static String pdf(byte[] bytes) throws IOException {
        try (var document = Loader.loadPDF(bytes, "", null, null,
                () -> new ScratchFile(MemoryUsageSetting.setupMixed(PDF_MEMORY_BYTES, PDF_CACHE_BYTES)))) {
            if (document.isEncrypted() || document.getNumberOfPages() > 50) {
                throw new IOException("Encrypted or oversized PDF");
            }
            var output = new BoundedText();
            var stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            stripper.writeText(document, output);
            return output.text.toString();
        }
    }

    private static final class BoundedText extends Writer {
        private final StringBuilder text = new StringBuilder();
        @Override public void write(char[] chars, int offset, int length) throws IOException {
            if (text.length() + length > MAX_TEXT) throw new IOException("Parsed text limit reached");
            text.append(chars, offset, length);
        }
        @Override public void flush() { }
        @Override public void close() { }
    }
}
