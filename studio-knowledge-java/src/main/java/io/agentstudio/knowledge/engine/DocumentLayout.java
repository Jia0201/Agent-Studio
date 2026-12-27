package io.agentstudio.knowledge.engine;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** Source lines include paragraphs inside a table cell. */
final class DocumentLayout {
    record TableRow(int end, boolean first) {}
    record Heading(int level, String title) {}

    final java.util.BitSet headers = new java.util.BitSet();
    final Map<Integer, Integer> levels = new HashMap<>();
    final Map<Integer, TableRow> rows = new HashMap<>();

    private static final Pattern MARKDOWN = Pattern.compile("^(#{1,6})\\s+(.+)$");
    private static final Pattern CHINESE = Pattern.compile("^第[一二三四五六七八九十百千万〇零0-9]{1,12}([章节篇部]).*$");
    private static final Pattern NUMBERED = Pattern.compile("^(\\d{1,3}(?:\\.\\d{1,3}){0,5})[.、]?\\s+\\S.*$");
    private static final Pattern STYLE = Pattern.compile("(?i)^(?:heading|标题)\\s*([1-6])$");
    private static final Pattern DIVIDER = Pattern.compile("^\\|?\\s*:?-{2,}:?\\s*(?:\\|\\s*:?-{2,}:?\\s*)++\\|?$");

    void style(int line, String value) {
        if (value == null) return;
        var match = STYLE.matcher(value.strip());
        if (match.matches()) levels.put(line, Integer.parseInt(match.group(1)));
    }

    Heading heading(int line, String value, boolean hierarchy) {
        if (value.isBlank() || value.length() > 200) return null;
        if (hierarchy && levels.containsKey(line)) return new Heading(levels.get(line), value);
        var markdown = MARKDOWN.matcher(value);
        if (markdown.matches()) return new Heading(markdown.group(1).length(), markdown.group(2).strip());
        var chinese = CHINESE.matcher(value);
        if (chinese.matches()) return new Heading(chinese.group(1).equals("节") ? 2 : 1, value);
        if (hierarchy) {
            var numbered = NUMBERED.matcher(value);
            if (numbered.matches()) return new Heading((int) numbered.group(1).chars().filter(c -> c == '.').count() + 1, value);
        }
        return null;
    }

    static boolean divider(String line) {
        return line.indexOf('|') >= 0 && DIVIDER.matcher(line.strip()).matches();
    }

    static String fence(String line) {
        return line.startsWith("~~~") || line.startsWith("```") ? line.substring(0, 3) : "";
    }

    // Require the Markdown alignment row, or consecutive rows of tab-separated cells.
    void detectTables(String text) {
        int number = 0, tabStart = 0;
        String before = "", fence = "";
        boolean inTable = false;
        for (var it = text.lines().iterator(); it.hasNext();) {
            String line = it.next().strip();
            number++;
            String marker = fence(line);
            if (!marker.isEmpty()) {
                if (fence.isEmpty()) fence = marker;
                else if (marker.equals(fence)) fence = "";
                line = "";
            }
            if (!fence.isEmpty()) line = "";
            inTable = inTable && line.indexOf('|') >= 0;
            if (before.indexOf('|') >= 0 && divider(line)) {
                headers.set(number - 1);
                headers.set(number);
                rows.put(number - 1, new TableRow(number - 1, true));
                inTable = true;
            }
            if (inTable) rows.put(number, new TableRow(number, false));
            if (line.indexOf('\t') > 0 && !inTable) {
                if (tabStart == 0) tabStart = number;
                else {
                    if (number == tabStart + 1) rows.put(tabStart, new TableRow(tabStart, true));
                    rows.put(number, new TableRow(number, false));
                }
            } else tabStart = 0;
            before = line;
        }
    }
}
