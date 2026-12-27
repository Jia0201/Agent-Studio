package io.agentstudio.platform.commons.logging;

import java.util.regex.Pattern;

/** Filter complete public text before building a history title, Debug replay or trace excerpt. */
public final class ObservationText {
    private static final Pattern PRIVATE_BLOCK = Pattern.compile(
            "(?i)</?(?:think|thinking|reasoning|analysis|tool_call|tool_result)\\b");
    private static final Pattern CREDENTIAL = Pattern.compile(
            "(?i)-----BEGIN [^\\n]*PRIVATE KEY-----|(?:authorization|cookie|(?:api|access|private)[-_. ]?key"
                    + "|password|passwd|secret|token|密钥|密码|口令|令牌|验证码|[?&]key)[\\s\"']*(?:[:=：]|为|是|is\\b)"
                    + "|(?:bearer|basic)\\s+\\S+"
                    + "|(?<![A-Za-z0-9])(?:sk-|asv2_|AIza|gh[pousr]_|github_pat_|AKIA|xox[baprs]-)[A-Za-z0-9_.-]{8,}"
                    + "|eyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+|://[^/\\s?#@]+@");
    private static final Pattern PII = Pattern.compile(
            "(?i)(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"
                    + "|(?<!\\d)(?:\\d[ -]?){12,18}\\d[Xx]?(?!\\d)"
                    + "|(?<!\\d)(?:\\+?86[ -]?)?1[3-9]\\d[ -]?\\d{4}[ -]?\\d{4}(?!\\d)");

    private ObservationText() {}

    /** Protocol IDs and counters can be long decimal strings. They are not phone numbers. */
    public static String metadata(String text) {
        if (text == null || text.isBlank() || PRIVATE_BLOCK.matcher(text).find()) return "";
        return CREDENTIAL.matcher(text).find() ? "[REDACTED]" : text;
    }

    public static String filter(String text) {
        return PII.matcher(metadata(text)).replaceAll("[REDACTED]");
    }

    public static String title(String input, int limit, String fallback) {
        String title = filter(input).replaceAll("[\\s\\p{Cntrl}]+", " ").strip();
        if (title.isEmpty()) return fallback;
        int count = Math.min(limit, title.codePointCount(0, title.length()));
        return title.substring(0, title.offsetByCodePoints(0, count));
    }
}
