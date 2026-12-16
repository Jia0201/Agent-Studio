package io.agentstudio.platform.fixtures;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentstudio.platform.knowledge.engine.KnowledgeEngine;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class KnowledgeDocument {
    private KnowledgeDocument() {}

    /** A stored media entry occupies its actual size in the archive. Reuse the output buffer. */
    private static class Archive extends ByteArrayOutputStream {
        Archive(int capacity) {
            super(capacity);
        }

        byte[] bytes() {
            assertEquals(size(), buf.length);
            return buf;
        }
    }

    private static void withMedia(Archive out, String body, int size) throws Exception {
        var media = new ZipEntry("word/media/image1.png");
        var crc = new CRC32();
        byte[] block = new byte[8192];
        for (int i = 0; i < size; i += block.length)
            crc.update(block, 0, Math.min(block.length, size - i));
        media.setMethod(ZipEntry.STORED);
        media.setSize(size);
        media.setCrc(crc.getValue());
        try (var zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write(body.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(media);
            for (int i = 0; i < size; i += block.length)
                zip.write(block, 0, Math.min(block.length, size - i));
            zip.closeEntry();
        }
    }

    public static byte[] atFileLimit() throws Exception {
        String xml =
                "<w:document"
                    + " xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                    + "<w:body><w:p><w:r><w:t>保留正文</w:t></w:r></w:p></w:body></w:document>";
        var empty = new Archive(1024);
        withMedia(empty, xml, 0);
        var full = new Archive(KnowledgeEngine.MAX_FILE_BYTES);
        withMedia(full, xml, KnowledgeEngine.MAX_FILE_BYTES - empty.size());
        return full.bytes();
    }
}
