package io.agentstudio.platform.knowledge.engine;

import io.agentstudio.platform.knowledge.engine.KnowledgeEngine.Chunk;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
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
    private static final int MAX_TEXT = 2048 * 800;
    private static final String INVALID = "KNOWLEDGE_FILE_INVALID";
    private static final String ENCRYPTED = "KNOWLEDGE_FILE_ENCRYPTED";
    private static final String EMPTY = "KNOWLEDGE_FILE_EMPTY";
    private static final String INDEX_LIMIT = "KNOWLEDGE_INDEX_LIMIT";
    private static final Pattern HEADING =
            Pattern.compile("^(?:#{1,6}\\s+(.+)|(第[一二三四五六七八九十百千万〇零0-9]{1,12}[章节篇部].*))$");
    private final List<Chunk> chunks = new ArrayList<>();
    private final StringBuilder buffer = new StringBuilder();
    private int page, first, last;
    private String heading = "";

    private KnowledgeParser() {}

    static List<Chunk> parse(String name, byte[] data) {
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
        KnowledgeParser parser = new KnowledgeParser();
        String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (!name.contains(".")) throw new IllegalArgumentException("KNOWLEDGE_FILE_UNSUPPORTED");
        try {
            switch (ext) {
                case "md", "markdown", "txt", "csv" ->
                        parser.append(utf8Text(data), 0, !ext.equals("csv"));
                case "docx" -> parser.append(docx(data), 0, true);
                case "pdf" -> parser.pdf(data);
                default -> throw new IllegalArgumentException("KNOWLEDGE_FILE_UNSUPPORTED");
            }
        } catch (InvalidPasswordException e) {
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

    private static IllegalArgumentException indexLimit() {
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

    private void append(String text, int page, boolean detectHeadings) {
        this.page = page;
        if (text.length() > MAX_TEXT) throw indexLimit();
        if (text.chars().anyMatch(cp -> Character.isISOControl(cp) && !Character.isWhitespace(cp)))
            throw new IllegalArgumentException(INVALID);
        // Physical lines, including empty lines, count toward source coordinates.
        var lines = text.lines().iterator();
        for (int number = 1; lines.hasNext(); number++) {
            String line = lines.next();
            if (detectHeadings && line.length() <= 200) {
                Matcher match = HEADING.matcher(line.strip());
                if (match.matches()) {
                    flush();
                    heading = (match.group(1) == null ? match.group(2) : match.group(1)).strip();
                }
            }
            if (line.isBlank() && buffer.length() >= 400) flush();
            if (buffer.length() + 1 + line.length() > 800) flush();
            int offset = 0;
            while (line.length() - offset > 800) {
                int stop = offset + 800;
                if (Character.isHighSurrogate(line.charAt(stop - 1))) stop--;
                // Prefer a sentence boundary but never overlap text used for script analytics.
                for (int j = stop - 1; j >= offset + 500; j--) {
                    if ("。！？；.!?;".indexOf(line.charAt(j)) >= 0) {
                        stop = j + 1;
                        break;
                    }
                }
                part(line.substring(offset, stop), number);
                flush();
                offset = stop;
            }
            part(line.substring(offset), number);
        }
        flush();
    }

    private void part(String line, int number) {
        if (buffer.isEmpty()) {
            if (line.isBlank()) return;
            first = number;
        } else buffer.append('\n');
        last = number;
        buffer.append(line);
    }

    private void flush() {
        if (buffer.isEmpty()) return;
        if (chunks.size() >= 2048) throw indexLimit();
        chunks.add(new Chunk(chunks.size(), page, first, last, heading, buffer.toString()));
        buffer.setLength(0);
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
                            KnowledgeParser.this.append(
                                    pageText.toString(), getCurrentPageNo(), true);
                            pageText.getBuffer().setLength(0);
                            pageCharacters = 0;
                        }
                    };
            stripper.setSortByPosition(true);
            stripper.setLineSeparator("\n");
            stripper.setPageEnd("");
            stripper.writeText(document, pageText);
        }
    }

    private static String docx(byte[] data) throws IOException, XMLStreamException {
        byte[] document = null;
        // Count every entry, including unused resources. Never materialize archive paths on disk.
        try (var zip = new ZipInputStream(new ByteArrayInputStream(data))) {
            int count = 0, expanded = 0;
            byte[] block = new byte[8192];
            for (ZipEntry item; (item = zip.getNextEntry()) != null; ) {
                if (++count > 2048) throw indexLimit();
                boolean main = item.getName().equals("word/document.xml");
                if (main && document != null) throw new IllegalArgumentException(INVALID);
                ByteArrayOutputStream output = main ? new ByteArrayOutputStream() : null;
                for (int n; (n = zip.read(block)) != -1; ) {
                    expanded += n;
                    if (expanded > MAX_DOCX_EXPANDED || (main && output.size() + n > MAX_DOCX_XML))
                        throw indexLimit();
                    if (main) output.write(block, 0, n);
                }
                if (main) document = output.toByteArray();
            }
        }
        if (document == null) throw new IllegalArgumentException(INVALID);
        return wordText(document);
    }

    private static String wordText(byte[] xml) throws XMLStreamException {
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        var reader = factory.createXMLStreamReader(new ByteArrayInputStream(xml));
        var text = new StringBuilder();
        int depth = 0;
        boolean inBody = false, inText = false;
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
                    if (word) {
                        switch (tag) {
                            case "body" -> inBody = start;
                            case "t" -> inText = start;
                            case "p" -> {
                                if (inBody && !start) text.append('\n');
                            }
                            case "br", "cr" -> {
                                if (inBody && start) text.append('\n');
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
                        && (event == XMLStreamConstants.CHARACTERS
                                || event == XMLStreamConstants.CDATA))
                    text.append(reader.getText());
                if (text.length() > MAX_TEXT) throw indexLimit();
            }
        } finally {
            reader.close();
        }
        return text.toString();
    }
}
