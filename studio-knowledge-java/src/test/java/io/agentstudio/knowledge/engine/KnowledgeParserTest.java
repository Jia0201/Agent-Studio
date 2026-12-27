package io.agentstudio.knowledge.engine;

import static io.agentstudio.knowledge.engine.KnowledgeEngine.parse;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.knowledge.fixtures.KnowledgeDocument;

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
    void levelTwoKeepsDescendantsAndSeparatesCompleteTablesFromProse() {
        var config = io.agentstudio.knowledge.KnowledgeSupport.JSON.createObjectNode().put("mode","paragraph")
                .put("size", 5000).put("headingLevel", 2).put("tableMode", "whole");
        String table = "| 型号 | 数量 |\n| --- | --- |\n" + "| AX-99 | 7 |\n".repeat(450) + "| END-1 | 8 |";
        var source = utf("# 手册\n## 选购\n正文\n\n### 注意\n行二\n" + table + "\n尾注\n## 配送\n次日达");
        var parents = new java.util.ArrayList<Integer>();
        var chunks = parse("manual.md", source, config, parents);
        assertEquals(4, chunks.size());
        assertEquals("手册 / 选购", chunks.get(0).heading());
        assertTrue(chunks.get(0).text().contains("### 注意\n行二"));
        assertEquals(table, chunks.get(1).text());
        assertTrue(chunks.get(1).table());
        assertEquals(7, chunks.get(1).startLine());
        assertEquals("尾注", chunks.get(2).text());
        assertEquals("手册 / 配送", chunks.get(3).heading());
        assertEquals(java.util.List.of(0,1,2,3), parents);
        config.put("tableMode", "rows").put("rowsPerChunk", 200);
        var grouped = parse("manual.md", source, config);
        assertEquals(6, grouped.size());
        assertEquals(202, grouped.get(1).text().lines().count());
        assertTrue(grouped.get(3).text().endsWith("END-1 | 8 |"));
        config.put("mode", "fixed").remove("headingLevel");
        assertEquals(5000, parse("large.txt", utf("甲".repeat(5001)), config).get(0).text().length());
        config.put("size", 5001);
        assertThrows(IllegalArgumentException.class, () -> parse("large.txt", source, config));
    }

    @Test
    void nativeWordHeadingsAndTableCellsKeepSourceCoordinates() throws Exception {
        var xml = """
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
                <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>政策</w:t></w:r></w:p>
                <w:p><w:pPr><w:outlineLvl w:val="1"/></w:pPr><w:r><w:t>费用</w:t></w:r></w:p>
                <w:tbl><w:tr><w:tc><w:p><w:r><w:t>地点</w:t></w:r></w:p></w:tc>
                <w:tc><w:p><w:r><w:t>费率</w:t></w:r></w:p></w:tc></w:tr>
                <w:tr><w:tc><w:p><w:r><w:t>北京</w:t></w:r></w:p></w:tc>
                <w:tc><w:p><w:r><w:t>10%</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
                <w:p><w:r><w:t>尾注</w:t></w:r></w:p></w:body></w:document>
                """;
        var options = io.agentstudio.knowledge.KnowledgeSupport.JSON.createObjectNode().put("mode", "paragraph")
                .put("headingLevel", 2).put("tableMode", "whole");
        var chunks = parse("policy.docx", docx(xml, 0), options);
        assertEquals("政策 / 费用", chunks.get(1).heading());
        assertEquals("地点\t费率\n北京\t10%", chunks.get(1).text());
        assertEquals(3, chunks.get(1).startLine());
        assertEquals(6, chunks.get(1).endLine());
        assertEquals(7, chunks.get(2).startLine());
        options.put("tableMode", "rows").put("rowsPerChunk", 1);
        assertEquals("北京\t10%", parse("policy.docx", docx(xml, 0), options).get(2).text());
        var csv = parse("test.csv", utf("a,\"跨\n行\"\nb,1"), options);
        assertEquals(2, csv.size());
        assertEquals(2, csv.get(0).endLine());
        assertEquals(3, csv.get(1).startLine());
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
        rejects("INVALID", "a.doc", utf("this is not a Word 97 file"));
        rejects("UNSUPPORTED", "a.exe", utf("unsupported"));
        rejects("EMPTY", "no-content.txt", utf("  \r\n"));
        rejectsIndex("long.md", utf("# 标题\n".repeat(2050)));
    }

    @Test
    void paragraphFixedAndLiteralSeparatorRespectHeadingsAndPhysicalLineNumbers() {
        var paragraphs = KnowledgeParser.parse("a.md", utf("# 范围\n第一段\n\n第二段\n## 变更\n更新"),
                "paragraph", 150, 10);
        assertEquals(3, paragraphs.size());
        assertEquals("第二段", paragraphs.get(1).text());
        assertEquals(4, paragraphs.get(1).startLine());
        assertEquals("范围", paragraphs.get(1).heading());
        assertEquals("变更", paragraphs.get(2).heading());
        var split = KnowledgeParser.parse("a.txt", utf("说明.*\n条款.*末尾"), "auto", 100, 0, ".*");
        assertEquals(3, split.size());
        assertEquals("说明.*", split.get(0).text());
        assertEquals(2, split.get(2).startLine());
        var source = "甲".repeat(90) + "乙".repeat(20) + "丙".repeat(85);
        var fixed = KnowledgeParser.parse("a.txt", utf(source), "fixed", 100, 20);
        assertEquals(3, fixed.size());
        assertEquals(source.substring(0, 100), fixed.get(0).text());
        assertEquals(source.substring(80, 180), fixed.get(1).text());
        assertEquals(source.substring(160), fixed.get(2).text());
        assertThrows(IllegalArgumentException.class, () -> KnowledgeParser.parse("a.txt", utf("x"), "fixed", 100, 51));
        assertThrows(IllegalArgumentException.class, () -> KnowledgeParser.parse("a.txt", utf("x"), "invalid", 100, 0));
    }

    @Test
    void preservesCsvQuotedLineBreaksAndCountsPhysicalLines() {
        String row = "编号,说明\nA1,\"需要审核,\n再执行\"";
        var chunks = parse("file.csv", utf(row.replace("\n", "\r\n") + "\r\n"));
        assertEquals(row, chunks.get(0).text());
        assertEquals(3, chunks.get(0).endLine());
        rejects("INVALID", "file.csv", utf("编号,说明\nA1,\"未封闭"));
    }

    @Test
    void imageOnlyPdfGetsAnAnchorButBlankPagesRemainBlank() throws Exception {
        try (var document = new PDDocument(); var out = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            var page = new PDPage();
            document.addPage(page);
            var image = new java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB);
            try (var content = new PDPageContentStream(document, page)) {
                content.drawImage(org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
                        .createFromImage(document, image), 12, 12);
            }
            document.save(out);
            var chunks = parse("scan.pdf", out.toByteArray());
            assertEquals(1, chunks.size());
            assertEquals(2, chunks.get(0).page());
            assertEquals("[第 2 页图片]", chunks.get(0).text());
        }
    }

    @Test
    void wordImageOnlyDocumentSkipsRemovedAndHiddenText() throws Exception {
        String xml = """
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                            xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                  <w:body><w:p>
                    <w:del><w:r><w:t>删除</w:t></w:r></w:del>
                    <w:r><w:rPr><w:vanish/></w:rPr><w:t>隐藏</w:t></w:r>
                    <w:r><w:drawing><a:blip/></w:drawing></w:r>
                  </w:p></w:body>
                </w:document>
                """;
        assertEquals("[文档图片]", parse("picture.docx", docx(xml, 0)).get(0).text());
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
