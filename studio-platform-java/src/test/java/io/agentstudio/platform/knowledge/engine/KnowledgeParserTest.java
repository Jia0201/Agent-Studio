package io.agentstudio.platform.knowledge.engine;

import static io.agentstudio.platform.knowledge.engine.KnowledgeEngine.parse;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.fixtures.KnowledgeDocument;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

class KnowledgeParserTest {
    private static byte[] utf(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void rejects(String code, String name, byte[] content) {
        var failure = assertThrows(IllegalArgumentException.class, () -> parse(name, content));
        assertEquals("KNOWLEDGE_FILE_" + code, failure.getMessage());
    }

    private static void rejectsIndex(String name, byte[] content) {
        var failure = assertThrows(IllegalArgumentException.class, () -> parse(name, content));
        assertEquals("KNOWLEDGE_INDEX_LIMIT", failure.getMessage());
    }

    @Test
    void markdownCoordinatesIncludeBlankLinesAndDoNotMixSections() {
        var result = parse("Guide.MD", utf("\uFEFF# 退款\r\n申请条件\r\n\r\n## 例外情况\r\n定制商品"));
        assertEquals(2, result.size());
        assertEquals("退款", result.get(0).heading());
        assertEquals(0, result.get(0).page());
        assertEquals(1, result.get(0).startLine());
        assertEquals(4, result.get(1).startLine());
        assertEquals(5, result.get(1).endLine());
        assertEquals("例外情况", result.get(1).heading());
        assertEquals("## 例外情况\n定制商品", result.get(1).text());
        assertFalse(result.get(0).toString().contains("申请条件"));
    }

    @Test
    void longLineDoesNotDuplicateOrBreakSurrogatePairs() {
        var text = "甲".repeat(799) + "🚀" + "乙".repeat(1100);
        var result = parse("long.txt", utf(text));
        var combined = new StringBuilder();
        for (int i = 0; i < result.size(); i++) {
            var chunk = result.get(i);
            assertEquals(i, chunk.index());
            assertEquals(1, chunk.startLine());
            assertEquals(1, chunk.endLine());
            assertTrue(chunk.text().length() <= 800);
            assertTrue(StandardCharsets.UTF_8.newEncoder().canEncode(chunk.text()));
            combined.append(chunk.text());
        }
        assertEquals(text, combined.toString());
    }

    @Test
    void csvPreservesRowsAndQuotedData() {
        var result = parse("book.csv", utf("编号,规则\r\nA1,\"需审核,再执行\"\r\n"));
        assertEquals("编号,规则\nA1,\"需审核,再执行\"", result.get(0).text());
        assertEquals(2, result.get(0).endLine());
    }

    @Test
    void malformedAndUnsupportedInputsFailWithStableCodes() {
        rejects("INVALID", "../guide.md", utf("not used"));
        rejects("INVALID", "guide.txt", new byte[] {-1});
        rejects("INVALID", "guide.txt", new byte[] {0, 5, 4});
        rejects("INVALID", "invalid.pdf", utf("not a PDF"));
        rejects("INVALID", "invalid.docx", utf("<xml/>"));
        rejects("UNSUPPORTED", "a.doc", utf("this is not a Word 97 file"));
        rejects("EMPTY", "no-content.txt", utf("  \r\n"));
        rejectsIndex("long.md", utf("# 标题\n".repeat(2050)));
    }

    @Test
    void uploadBytesAreSeparateFromDecodedTextAndIndexLimits() {
        assertEquals(50 * 1024 * 1024, KnowledgeEngine.MAX_FILE_BYTES);
        rejects("TOO_LARGE", "big.txt", new byte[KnowledgeEngine.MAX_FILE_BYTES + 1]);
        byte[] line = new byte[KnowledgeEngine.MAX_FILE_BYTES];
        Arrays.fill(line, (byte) 'x');
        rejectsIndex("long.txt", line);
        rejectsIndex("many.csv", utf("a,b\n".repeat(410_000)));
    }

    private static byte[] pdf(boolean encrypted, boolean blank) throws Exception {
        try (var doc = new PDDocument();
                var out = new ByteArrayOutputStream()) {
            for (String value : new String[] {"First page", "", "Third page"}) {
                var page = new PDPage();
                doc.addPage(page);
                if (blank || value.isEmpty()) continue;
                try (var stream = new PDPageContentStream(doc, page)) {
                    stream.beginText();
                    stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                    stream.newLineAtOffset(72, 720);
                    stream.showText(value);
                    stream.endText();
                }
            }
            if (encrypted)
                doc.protect(
                        new StandardProtectionPolicy("synthetic", "test", new AccessPermission()));
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void pdfPageNumbersDoNotShiftWhenBlankPagesAreSkipped() throws Exception {
        var result = parse("book.pdf", pdf(false, false));
        assertEquals(2, result.size());
        assertEquals(1, result.get(0).page());
        assertEquals("First page", result.get(0).text().strip());
        assertEquals(3, result.get(1).page());
        assertEquals("Third page", result.get(1).text().strip());
        rejects("EMPTY", "blank.pdf", pdf(false, true));
        rejects("ENCRYPTED", "encrypted.pdf", pdf(true, false));
    }

    private static byte[] docx(String xml, int unusedMiB) throws Exception {
        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write(utf(xml));
            zip.closeEntry();
            if (unusedMiB > 0) {
                zip.putNextEntry(new ZipEntry("word/media/unused.bin"));
                var block = new byte[1024 * 1024];
                for (int i = 0; i < unusedMiB; i++) zip.write(block);
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    @Test
    void docxAtExactFileLimitKeepsOnlyTheText() throws Exception {
        assertEquals("保留正文", parse("full.docx", KnowledgeDocument.atFileLimit()).get(0).text());
    }

    @Test
    void docxXmlCannotConsumeTheMediaBudget() throws Exception {
        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            var block = new byte[1024 * 1024];
            for (int i = 0; i < 17; i++) zip.write(block);
            zip.closeEntry();
        }
        rejectsIndex("xml.docx", out.toByteArray());
    }

    @Test
    void wordParagraphsRunsAndTablesRemainInSourceOrder() throws Exception {
        String body =
                """
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
<w:body><w:p><w:r><w:t>普通</w:t></w:r><w:r><w:t>商品</w:t></w:r></w:p>
<w:tbl><w:tr><w:tc><w:p><w:r><w:t>七天退货 &amp; 换货</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
</w:body></w:document>
""";
        var result = parse("book.docx", docx(body, 0));
        assertEquals("普通商品\n七天退货 & 换货", result.get(0).text());
        assertEquals(2, result.get(0).endLine());
        rejects(
                "INVALID",
                "entity.docx",
                docx("<!DOCTYPE document [<!ENTITY abc 'text'>]>" + body, 0));
        assertEquals(1, parse("media.docx", docx(body, 50)).size());
        rejectsIndex("large.docx", docx(body, 129));
    }
}
