package io.agentstudio.knowledge.engine;

import static io.agentstudio.knowledge.engine.KnowledgeParser.MAX_TEXT;
import static io.agentstudio.knowledge.engine.KnowledgeParser.indexLimit;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.TreeSet;
import java.util.zip.ZipInputStream;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.poi.hslf.usermodel.HSLFSlideShow;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.poifs.filesystem.FileMagic;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.sl.usermodel.GroupShape;
import org.apache.poi.sl.usermodel.PictureShape;
import org.apache.poi.sl.usermodel.Shape;
import org.apache.poi.sl.usermodel.SlideShow;
import org.apache.poi.sl.usermodel.TableShape;
import org.apache.poi.sl.usermodel.TextShape;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Picture;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** Body-only extraction. No formula evaluator, macro runner, linked file or embedded attachment is opened. */
final class OfficeDocuments {
    private static final int MIB = 1024 * 1024;
    private static final int MAX_CELLS = 300_000;

    private OfficeDocuments() {}

    static void csv(KnowledgeParser parser, String text) throws IOException {
        // Retain source quoting instead of round-tripping field strings through a CSV writer.
        String source = text.replace("\r\n", "\n").replace('\r', '\n');
        try (var rows = CSVParser.parse(source, CSVFormat.RFC4180)) {
            int start = -1, line = 1, cells = 0;
            for (var row : rows) {
                cells += row.size();
                if (cells > MAX_CELLS) throw indexLimit();
                int next = Math.toIntExact(row.getCharacterPosition());
                if (start >= 0) {
                    int firstLine = line;
                    for (int i = start; i < next; i++) if (source.charAt(i) == '\n') line++;
                    parser.tableRow(source.substring(start, next - 1), firstLine, line - 1);
                }
                start = next;
            }
            if (start >= 0) {
                String last = source.substring(start, source.endsWith("\n") ? source.length() - 1 : source.length());
                parser.tableRow(last, line, line + (int) last.chars().filter(c -> c == '\n').count());
            }
        }
    }

    static void word(KnowledgeParser parser, byte[] data) throws IOException {
        try (var document = new HWPFDocument(new ByteArrayInputStream(data))) {
            var range = document.getRange();
            var pictures = document.getPicturesTable();
            var body = new StringBuilder();
            var layout = new DocumentLayout();
            int rowStart = 1;
            boolean firstRow = true;
            // Each visible paragraph retains its original, one-based paragraph number.
            int paragraphs = range.numParagraphs();
            if (paragraphs > MAX_TEXT) throw indexLimit();
            for (int i = 0; i < paragraphs; i++) {
                var paragraph = range.getParagraph(i);
                if (paragraph.isInTable()) {
                    if (paragraph.isTableRowEnd() || i + 1 == paragraphs || !range.getParagraph(i + 1).isInTable()) {
                        layout.rows.put(rowStart, new DocumentLayout.TableRow(i + 1, firstRow));
                        firstRow = false;
                        rowStart = i + 2;
                    }
                } else {
                    firstRow = true;
                    rowStart = i + 2;
                    var styles = document.getStyleSheet();
                    int id = paragraph.getStyleIndex();
                    if (styles != null && id >= 0 && id < styles.numStyles() && styles.getStyleDescription(id) != null)
                        layout.style(i + 1, styles.getStyleDescription(id).getName());
                }
                var line = new StringBuilder();
                boolean image = false;
                for (int j = 0; j < paragraph.numCharacterRuns(); j++) {
                    var run = paragraph.getCharacterRun(j);
                    if (run.isMarkedDeleted() || run.isVanished() || run.isFldVanished()) continue;
                    if (pictures.hasPicture(run) || pictures.hasEscherPicture(run)) image = true;
                    line.append(run.text());
                    if (line.length() > MAX_TEXT) throw indexLimit();
                }
                if (i > 0) body.append('\n');
                String visible = wordText(line);
                if (visible.isBlank() && image) body.append("[第 ").append(i + 1).append(" 段图片]");
                else body.append(visible);
                if (body.length() > MAX_TEXT) throw indexLimit();
            }
            parser.append(body.toString(), 0, "", layout);
        }
    }

    private static String wordText(StringBuilder line) {
        // Suppress field instructions while keeping displayed field results, including nested fields.
        var body = new StringBuilder();
        boolean[] instructions = new boolean[64];
        int depth = 0, hidden = 0;
        for (int j = 0; j < line.length(); j++) {
            char c = line.charAt(j);
            if (c == '\u0013') {
                if (depth == instructions.length) throw indexLimit();
                instructions[depth++] = true;
                hidden++;
            } else if ((c == '\u0014' || c == '\u0015') && depth > 0) {
                if (instructions[depth - 1]) hidden--;
                instructions[depth - 1] = false;
                if (c == '\u0015') depth--;
            } else if (hidden == 0) {
                if (c == '\u0007' || c == '\t') body.append('\t');
                else if (Character.isWhitespace(c)) body.append(' ');
                else if (!Character.isISOControl(c)) body.append(c);
            }
        }
        return body.toString().stripTrailing();
    }

    /** Bound every archive entry, including unused media, before constructing an OOXML model. */
    private static void checkPackage(byte[] data) throws IOException {
        if (FileMagic.valueOf(data) == FileMagic.OLE2) {
            try (var container = new POIFSFileSystem(new ByteArrayInputStream(data))) {
                if (container.getRoot().hasEntry("EncryptedPackage"))
                    throw new IllegalArgumentException("KNOWLEDGE_FILE_ENCRYPTED");
            }
            throw new IllegalArgumentException("KNOWLEDGE_FILE_INVALID");
        }
        var names = new HashSet<String>();
        int total = 0, xml = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(data))) {
            byte[] block = new byte[8192];
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String name = entry.getName();
                if (names.size() >= 2048) throw indexLimit();
                if (!names.add(name)) throw new IllegalArgumentException("KNOWLEDGE_FILE_INVALID");
                boolean markup = name.endsWith(".xml") || name.endsWith(".rels");
                int size = 0;
                for (int n; (n = zip.read(block)) != -1; ) {
                    total += n;
                    size += n;
                    if (markup) xml += n;
                    if (total > 128 * MIB || xml > 32 * MIB || markup && size > 16 * MIB)
                        throw indexLimit();
                }
            }
        }
        if (!names.contains("[Content_Types].xml")) throw new IllegalArgumentException("KNOWLEDGE_FILE_INVALID");
    }

    static void workbook(KnowledgeParser parser, byte[] data, boolean xml) throws IOException {
        if (xml) checkPackage(data);
        var input = new ByteArrayInputStream(data);
        try (Workbook book = xml ? new XSSFWorkbook(input) : new HSSFWorkbook(input)) {
            if (book.getNumberOfSheets() > 1000) throw indexLimit();
            var formatter = new DataFormatter(Locale.ROOT);
            int cells = 0;
            for (int i = 0; i < book.getNumberOfSheets(); i++) {
                if (book.isSheetHidden(i) || book.isSheetVeryHidden(i)) continue;
                var sheet = book.getSheetAt(i);
                var images = imageRows(sheet);
                parser.page(i + 1, sheet.getSheetName());
                var headers = new HashMap<Integer, String>();
                for (var row : sheet) {
                    int number = row.getRowNum() + 1;
                    while (!images.isEmpty() && images.first() < number) imageRow(parser, images.pollFirst());
                    if (row.getZeroHeight()) continue;
                    var line = new StringBuilder();
                    boolean first = headers.isEmpty();
                    for (var cell : row) {
                        if (++cells > MAX_CELLS) throw indexLimit();
                        if (sheet.isColumnHidden(cell.getColumnIndex())) continue;
                        String value = cell.getCellType() == CellType.FORMULA
                                ? "=" + cell.getCellFormula() : formatter.formatCellValue(cell);
                        if (value == null || value.isBlank()) continue;
                        value = singleLine(value);
                        int column = cell.getColumnIndex();
                        if (!line.isEmpty()) line.append('\t');
                        if (first) headers.put(column, value);
                        else if (headers.containsKey(column)) line.append(headers.get(column)).append('=');
                        line.append(value);
                        if (line.length() > MAX_TEXT) throw indexLimit();
                    }
                    boolean image = images.remove(number);
                    if (!line.isEmpty()) {
                        if (first && parser.rowGroups()) parser.tableHeader(line.toString(), number);
                        else parser.tableRow(line.toString(), number, number);
                    }
                    else if (image) imageRow(parser, number);
                }
                for (int number : images) imageRow(parser, number);
            }
        }
    }

    private static TreeSet<Integer> imageRows(Sheet sheet) {
        var rows = new TreeSet<Integer>();
        var drawing = sheet.getDrawingPatriarch();
        if (drawing != null) {
            for (var shape : drawing) {
                if (!(shape instanceof Picture picture)) continue;
                var anchor = picture.getClientAnchor();
                if (anchor == null || anchor.getRow1() < 0 || anchor.getCol1() < 0
                        || sheet.isColumnHidden(anchor.getCol1())) continue;
                var row = sheet.getRow(anchor.getRow1());
                if (row == null || !row.getZeroHeight()) rows.add(anchor.getRow1() + 1);
            }
        }
        return rows;
    }

    private static void imageRow(KnowledgeParser parser, int number) {
        parser.tableRow("[第 " + number + " 行图片]", number, number);
    }

    private static String singleLine(String value) {
        return value.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').strip();
    }

    static void slides(KnowledgeParser parser, byte[] data, boolean xml) throws IOException {
        if (xml) checkPackage(data);
        var input = new ByteArrayInputStream(data);
        try (SlideShow<?, ?> deck = xml ? new XMLSlideShow(input) : new HSLFSlideShow(input)) {
            var slides = deck.getSlides();
            if (slides.size() > 1000) throw indexLimit();
            for (int i = 0; i < slides.size(); i++) {
                var slide = slides.get(i);
                if (slide.isHidden()) continue;
                var page = new SlideBody();
                for (var shape : slide.getShapes()) page.add(shape, 0);
                if (page.image && page.text.isEmpty()) page.line("[第 " + (i + 1) + " 页图片]");
                parser.append(page.text.toString(), i + 1, slide.getTitle(), page.layout);
            }
        }
    }

    private static final class SlideBody {
        private final StringBuilder text = new StringBuilder();
        private final DocumentLayout layout = new DocumentLayout();
        private int items, lines;
        private boolean image;

        void add(Shape<?, ?> shape, int depth) {
            if (depth > 16 || ++items > 20_000) throw indexLimit();
            if (shape instanceof TableShape<?, ?> table) {
                boolean first = true;
                for (int i = 0; i < table.getNumberOfRows(); i++) {
                    var row = new StringBuilder();
                    for (int j = 0; j < table.getNumberOfColumns(); j++) {
                        if (++items > 20_000) throw indexLimit();
                        var cell = table.getCell(i, j);
                        if (cell == null || cell.getText() == null) continue;
                        if (!row.isEmpty()) row.append('\t');
                        row.append(singleLine(cell.getText()));
                        if (row.length() > MAX_TEXT) throw indexLimit();
                    }
                    if (row.toString().isBlank()) continue;
                    line(row.toString());
                    layout.rows.put(lines, new DocumentLayout.TableRow(lines, first));
                    first = false;
                }
            } else if (shape instanceof GroupShape<?, ?> group) {
                for (var member : group.getShapes()) add(member, depth + 1);
            } else if (shape instanceof TextShape<?, ?> content) {
                line(content.getText());
            } else if (shape instanceof PictureShape<?, ?>) image = true;
        }

        void line(String value) {
            if (value == null || value.isBlank()) return;
            if (value.length() + text.length() > MAX_TEXT) throw indexLimit();
            if (!text.isEmpty()) text.append('\n');
            String content = value.replace('\u000b', '\n').replace("\r\n", "\n").replace('\r','\n');
            lines += 1 + (int) content.chars().filter(c -> c == '\n').count();
            text.append(content);
        }
    }
}
