package io.agentstudio.knowledge.service;

import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import io.agentstudio.knowledge.KnowledgeSupport.Failure;
import io.agentstudio.knowledge.engine.KnowledgeEngine;
import io.agentstudio.knowledge.engine.KnowledgeEngine.Entry;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.rendering.PageDrawer;
import org.apache.pdfbox.rendering.PageDrawerParameters;
import org.apache.pdfbox.rendering.RenderDestination;
import org.apache.poi.ddf.AbstractEscherOptRecord;
import org.apache.poi.ddf.EscherPropertyTypes;
import org.apache.poi.ddf.EscherSimpleProperty;
import org.apache.poi.hslf.usermodel.HSLFShape;
import org.apache.poi.hslf.usermodel.HSLFSlideShow;
import org.apache.poi.hssf.usermodel.HSSFPicture;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.openxml4j.opc.TargetMode;
import org.apache.poi.sl.usermodel.GroupShape;
import org.apache.poi.sl.usermodel.PictureShape;
import org.apache.poi.sl.usermodel.Shape;
import org.apache.poi.sl.usermodel.SlideShow;
import org.apache.poi.ss.usermodel.Picture;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xssf.usermodel.XSSFPicture;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.w3c.dom.Node;

import java.awt.Color;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.geom.Area;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipInputStream;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** Only visible page content and internally referenced picture shapes become image annotations. */
final class KnowledgeEmbeddedImages {
    @FunctionalInterface
    interface Sink {
        void accept(int chunkIndex, String jpegDataUrl, int ordinal, int total) throws Exception;
    }

    private static final int MIB = 1024 * 1024;
    private static final int MAX_SOURCE_BYTES = 16 * MIB;
    private static final int MAX_IMAGES = 64;
    private static final Set<String> FORMATS = Set.of("pdf", "doc", "docx", "ppt", "pptx", "xls", "xlsx");
    private static final Set<String> RASTER = Set.of("png", "jpeg", "gif", "bmp", "tiff");
    private final List<Entry> entries;
    private final List<Integer> indexes = new ArrayList<>();
    private final List<String> images = new ArrayList<>();
    private final Set<String> hashes = new HashSet<>();
    private final MessageDigest digest;
    private int expanded, examined, decoded, encoded;
    private long pixels;
    private int line = 1;

    private KnowledgeEmbeddedImages(List<Entry> entries) throws Exception {
        this.entries = entries;
        digest = MessageDigest.getInstance("SHA-256");
    }

    static boolean supports(String name) {
        return name != null && name.lastIndexOf('.') > 0 && FORMATS.contains(extension(name));
    }

    private static String extension(String name) {
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    static void extract(String name, byte[] original, List<Entry> entries, Sink sink) throws Exception {
        if (!supports(name) || entries.isEmpty()) return;
        if (original == null || original.length == 0) throw fail(422, "KNOWLEDGE_FILE_INVALID");
        if (original.length > KnowledgeEngine.MAX_FILE_BYTES || entries.size() > 2048) throw limit();
        var reader = new KnowledgeEmbeddedImages(entries);
        String ext = extension(name);
        try {
            if (ext.endsWith("x")) reader.archive(original);
            var input = new ByteArrayInputStream(original);
            switch (ext) {
                case "pdf" -> reader.pdf(original);
                case "docx" -> {
                    try (var document = new XWPFDocument(input)) {
                        reader.word(document.getDocument().getBody().getDomNode(),
                                document.getPackagePart(), false, 0);
                    }
                }
                case "doc" -> reader.word(input);
                case "xlsx", "xls" -> reader.workbook(input, ext.equals("xlsx"));
                case "pptx", "ppt" -> reader.slides(input, ext.equals("pptx"));
                default -> throw fail(422, "KNOWLEDGE_FILE_UNSUPPORTED");
            }
        } catch (Failure safe) {
            throw safe;
        } catch (Exception malformed) {
            throw fail(422, "KNOWLEDGE_FILE_INVALID");
        }
        // A budget or parser failure must not persist a partial collection or spend model quota.
        for (int i = 0; i < reader.images.size(); i++)
            sink.accept(reader.indexes.get(i), reader.images.get(i), i+1, reader.images.size());
    }

    private static Failure limit() {
        return fail(413, "KNOWLEDGE_IMAGE_LIMIT");
    }

    /** A hidden page never inherits a neighbouring page's citation. Lines are one-based. */
    private int nearest(int page, int row) {
        int best = -1, distance = Integer.MAX_VALUE;
        for (var entry : entries) {
            var chunk = entry.chunk();
            if (chunk.page() != page) continue;
            int delta = Math.max(0, Math.max(chunk.startLine() - row, row - chunk.endLine()));
            if (delta < distance) {
                best = chunk.index();
                distance = delta;
                if (delta == 0) break;
            }
        }
        return best;
    }

    private void examine(int depth) {
        if (depth > 128 || ++examined > 250_000) throw limit();
    }

    /** Bound every member, even a part that the document model would later ignore. */
    private void archive(byte[] original) throws IOException {
        var names = new HashSet<String>();
        int xml = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(original))) {
            var block = new byte[8192];
            for (var item = zip.getNextEntry(); item != null; item = zip.getNextEntry()) {
                String name = item.getName();
                if (names.size() >= 2048) throw limit();
                if (!names.add(name)) throw fail(422, "KNOWLEDGE_FILE_INVALID");
                boolean markup = name.endsWith(".xml") || name.endsWith(".rels");
                int size = 0;
                for (int n; (n = zip.read(block)) != -1;) {
                    size += n;
                    if (markup) xml += n;
                    if ((expanded += n) > 128 * MIB || xml > 32 * MIB || markup && size > 16 * MIB)
                        throw limit();
                }
            }
        }
    }

    private void dimensions(int width, int height) {
        long count = (long) width * height;
        if (width < 1 || height < 1 || width > 32768 || height > 32768
                || count > 40_000_000 || (pixels += count) > 160_000_000) throw limit();
    }

    private void raster(int index, byte[] bytes, Insets crop) throws IOException {
        if (index < 0 || bytes == null || bytes.length == 0) return;
        if (bytes.length > MAX_SOURCE_BYTES || (decoded += bytes.length) > 64 * MIB) throw limit();
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return;
            var reader = readers.next();
            try {
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!RASTER.contains(format)) return;
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                dimensions(width, height);
                if (crop == null || crop.left <= 0 && crop.top <= 0 && crop.right <= 0 && crop.bottom <= 0) {
                    emit(index, KnowledgePictures.prepare(bytes, "image/" + format, true));
                    return;
                }
                int left = inset(width, crop.left), top = inset(height, crop.top);
                int w = width - left - inset(width, crop.right);
                int h = height - top - inset(height, crop.bottom);
                if (w < 1 || h < 1) return;
                var params = reader.getDefaultReadParam();
                params.setSourceRegion(new Rectangle(left, top, w, h));
                int step = (Math.max(w, h) + 2047) / 2048;
                params.setSourceSubsampling(step, step, 0, 0);
                rendered(index, reader.read(0, params));
            } finally {
                reader.dispose();
            }
        }
    }

    private static int inset(int size, int value) {
        return (int) Math.ceil((double) size * Math.min(100_000, Math.max(value, 0)) / 100_000.0);
    }

    private void rendered(int index, BufferedImage image) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var stream = new MemoryCacheImageOutputStream(bytes)) {
            if (!ImageIO.write(image, "png", stream)) throw new IOException();
        }
        if (bytes.size() > MAX_SOURCE_BYTES) throw limit();
        emit(index, KnowledgePictures.prepare(bytes.toByteArray(), "image/png", true));
    }

    private void emit(int index, String jpeg) {
        String hash = HexFormat.of().formatHex(digest.digest(
                jpeg.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        if (!hashes.add(hash)) return;
        if (images.size() >= MAX_IMAGES || (encoded += jpeg.length()) > 32 * MIB) throw limit();
        indexes.add(index);
        images.add(jpeg);
    }

    private static String attr(Node element, String name) {
        if (element == null || !element.hasAttributes()) return "";
        var attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Node item = attributes.item(i);
            if (name.equals(item.getLocalName()) || name.equals(item.getNodeName()))
                return item.getNodeValue();
        }
        return "";
    }

    private static Node child(Node element, String name) {
        if (element == null) return null;
        for (var n = element.getFirstChild(); n != null; n = n.getNextSibling())
            if (name.equals(n.getLocalName())) return n;
        return null;
    }

    private static boolean on(Node property) {
        return property != null && !Set.of("0", "false", "off").contains(attr(property, "val"));
    }

    private static boolean hidden(Node node) {
        return hidden(node, 0);
    }

    private static boolean hidden(Node node, int depth) {
        if (node == null) return false;
        if (depth > 4) throw limit();
        String style = attr(node, "style").replace(" ", "").toLowerCase(Locale.ROOT);
        if (style.contains("visibility:hidden") || style.contains("display:none")) return true;
        if (Set.of("1", "true", "on").contains(attr(node, "hidden"))) return true;
        for (String name : List.of("docPr", "cNvPr", "nvPicPr", "nvGrpSpPr"))
            if (hidden(child(node, name), depth + 1)) return true;
        return false;
    }

    private static boolean hidden(AbstractEscherOptRecord record) {
        if (record == null) return false;
        var flags = record.lookup(EscherPropertyTypes.GROUPSHAPE__FLAGS);
        return flags instanceof EscherSimpleProperty flag && (flag.getPropertyValue() & 0x82) != 0;
    }

    private static int percent(Node node, String side) {
        String raw = attr(node, side);
        if (raw.isBlank()) return 0;
        if (!raw.endsWith("%")) return Integer.parseInt(raw);
        double number = Double.parseDouble(raw.substring(0, raw.length() - 1));
        if (!Double.isFinite(number)) throw limit();
        return (int) Math.ceil(number * 1000);
    }

    private static Insets clip(Node fill) {
        var rect = child(fill, "srcRect");
        if (rect == null) return null;
        return new Insets(percent(rect, "t"), percent(rect, "l"), percent(rect, "b"), percent(rect, "r"));
    }

    /** Resolve only a relationship owned by this precise document part, never an external URI. */
    private void internal(PackagePart owner, Node blip, int index) throws Exception {
        if (blip == null || index < 0 || !attr(blip, "link").isEmpty()) return;
        String id = attr(blip, "blip".equals(blip.getLocalName()) ? "embed" : "id");
        if (id.isBlank()) return;
        var relation = owner.getRelationship(id);
        if (relation == null || relation.getTargetMode() != TargetMode.INTERNAL
                || !relation.getRelationshipType().endsWith("/image")) return;
        var part = owner.getRelatedPart(relation);
        if (!part.getContentType().startsWith("image/")) return;
        try (var stream = part.getInputStream()) {
            raster(index, stream.readNBytes(MAX_SOURCE_BYTES + 1), clip(blip.getParentNode()));
        }
    }

    /** Match the document parser's paragraph and explicit line break numbering, including tables. */
    private void word(Node node, PackagePart owner, boolean excluded, int depth) throws Exception {
        examine(depth);
        String tag = node.getLocalName();
        if (tag == null) return;
        boolean word = node.getNamespaceURI() != null && node.getNamespaceURI().contains("wordprocessingml");
        boolean skip = excluded || word && Set.of("del", "moveFrom", "instrText").contains(tag);
        if (!skip && word && tag.equals("r")) {
            var style = child(node, "rPr");
            skip = on(child(style, "vanish")) || on(child(style, "webHidden"))
                    || on(child(style, "specVanish"));
        }
        if (!skip && Set.of("pic", "shape", "group", "inline", "anchor", "grpSp", "imagedata").contains(tag))
            skip = hidden(node);
        if (!skip && (tag.equals("blip") || tag.equals("imagedata"))) {
            internal(owner, node, nearest(0, line));
            return;
        }
        if (word && (tag.equals("br") || tag.equals("cr"))) line++;
        for (var item = node.getFirstChild(); item != null; item = item.getNextSibling()) {
            if (item.getNodeType() == Node.ELEMENT_NODE) word(item, owner, skip, depth + 1);
            else if (word && tag.equals("t") && item.getNodeValue() != null)
                line += (int) item.getNodeValue().chars().filter(c -> c == '\n').count();
        }
        if (word && tag.equals("p")) line++;
    }

    private void word(InputStream input) throws IOException {
        try (var document = new HWPFDocument(input)) {
            var range = document.getRange();
            var pictures = document.getPicturesTable();
            for (int i = 0; i < range.numParagraphs(); i++) {
                var paragraph = range.getParagraph(i);
                for (int j = 0; j < paragraph.numCharacterRuns(); j++) {
                    examine(0);
                    var run = paragraph.getCharacterRun(j);
                    if (run.isMarkedDeleted() || run.isVanished() || run.isFldVanished()
                            || !pictures.hasPicture(run)) continue;
                    var picture = pictures.extractPicture(run, false);
                    if (picture != null) raster(nearest(0, i + 1), picture.getRawContent(), null);
                }
            }
        }
    }

    private void workbook(InputStream input, boolean xml) throws Exception {
        try (Workbook book = xml ? new XSSFWorkbook(input) : new HSSFWorkbook(input)) {
            if (book.getNumberOfSheets() > 1000) throw limit();
            for (int i = 0; i < book.getNumberOfSheets(); i++) {
                if (book.isSheetHidden(i) || book.isSheetVeryHidden(i)) continue;
                var sheet = book.getSheetAt(i);
                var drawing = sheet.getDrawingPatriarch();
                if (drawing == null) continue;
                for (var shape : drawing) {
                    examine(0);
                    if (!(shape instanceof Picture picture)) continue;
                    var anchor = picture.getClientAnchor();
                    if (anchor == null || anchor.getRow1() < 0 || anchor.getCol1() < 0
                            || sheet.isColumnHidden(anchor.getCol1())) continue;
                    var row = sheet.getRow(anchor.getRow1());
                    if (row != null && row.getZeroHeight()) continue;
                    int index = nearest(i + 1, anchor.getRow1() + 1);
                    if (index < 0) continue;
                    if (picture instanceof XSSFPicture modern) {
                        var node = modern.getCTPicture().getDomNode();
                        if (!hidden(node)) internal(modern.getDrawing().getPackagePart(),
                                child(child(node, "blipFill"), "blip"), index);
                    } else if (picture instanceof HSSFPicture legacy && legacy.getPictureIndex() > 0
                            && !hidden(legacy.getOptRecord()) && legacy.getPictureData() != null) {
                        raster(index, legacy.getPictureData().getData(), null);
                    }
                }
            }
        }
    }

    private void slides(InputStream input, boolean xml) throws Exception {
        try (SlideShow<?, ?> deck = xml ? new XMLSlideShow(input) : new HSLFSlideShow(input)) {
            var slides = deck.getSlides();
            if (slides.size() > 1000) throw limit();
            var page = new Rectangle(deck.getPageSize());
            for (int i = 0; i < slides.size(); i++) {
                var slide = slides.get(i);
                if (slide.isHidden()) continue;
                int index = nearest(i + 1, 1);
                if (index < 0) continue;
                for (var shape : slide.getShapes()) slideImage(shape, index, page, 0);
            }
        }
    }

    private void slideImage(Shape<?, ?> shape, int index, Rectangle page, int depth) throws Exception {
        examine(depth);
        if (depth > 16) throw limit();
        if (shape instanceof XSLFShape xml && hidden(xml.getXmlObject().getDomNode())) return;
        if (shape instanceof HSLFShape binary && hidden(binary.getEscherOptRecord())) return;
        if (shape instanceof GroupShape<?, ?> group) {
            for (var nested : group.getShapes()) slideImage(nested, index, page, depth + 1);
        } else if (shape instanceof PictureShape<?, ?> picture) {
            var bounds = picture.getAnchor();
            if (bounds == null || bounds.isEmpty() || depth == 0 && !page.intersects(bounds)) return;
            if (picture instanceof XSLFPictureShape modern) {
                if (modern.isExternalLinkedPicture()) return;
                var fill = child(modern.getXmlObject().getDomNode(), "blipFill");
                internal(modern.getSheet().getPackagePart(), child(fill, "blip"), index);
            } else {
                var data = picture.getPictureData();
                if (data != null && RASTER.contains(data.getType().name().toLowerCase(Locale.ROOT)))
                    raster(index, data.getData(), picture.getClipping());
            }
        }
    }

    private void pdf(byte[] data) throws IOException {
        try (var document = Loader.loadPDF(data)) {
            if (document.isEncrypted()) throw fail(422, "KNOWLEDGE_FILE_ENCRYPTED");
            if (document.getNumberOfPages() > 1000) throw limit();
            var renderer = new VisiblePage(document);
            int number = 0;
            for (var page : document.getPages()) {
                int index = nearest(++number, 1);
                if (index < 0 || !mayDrawPictures(page)) continue;
                String placeholder = "[第 " + number + " 页图片]";
                boolean scan = false;
                for (var entry : entries)
                    if (entry.chunk().page() == number && placeholder.equals(entry.chunk().text())) scan = true;
                renderer.capture(page, number - 1, index, scan);
            }
        }
    }

    /** Count decompressed page instructions before rendering. Text-only pages need no raster. */
    private boolean mayDrawPictures(PDPage page) throws IOException {
        boolean draws = false;
        for (var streams = page.getContentStreams(); streams.hasNext();) {
            var stream = streams.next();
            if (stream.getCOSObject().containsKey(COSName.F)) return false;
            draws |= inspectStream(stream.createInputStream());
        }
        return draws;
    }

    private boolean inspectStream(InputStream content) throws IOException {
        boolean draws = false;
        try (content) {
            int previous = -1;
            byte[] block = new byte[8192];
            for (int n; (n = content.read(block)) != -1;) {
                if ((expanded += n) > 128 * MIB) throw limit();
                if (draws) continue;
                for (int i = 0; i < n; i++) {
                    if (previous == 'D' && block[i] == 'o' || previous == 'B' && block[i] == 'I') {
                        draws = true;
                        break;
                    }
                    previous = block[i];
                }
            }
        }
        return draws;
    }

    /**
     * Record actual paint operations and crop the final visible pixels. Pulling raw PDF resources
     * would include unused images, optional layers, masked pixels and content beneath redactions.
     */
    private final class VisiblePage extends PDFRenderer {
        private final Set<Rectangle> boxes = new LinkedHashSet<>();
        private BufferedImage canvas;
        private int forms;
        private long renderedPixels;

        VisiblePage(PDDocument document) {
            super(document);
            setSubsamplingAllowed(true);
            setAnnotationsFilter(annotation -> false);
        }

        void capture(PDPage page, int pageIndex, int chunkIndex, boolean scan) throws IOException {
            var box = page.getCropBox();
            float w = box.getWidth(), h = box.getHeight();
            if (!Float.isFinite(w) || !Float.isFinite(h) || w <= 0 || h <= 0) throw limit();
            float scale = Math.min(3f, 2048f / Math.max(w, h));
            int width = (int) Math.ceil(w * scale), height = (int) Math.ceil(h * scale);
            if (width < 1 || height < 1 || (renderedPixels += (long) width * height) > 320_000_000)
                throw limit();
            boolean rotated = page.getRotation() == 90 || page.getRotation() == 270;
            boxes.clear();
            canvas = new BufferedImage(rotated ? height : width, rotated ? width : height,
                    BufferedImage.TYPE_INT_RGB);
            var graphics = canvas.createGraphics();
            try {
                graphics.setBackground(Color.WHITE);
                renderPageToGraphics(pageIndex, graphics, scale, scale, RenderDestination.VIEW);
                if (boxes.isEmpty()) return;
                if (scan) rendered(chunkIndex, canvas);
                else for (Rectangle area : boxes)
                    rendered(chunkIndex, canvas.getSubimage(area.x, area.y, area.width, area.height));
            } finally {
                graphics.dispose();
                canvas.flush();
                canvas = null;
            }
        }

        @Override
        protected PageDrawer createPageDrawer(PageDrawerParameters parameters) throws IOException {
            return new PageDrawer(parameters) {
                @Override
                public void showForm(PDFormXObject form) throws IOException {
                    if (form.getCOSObject().containsKey(COSName.F)) return;
                    if (++forms > 16) throw limit();
                    try {
                        inspectStream(form.getContents());
                        super.showForm(form);
                    } finally {
                        forms--;
                    }
                }

                @Override
                public void drawImage(PDImage image) throws IOException {
                    if (getGraphicsState().getNonStrokeAlphaConstant() == 0) return;
                    if (image instanceof PDImageXObject object) {
                        if (object.getCOSObject().containsKey(COSName.F)) return;
                        if (object.getCOSObject().getInt(COSName.LENGTH) > MAX_SOURCE_BYTES) throw limit();
                        for (var key : List.of(COSName.MASK, COSName.SMASK)) {
                            var mask = object.getCOSObject().getCOSDictionary(key);
                            if (mask == null) continue;
                            if (mask.containsKey(COSName.F)) return;
                            dimensions(mask.getInt(COSName.WIDTH), mask.getInt(COSName.HEIGHT));
                        }
                    }
                    var state = getGraphicsState();
                    var transform = state.getCurrentTransformationMatrix().createAffineTransform();
                    var painted = new Area(transform.createTransformedShape(new Rectangle2D.Double(0, 0, 1, 1)));
                    if (state.getCurrentClippingPath() != null) painted.intersect(state.getCurrentClippingPath());
                    var bounds = getGraphics().getTransform().createTransformedShape(painted).getBounds()
                            .intersection(new Rectangle(canvas.getWidth(), canvas.getHeight()));
                    if (bounds.isEmpty()) return;
                    dimensions(image.getWidth(), image.getHeight());
                    long before = fingerprint(bounds);
                    super.drawImage(image);
                    if (before != fingerprint(bounds) && boxes.add(bounds) && boxes.size() > 512) throw limit();
                }
            };
        }

        private long fingerprint(Rectangle region) {
            var pixels = ((DataBufferInt) canvas.getRaster().getDataBuffer()).getData();
            long value = 1L;
            for (int y = region.y; y < region.y + region.height; y++) {
                int start = y * canvas.getWidth() + region.x;
                for (int i = start; i < start + region.width; i++) value = 31L * value + pixels[i];
            }
            return value;
        }
    }
}
