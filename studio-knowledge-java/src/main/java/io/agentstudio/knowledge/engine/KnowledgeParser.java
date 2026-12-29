package io.agentstudio.knowledge.engine;

import io.agentstudio.knowledge.engine.KnowledgeEngine.Chunk;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.apache.poi.EncryptedDocumentException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import static io.agentstudio.contracts.KnowledgeProtocol.MAX_CHUNK_CHARS;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;

/** Bounded extraction of the document body. No embedded attachments or external relationships. */
final class KnowledgeParser {
    private static final int MIB = 1024 * 1024;
    private static final int MAX_DOCX_EXPANDED = 128 * MIB;
    private static final int MAX_DOCX_XML = 16 * MIB;
    static final int MAX_TEXT = io.agentstudio.contracts.KnowledgeProtocol.MAX_EXTRACTED_CHARS;
    private static final String INVALID = "KNOWLEDGE_FILE_INVALID";
    private static final String ENCRYPTED = "KNOWLEDGE_FILE_ENCRYPTED";
    private static final String EMPTY = "KNOWLEDGE_FILE_EMPTY";
    private static final String INDEX_LIMIT = "KNOWLEDGE_INDEX_LIMIT";
    private final String[] path = new String[6];
    private int headingLevel;
    private boolean tables, inTable;
    private int rowsPerChunk, tableRows, tableStart, tableEnd;
    private final StringBuilder table = new StringBuilder();
    private final List<Chunk> chunks = new ArrayList<>();
    private final String mode, separator;
    private final int size, overlap;
    private static final Pattern QUESTION = Pattern.compile("(?i)^\\s*(?:Q(?:uestion)?|问(?:题)?)\\s*\\d*\\s*[:：].*");
    private static final Pattern SPACE = Pattern.compile("[\\t\\p{Zs}]+");
    private int minSize, parentSize;
    private boolean cleanWhitespace;
    private String parentSeparator = "";
    private List<Integer> parents;
    private final StringBuilder section = new StringBuilder();
    private final BitSet rowEnds = new BitSet();
    private int[] sourceLines = new int[1024];
    private int page, extracted;
    private String heading = "";

    private KnowledgeParser(String mode, int size, int overlap, String separator) {
        if (!("auto".equals(mode) || "paragraph".equals(mode) || "fixed".equals(mode) || "qa".equals(mode))
                || size < 100 || size > MAX_CHUNK_CHARS || overlap < 0 || overlap > Math.min(200, size / 2)
                || separator == null || separator.length() > 64
                || !StandardCharsets.UTF_8.newEncoder().canEncode(separator))
            throw new IllegalArgumentException("KNOWLEDGE_INVALID_REQUEST");
        this.mode = mode;
        this.size = size;
        this.overlap = overlap;
        this.separator = separator.replace("\r\n", "\n").replace('\r', '\n');
    }

    static List<Chunk> parse(String name, byte[] data) {
        return parse(name, data, "auto", 800, 0);
    }

    static List<Chunk> parse(String name, byte[] data, String mode, int size, int overlap) {
        return parse(name, data, mode, size, overlap, "");
    }

    static List<Chunk> parse(String name, byte[] data, String mode, int size, int overlap, String separator) {
        return parse(name, data, mode, size, overlap, separator, null, null);
    }

    static List<Chunk> parse(String name, byte[] data, String mode, int size, int overlap, String separator,
            com.fasterxml.jackson.databind.JsonNode config, List<Integer> parents) {
        if (name == null
                || name.isBlank()
                || name.length() > 255
                || name.startsWith(".")
                || name.indexOf('/') >= 0
                || name.indexOf('\\') >= 0
                || name.chars().anyMatch(Character::isISOControl)
                || data == null) throw new IllegalArgumentException(INVALID);
        if (data.length == 0) throw new IllegalArgumentException(EMPTY);
        if (data.length > KnowledgeEngine.MAX_FILE_BYTES)
            throw new IllegalArgumentException("KNOWLEDGE_FILE_TOO_LARGE");
        KnowledgeParser parser = new KnowledgeParser(mode, size, overlap, separator);
        if (config != null) {
            parser.headingLevel = "paragraph".equals(mode) ? config.path("headingLevel").asInt() : 0;
            String tableMode = config.path("tableMode").asText("");
            parser.tables = !tableMode.isEmpty();
            parser.rowsPerChunk = tableMode.equals("rows") ? config.path("rowsPerChunk").asInt(1) : 0;
            if (parser.headingLevel < 0 || parser.headingLevel > 6
                    || parser.tables && !tableMode.equals("whole") && !tableMode.equals("rows")
                    || tableMode.equals("rows") && (parser.rowsPerChunk < 1 || parser.rowsPerChunk > 1000))
                throw new IllegalArgumentException("KNOWLEDGE_INVALID_REQUEST");
            parser.minSize = Math.min(size / 2, config.path("minSize").asInt());
            parser.cleanWhitespace = config.path("cleanWhitespace").asBoolean();
            if (parents != null) {
                parser.parents = parents;
                parser.parentSize = config.path("parentSize").asInt(2400);
                parser.parentSeparator = config.path("parentSeparator").asText("").replace("\r\n", "\n").replace('\r','\n');
                if (parser.parentSize < 800 || parser.parentSize > 6000 || parser.parentSeparator.length() > 64)
                    throw new IllegalArgumentException(INVALID);
            }
        }
        String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (!name.contains(".")) throw new IllegalArgumentException("KNOWLEDGE_FILE_UNSUPPORTED");
        try {
            switch (ext) {
                case "md", "markdown", "txt" -> parser.append(utf8Text(data), 0, "");
                case "csv" -> OfficeDocuments.csv(parser, utf8Text(data));
                case "doc" -> OfficeDocuments.word(parser, data);
                case "docx" -> {
                    var layout = new DocumentLayout();
                    parser.append(docx(data, layout), 0, "", layout);
                }
                case "xls", "xlsx" -> OfficeDocuments.workbook(parser, data, ext.equals("xlsx"));
                case "ppt", "pptx" -> OfficeDocuments.slides(parser, data, ext.equals("pptx"));
                case "pdf" -> parser.pdf(data);
                default -> throw new IllegalArgumentException("KNOWLEDGE_FILE_UNSUPPORTED");
            }
            parser.endTable();
            parser.flush();
        } catch (InvalidPasswordException | EncryptedDocumentException e) {
            throw new IllegalArgumentException(ENCRYPTED);
        } catch (IllegalArgumentException e) {
            if (INDEX_LIMIT.equals(e.getMessage())
                    || ENCRYPTED.equals(e.getMessage())
                    || "KNOWLEDGE_FILE_UNSUPPORTED".equals(e.getMessage())) throw e;
            throw new IllegalArgumentException(INVALID);
        } catch (IOException | XMLStreamException | RuntimeException e) {
            throw new IllegalArgumentException(INVALID);
        }
        if (parser.chunks.isEmpty()) throw new IllegalArgumentException(EMPTY);
        return List.copyOf(parser.chunks);
    }

    static IllegalArgumentException indexLimit() {
        return new IllegalArgumentException(INDEX_LIMIT);
    }

    /** Stop decoding at the text budget, even if the input is one unbroken 50 MiB line. */
    private static String utf8Text(byte[] data) throws IOException {
        // Each UTF-16 unit needs at most three UTF-8 bytes. Allow a leading BOM as well.
        if (data.length > 3 * MAX_TEXT + 3) throw indexLimit();
        try (var reader =
                new InputStreamReader(
                        new ByteArrayInputStream(data), StandardCharsets.UTF_8.newDecoder())) {
            StringBuilder text = new StringBuilder();
            char[] block = new char[8192];
            for (int n; (n = reader.read(block)) != -1; ) {
                int start = text.isEmpty() && block[0] == '\uFEFF' ? 1 : 0;
                if (text.length() + n - start > MAX_TEXT) throw indexLimit();
                text.append(block, start, n - start);
            }
            return text.toString();
        }
    }

    void page(int number, String title) {
        endTable();
        flush();
        page = number;
        heading = title == null ? "" : title.strip();
        if (heading.length() > 200)
            heading = heading.substring(0, Character.isHighSurrogate(heading.charAt(199)) ? 199 : 200);
    }

    void append(String text, int page, String title) {
        var layout = new DocumentLayout();
        if (tables) layout.detectTables(text);
        append(text, page, title, layout);
    }

    void append(String text, int page, String title, DocumentLayout layout) {
        page(page, title);
        if (text.length() > MAX_TEXT) throw indexLimit();
        String fence = "";
        int pendingTitle = 0;
        var lines = text.lines().iterator();
        for (int number = 1; lines.hasNext(); number++) {
            String line = lines.next();
            var record = tables ? layout.rows.get(number) : null;
            if (record != null) {
                if (record.first()) endTable();
                int start = number;
                var cells = new StringBuilder(line);
                while (number < record.end() && lines.hasNext()) {
                    cells.append('\t').append(lines.next());
                    number++;
                }
                // Keep the Markdown header and its alignment rule attached to the first data row.
                appendTable(cells.toString(), start, number, !layout.headers.get(number));
                continue;
            }
            endTable();
            if (mode.equals("qa") && QUESTION.matcher(line).matches()) flush();
            if (cleanWhitespace) line = SPACE.matcher(line).replaceAll(" ").strip();
            String marker = DocumentLayout.fence(line.stripLeading());
            if (!marker.isEmpty()) {
                if (fence.isEmpty()) fence = marker;
                else if (marker.equals(fence)) fence = "";
            }
            var found = fence.isEmpty() ? layout.heading(number, line.strip(), headingLevel > 0) : null;
            if (found != null && (headingLevel == 0 || found.level() <= headingLevel)) {
                // A chain of heading lines with no body belongs to its first content block.
                if (headingLevel == 0 || pendingTitle == 0 || pendingTitle >= found.level()) flush();
                pendingTitle = found.level();
                heading = found.title();
                if (headingLevel > 0) {
                    Arrays.fill(path, found.level() - 1, path.length, null);
                    path[found.level() - 1] = heading;
                    var names = new java.util.StringJoiner(" / ");
                    for (var name : path) if (name != null) names.add(name);
                    String full = names.toString();
                    int start = Math.max(0, full.length() - 200);
                    if (start > 0 && Character.isLowSurrogate(full.charAt(start))) start++;
                    heading = full.substring(start);
                }
            }
            else if (!line.isBlank()) pendingTitle = 0;
            if (parents == null && line.isBlank() && fence.isEmpty()
                    && (mode.equals("paragraph") && headingLevel == 0
                    || mode.equals("auto") && section.length() >= size / 2)) flush();
            row(line, number);
        }
        endTable();
        flush();
    }

    boolean rowGroups() { return rowsPerChunk > 0; }

    void tableHeader(String text, int number) {
        appendTable(text, number, number, false);
    }

    void tableRow(String text, int start, int end) {
        appendTable(text, start, end, true);
    }

    private void appendTable(String text, int start, int end, boolean count) {
        if (!tables) {
            row(text, start);
            return;
        }
        if (text.isBlank()) return;
        if (!inTable) {
            flush();
            inTable = true;
        }
        if (text.chars().anyMatch(cp -> Character.isISOControl(cp) && !Character.isWhitespace(cp)))
            throw new IllegalArgumentException(INVALID);
        if (table.isEmpty()) tableStart = start;
        tableEnd = end;
        if (!table.isEmpty()) table.append('\n');
        table.append(text);
        if (table.length() > MAX_TEXT - extracted) throw indexLimit();
        if (count && rowsPerChunk > 0 && ++tableRows == rowsPerChunk) emitTable();
    }

    private void emitTable() {
        if (table.isEmpty()) return;
        if (chunks.size() >= 2048) throw indexLimit();
        if (parents != null) parents.add(chunks.size());
        chunks.add(new Chunk(chunks.size(), page, tableStart, tableEnd, heading, table.toString(), true));
        extracted += table.length();
        table.setLength(0);
        tableRows = 0;
    }

    void endTable() {
        if (inTable) emitTable();
        inTable = false;
    }

    /** A CSV record can span physical lines. An Excel row retains its original sheet row number. */
    void row(String value, int number) {
        if (value.length() > MAX_TEXT || value.length() + extracted > MAX_TEXT) throw indexLimit();
        if (value.chars().anyMatch(cp -> Character.isISOControl(cp) && !Character.isWhitespace(cp)))
            throw new IllegalArgumentException(INVALID);
        if (section.isEmpty() && value.isBlank()) return;
        int added = value.length() + (section.isEmpty() ? 0 : 1);
        if (added > MAX_TEXT - extracted) throw indexLimit();
        extracted += added;
        int needed = section.length() + added;
        if (needed > sourceLines.length)
            sourceLines = Arrays.copyOf(sourceLines, Math.min(MAX_TEXT, Math.max(needed, sourceLines.length * 2)));
        if (!section.isEmpty()) {
            sourceLines[section.length()] = sourceLines[section.length() - 1];
            section.append('\n');
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            sourceLines[section.length()] = number;
            section.append(c);
            if (c == '\n') number++;
        }
        rowEnds.set(section.length());
    }

    /** Overlap never crosses a page, heading, paragraph break or explicit separator. */
    private void flush() {
        if (section.isEmpty()) return;
        if (parents == null) children(0, section.length());
        else {
            int start = 0;
            while (start < section.length()) {
                int end = Math.min(section.length(), start + parentSize);
                int boundary = parentSeparator.isEmpty() ? -1 : section.substring(start, end).indexOf(parentSeparator);
                if (boundary >= 0) end = start + boundary + parentSeparator.length();
                else if (end < section.length() && !mode.equals("fixed")) {
                    int row = rowEnds.previousSetBit(end);
                    if (row >= start + size) end = row;
                }
                if (Character.isHighSurrogate(section.charAt(end - 1))) end--;
                if (end <= start) throw new IllegalArgumentException(INVALID);
                int first = chunks.size();
                children(start, end);
                if (chunks.size() > first) parents.add(first);
                start = end;
            }
        }
        section.setLength(0);
        rowEnds.clear();
    }

    private void children(int start, int limit) {
        // Paragraphs belong to their enclosing parent. Flushing the parent at every blank line
        // would prevent semantic grouping and reduce most parents to a single child.
        if (parents != null && mode.equals("paragraph") && headingLevel == 0) {
            for (int i = start; i + 1 < limit; i++) {
                if (section.charAt(i) == '\n' && section.charAt(i + 1) == '\n') {
                    delimited(start, i + 1);
                    start = ++i + 1;
                }
            }
        }
        delimited(start, limit);
    }

    private void delimited(int start, int limit) {
        if (!separator.isEmpty()) {
            for (int at; (at = section.indexOf(separator, start)) >= 0 && at + separator.length() <= limit; ) {
                int end = at + separator.length();
                slice(start, end);
                start = end;
            }
        }
        slice(start, limit);
    }

    private void slice(int start, int end) {
        while (start < end) {
            int stop = Math.min(end, start + size);
            if (stop < end && !mode.equals("fixed")) {
                int row = rowEnds.previousSetBit(stop);
                if (row > start + overlap) stop = row;
                else {
                    for (int j = stop - 1; j >= start + size * 5 / 8; j--) {
                        if ("。！？；.!?;".indexOf(section.charAt(j)) >= 0) {
                            stop = j + 1;
                            break;
                        }
                    }
                }
            }
            // Rebalance a short tail within this section, without erasing any source text.
            if (stop < end && end - stop + overlap < minSize)
                stop = Math.max(start + overlap + 1, end + overlap - minSize);
            if (stop - 1 > start + overlap && Character.isHighSurrogate(section.charAt(stop - 1))) stop--;
            String text = section.substring(start, stop);
            if (!text.isBlank()) {
                if (chunks.size() >= 2048) throw indexLimit();
                chunks.add(new Chunk(chunks.size(), page, sourceLines[start], sourceLines[stop - 1],
                        heading, text));
            }
            if (stop == end) break;
            start = Math.max(start + 1, stop - overlap);
            if (Character.isLowSurrogate(section.charAt(start))) start++;
            if (!mode.equals("fixed") && overlap == 0 && rowEnds.get(start)
                    && section.charAt(start) == '\n') start++;
        }
    }

    private static boolean containsImage(PDResources resources, int depth, HashSet<COSDictionary> seen)
            throws IOException {
        if (resources == null || depth > 8 || !seen.add(resources.getCOSObject())) return false;
        if (seen.size() > 1024) throw indexLimit();
        for (var name : resources.getXObjectNames()) {
            if (resources.isImageXObject(name)) return true;
            if (resources.getXObject(name) instanceof PDFormXObject form
                    && containsImage(form.getResources(), depth + 1, seen)) return true;
        }
        return false;
    }

    private void pdf(byte[] bytes) throws IOException {
        if (bytes.length < 5 || !new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-"))
            throw new IllegalArgumentException(INVALID);
        try (PDDocument document = Loader.loadPDF(bytes)) {
            if (document.isEncrypted()) throw new IllegalArgumentException(ENCRYPTED);
            if (document.getNumberOfPages() > 1000) throw indexLimit();
            StringWriter pageText = new StringWriter();
            PDFTextStripper stripper =
                    new PDFTextStripper() {
                        private int characters;
                        private int pageCharacters;
                        private TextPosition previous;

                        @Override
                        protected void writeString(String value, List<TextPosition> positions) throws IOException {
                            if (tables && !positions.isEmpty()) {
                                var first = positions.get(0);
                                if (previous != null && Math.abs(first.getYDirAdj() - previous.getYDirAdj()) < 3
                                        && first.getXDirAdj() - previous.getEndX() > Math.max(12, 3 * first.getWidthOfSpace())) {
                                    var buffer = pageText.getBuffer();
                                    if (!buffer.isEmpty() && buffer.charAt(buffer.length() - 1) == ' ')
                                        buffer.setCharAt(buffer.length() - 1, '\t');
                                    else pageText.append('\t');
                                }
                                previous = positions.get(positions.size() - 1);
                            }
                            super.writeString(value, positions);
                        }

                        @Override
                        protected void processTextPosition(TextPosition value) {
                            int added = Math.max(1, value.getUnicode().length());
                            characters += added;
                            pageCharacters += added;
                            if (characters > MAX_TEXT || pageCharacters > 120_000)
                                throw indexLimit();
                            super.processTextPosition(value);
                        }

                        @Override
                        protected void endPage(PDPage page) throws IOException {
                            super.endPage(page);
                            String text = pageText.toString();
                            if (text.isBlank() && containsImage(page.getResources(), 0, new HashSet<>()))
                                text = "[第 " + getCurrentPageNo() + " 页图片]";
                            KnowledgeParser.this.append(text, getCurrentPageNo(), "");
                            pageText.getBuffer().setLength(0);
                            pageCharacters = 0;
                            previous = null;
                        }
                    };
            stripper.setSortByPosition(true);
            stripper.setLineSeparator("\n");
            stripper.setPageEnd("");
            stripper.writeText(document, pageText);
        }
    }

    private static String docx(byte[] data, DocumentLayout layout) throws IOException, XMLStreamException {
        byte[] document = null, styles = null;
        // Count every entry, including unused resources. Never materialize archive paths on disk.
        try (var zip = new ZipInputStream(new ByteArrayInputStream(data))) {
            int count = 0, expanded = 0;
            byte[] block = new byte[8192];
            for (ZipEntry item; (item = zip.getNextEntry()) != null; ) {
                if (++count > 2048) throw indexLimit();
                boolean main = item.getName().equals("word/document.xml");
                boolean style = item.getName().equals("word/styles.xml");
                if (main && document != null || style && styles != null) throw new IllegalArgumentException(INVALID);
                ByteArrayOutputStream output = main || style ? new ByteArrayOutputStream() : null;
                for (int n; (n = zip.read(block)) != -1; ) {
                    expanded += n;
                    if (expanded > MAX_DOCX_EXPANDED || (output != null && output.size() + n > MAX_DOCX_XML))
                        throw indexLimit();
                    if (output != null) output.write(block, 0, n);
                }
                if (main) document = output.toByteArray();
                if (style) styles = output.toByteArray();
            }
        }
        if (document == null) throw new IllegalArgumentException(INVALID);
        return wordText(document, layout, styles);
    }

    private static String wordText(byte[] xml, DocumentLayout layout, byte[] styles) throws XMLStreamException {
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        var names = new java.util.HashMap<String,String>();
        if (styles != null) {
            var style = factory.createXMLStreamReader(new ByteArrayInputStream(styles));
            String id = null;
            try {
                while (style.hasNext()) {
                    int event = style.next();
                    if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE)
                        throw new IllegalArgumentException(INVALID);
                    if (event == XMLStreamConstants.END_ELEMENT && style.getLocalName().equals("style")) id = null;
                    if (event != XMLStreamConstants.START_ELEMENT) continue;
                    String ns = style.getNamespaceURI();
                    if (style.getLocalName().equals("style")) id = style.getAttributeValue(ns, "styleId");
                    if (id == null) continue;
                    String value = style.getAttributeValue(ns, "val");
                    if ("name".equals(style.getLocalName()) && value != null) names.put(id, value);
                    if ("outlineLvl".equals(style.getLocalName()) && value != null && value.matches("[0-5]"))
                        names.put(id, "Heading" + (Integer.parseInt(value) + 1));
                    if (names.size() > 16384) throw indexLimit();
                }
            } finally {
                style.close();
            }
        }
        var reader = factory.createXMLStreamReader(new ByteArrayInputStream(xml));
        var text = new StringBuilder();
        int depth = 0, removed = 0, line = 1, tableDepth = 0, rowStart = 1;
        boolean firstRow = false;
        boolean inBody = false, inText = false, image = false, hidden = false;
        try {
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE)
                    throw new IllegalArgumentException(INVALID);
                if (event == XMLStreamConstants.START_ELEMENT
                        || event == XMLStreamConstants.END_ELEMENT) {
                    boolean start = event == XMLStreamConstants.START_ELEMENT;
                    if (start && ++depth > 128) throw indexLimit();
                    boolean word =
                            "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                                            .equals(reader.getNamespaceURI())
                                    || "http://purl.oclc.org/ooxml/wordprocessingml/main"
                                            .equals(reader.getNamespaceURI());
                    String tag = reader.getLocalName();
                    if (start && depth == 1 && !(word && tag.equals("document")))
                        throw new IllegalArgumentException(INVALID);
                    if (start && inBody && !hidden && removed == 0
                            && (tag.equals("blip") || tag.equals("imagedata"))) image = true;
                    if (word) {
                        switch (tag) {
                            case "body" -> inBody = start;
                            case "r" -> hidden = false;
                            case "del", "moveFrom" -> removed += start ? 1 : -1;
                            case "vanish", "webHidden" -> {
                                if (start) {
                                    String value = reader.getAttributeValue(reader.getNamespaceURI(), "val");
                                    hidden |= !"0".equals(value) && !"false".equals(value) && !"off".equals(value);
                                }
                            }
                            case "tbl" -> {
                                tableDepth += start ? 1 : -1;
                                if (start && tableDepth == 1) firstRow = true;
                            }
                            case "tr" -> {
                                if (inBody && tableDepth == 1) {
                                    if (start) rowStart = line;
                                    else if (line > rowStart) {
                                        layout.rows.put(rowStart, new DocumentLayout.TableRow(line - 1, firstRow));
                                        firstRow = false;
                                    }
                                }
                            }
                            case "pStyle", "outlineLvl" -> {
                                if (start && inBody && tableDepth == 0) {
                                    String value = reader.getAttributeValue(reader.getNamespaceURI(), "val");
                                    if (tag.equals("pStyle")) {
                                        layout.style(line, value);
                                        layout.style(line, names.get(value));
                                    }
                                    else if (value != null && value.matches("[0-5]"))
                                        layout.levels.put(line, Integer.parseInt(value) + 1);
                                }
                            }
                            case "t" -> inText = start;
                            case "p" -> {
                                if (inBody && !start) { text.append('\n'); line++; }
                            }
                            case "br", "cr" -> {
                                if (inBody && start) { text.append('\n'); line++; }
                            }
                            case "tab" -> {
                                if (inBody && start) text.append('\t');
                            }
                            default -> {}
                        }
                    }
                    if (!start) depth--;
                } else if (inBody
                        && inText
                        && !hidden && removed == 0
                        && (event == XMLStreamConstants.CHARACTERS
                                || event == XMLStreamConstants.CDATA))
                    text.append(reader.getText());
                if (text.length() > MAX_TEXT) throw indexLimit();
            }
        } finally {
            reader.close();
        }
        return image && text.toString().isBlank() ? "[文档图片]" : text.toString();
    }
}
