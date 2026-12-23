package io.agentstudio.observability.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Defense-in-depth credential & PII redactor compliant with spce/17.
 * Credential masking is ALWAYS enforced regardless of redactPii or debug settings.
 */
@Service
public class RedactionService {
    public static final String REDACTED = "[REDACTED]";

    private static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(?:apikey|authorization|password|passwd|secret|accesstoken|refreshtoken|sessiontoken|authtoken|apitoken|privatekey|cookie|accesskey|^token$)");

    private static final List<NamedPattern> ALWAYS_CREDENTIAL_PATTERNS = List.of(
            new NamedPattern("api_key", Pattern.compile("\\bsk-(?:proj-|ant-)?[A-Za-z0-9_.-]{10,}")),
            new NamedPattern("google_key", Pattern.compile("\\bAIza[0-9A-Za-z_-]{20,}")),
            new NamedPattern("github_token", Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{20,}")),
            new NamedPattern("jwt", Pattern.compile("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}")),
            new NamedPattern("auth_header", Pattern.compile("(?i)\\b(?:Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]{8,}")),
            new NamedPattern("private_key", Pattern.compile("-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----")),
            new NamedPattern("url_creds", Pattern.compile("(?i)(https?://)[^/\\s?#@]+@")));

    private static final Pattern INLINE_CREDENTIAL = Pattern.compile(
            "(?i)((?:\\b|_)(?:api[-_. ]?key|access[-_. ]?token|password|passwd|secret|token)|[?&]key)([\"']?\\s*[:=]\\s*[\"']?)([^\\s\"',;&{}\\[\\]]+)");

    // Free text may contain whole headers, multiline keys or quoted configuration values.
    // A partial substitution is not safe for these forms. Drop the entire affected field.
    private static final Pattern PRIVATE_TURN = Pattern.compile(
            "(?i)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----|\\b(?:bearer|basic)\\s+\\S+|(?<![a-z0-9])(?:asv2_|github_pat_|AKIA|xox[baprs]-)[a-z0-9_-]{8,}"
            + "|(?:authorization|cookie|(?:api|access|private)[-_. ]?key|passwd|password|secret|token|密码|口令|密钥|令牌|验证码|[?&]key)"
            + "[\\s\"']*(?:[:=：]|为|是|is\\b)|\\b[a-z][a-z0-9+.-]{0,31}://[^\\s/@:]*:[^\\s/@]+@");

    public String turnPreview(String text, int maxChars) {
        if (text == null || text.isBlank() || maxChars < 1) return null;
        String value = PRIVATE_TURN.matcher(text).find() ? REDACTED : redactString(text, true).value();
        if (value.length() <= maxChars) return value;
        int end = maxChars - 1;
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end) + "…";
    }

    private static final List<NamedPattern> PII_PATTERNS = List.of(
            new NamedPattern("email", Pattern.compile("(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")),
            new NamedPattern("cn_mobile", Pattern.compile("(?<!\\d)(?:\\+?86[ -]?)?1[3-9]\\d[ -]?\\d{4}[ -]?\\d{4}(?!\\d)")),
            new NamedPattern("cn_id", Pattern.compile("(?<!\\d)[1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[0-9Xx](?!\\d)")),
            new NamedPattern("card", Pattern.compile("(?<!\\d)(?:\\d[ -]*?){13,19}(?!\\d)")));

    private final ObjectMapper objectMapper;

    public RedactionService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record RedactionResult<T>(T value, int hits) {}

    public RedactionResult<String> redactString(String input, boolean redactPii) {
        if (input == null || input.isEmpty()) {
            return new RedactionResult<>(input, 0);
        }
        String current = input;
        int hits = 0;

        for (NamedPattern np : ALWAYS_CREDENTIAL_PATTERNS) {
            Matcher m = np.pattern.matcher(current);
            if ("url_creds".equals(np.name)) {
                StringBuffer sb = new StringBuffer();
                while (m.find()) {
                    hits++;
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + REDACTED + "@"));
                }
                m.appendTail(sb);
                current = sb.toString();
            } else {
                StringBuffer sb = new StringBuffer();
                while (m.find()) {
                    hits++;
                    m.appendReplacement(sb, REDACTED);
                }
                m.appendTail(sb);
                current = sb.toString();
            }
        }

        Matcher inline = INLINE_CREDENTIAL.matcher(current);
        StringBuffer inlineBuf = new StringBuffer();
        while (inline.find()) {
            hits++;
            inline.appendReplacement(inlineBuf, Matcher.quoteReplacement(inline.group(1) + inline.group(2) + REDACTED));
        }
        inline.appendTail(inlineBuf);
        current = inlineBuf.toString();

        if (redactPii) {
            for (NamedPattern np : PII_PATTERNS) {
                if ("email".equals(np.name) && current.indexOf('@') < 0) continue;
                Matcher m = np.pattern.matcher(current);
                StringBuffer sb = new StringBuffer();
                while (m.find()) {
                    hits++;
                    m.appendReplacement(sb, "[REDACTED_" + np.name.toUpperCase(Locale.ROOT) + "]");
                }
                m.appendTail(sb);
                current = sb.toString();
            }
        }
        return new RedactionResult<>(current, hits);
    }

    @SuppressWarnings("unchecked")
    public RedactionResult<Object> redactObject(Object value, boolean redactPii) {
        if (value == null) {
            return new RedactionResult<>(null, 0);
        }
        if (value instanceof String s) {
            RedactionResult<String> r = redactString(s, redactPii);
            return new RedactionResult<>(r.value(), r.hits());
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            int hits = 0;
            for (Object item : list) {
                RedactionResult<Object> r = redactObject(item, redactPii);
                out.add(r.value());
                hits += r.hits();
            }
            return new RedactionResult<>(out, hits);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            int hits = 0;
            Object pairName = map.containsKey("key") ? map.get("key") : map.get("name");
            boolean sensitivePair = pairName instanceof String s && isSensitiveKey(s);
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String rawKey = String.valueOf(entry.getKey());
                RedactionResult<String> cleanKey = redactString(rawKey, false);
                hits += cleanKey.hits();
                if (isSensitiveKey(rawKey) || (sensitivePair && "value".equals(rawKey))) {
                    out.put(cleanKey.value(), REDACTED);
                    hits++;
                } else {
                    RedactionResult<Object> r = redactObject(entry.getValue(), redactPii);
                    out.put(cleanKey.value(), r.value());
                    hits += r.hits();
                }
            }
            return new RedactionResult<>(out, hits);
        }
        return new RedactionResult<>(value, 0);
    }

    @SuppressWarnings("unchecked")
    public RedactionResult<Map<String, Object>> redactMap(Map<String, Object> map, boolean redactPii) {
        if (map == null || map.isEmpty()) {
            return new RedactionResult<>(new LinkedHashMap<>(), 0);
        }
        RedactionResult<Object> r = redactObject(map, redactPii);
        return new RedactionResult<>((Map<String, Object>) r.value(), r.hits());
    }

    public RedactionResult<String> boundedPreview(Object value, int maxChars, boolean redactPii) {
        if (value == null) {
            return new RedactionResult<>(null, 0);
        }
        String text;
        if (value instanceof String s) {
            text = s;
        } else {
            try {
                text = objectMapper.writeValueAsString(value);
            } catch (Exception e) {
                text = String.valueOf(value);
            }
        }
        if (text.isEmpty()) {
            return new RedactionResult<>(null, 0);
        }
        RedactionResult<String> clean = redactString(text, redactPii);
        String out = clean.value();
        if (maxChars > 0 && out.length() > maxChars) {
            out = out.substring(0, maxChars) + "...[truncated]";
        }
        return new RedactionResult<>(out, clean.hits());
    }

    public static boolean isSensitiveKey(String key) {
        if (key == null) {
            return false;
        }
        String compact = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return SENSITIVE_KEY.matcher(compact).find();
    }

    private record NamedPattern(String name, Pattern pattern) {}
}
