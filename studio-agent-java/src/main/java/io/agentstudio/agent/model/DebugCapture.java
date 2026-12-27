package io.agentstudio.agent.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.CompletionResult;
import io.agentstudio.agent.runtime.support.SessionCall;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/** A bounded, opt-in transcript for a single personal debug run. Never capture transport headers. */
public final class DebugCapture {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int LIMIT = 16_000;
    private static final String HIDDEN = "[REDACTED]";
    private static final List<String> REQUEST_FIELDS = List.of(
            "model", "stream", "temperature", "top_p", "max_tokens", "tools", "tool_choice");
    private static final List<String> MESSAGE_FIELDS = List.of(
            "role", "content", "name", "tool_calls", "tool_call_id");
    private static final Pattern SIGNED = Pattern.compile(
            "(?i)(?:signature|\\bsig|credential|access[-_]?key[-_]?id|signed[-_]?url|security[-_]?token|\\bpwd)"
                    + "[\\s\"'\\\\]*(?:=|:|%3[ad])");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)-----BEGIN [^\\n]*PRIVATE KEY-----|(?:authorization|cookie|(?:api|access|private|secret)[-_. ]?key"
                    + "|password|passwd|secret|token|密钥|密码|口令|令牌|验证码|[?&]key|\\bkey)[\\s\"'\\\\]*(?:[:=：]|为|是|is\\b)"
                    + "|(?:bearer|basic)\\s+\\S+|(?<![A-Za-z0-9])(?:sk-|asv2_|AIza|gh[pousr]_|github_pat_|AKIA|xox[baprs]-)[A-Za-z0-9_.-]{8,}"
                    + "|eyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+|://[^/\\s?#@]+@|<(?i:think|thinking|reasoning|analysis)\\b|data:[^,\\s]+;base64,");
    private static final Pattern PII = Pattern.compile(
            "(?i)(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"
                    + "|(?<!\\d)(?:\\d[ -]?){12,18}\\d[Xx]?(?!\\d)"
                    + "|(?<!\\d)(?:\\+?86[ -]?)?1[3-9]\\d[ -]?\\d{4}[ -]?\\d{4}(?!\\d)");
    private static final Pattern PRIVATE_FIELD = Pattern.compile(
            "(?i).*?(?:signature|signed[-_]?url|credential|pwd|api[-_. ]?key|password|passwd|authorization|secret|cookie|(?:access|private)[-_. ]?key|token(?!s\\b)|reasoning|thinking|base64|密钥|密码|令牌|口令|验证码).*|key|sig");
    private final boolean enabled;
    private final boolean pii;
    private int remaining = 262144;

    public DebugCapture(boolean enabled, boolean pii) {
        this.enabled = enabled;
        this.pii = pii;
    }

    // Distinct transports for execution and role calls, even if both use the same model.
    private static final class Snapshot {
        DebugCapture capture;
        ObjectNode fields;
    }

    private static Snapshot slot(SessionCall call) {
        return call.attachment(Snapshot.class, Snapshot::new, ignored -> {});
    }

    public void begin(SessionCall call) {
        if (!enabled) return;
        Snapshot snapshot = slot(call);
        snapshot.capture = this;
        snapshot.fields = JSON.createObjectNode();
    }

    static void request(SessionCall call, JsonNode body, String key) {
        var s = slot(call);
        if (s.capture == null) return;
        var allowed = JSON.createObjectNode();
        for (String name : REQUEST_FIELDS) if (body.has(name)) allowed.set(name, body.get(name));
        var messages = allowed.putArray("messages");
        for (var source : body.path("messages")) {
            var message = messages.addObject();
            for (String name : MESSAGE_FIELDS) if (source.has(name)) message.set(name, source.get(name));
        }
        s.capture.save(s.fields, "model", body.path("model").asText(), key);
        s.capture.save(s.fields, "request", allowed, key);
    }

    static CompletionResult response(SessionCall call, CompletionResult value, String key) {
        var s = slot(call);
        if (s.capture != null) {
            var output = JSON.createObjectNode().put("text", value.text()).put("finishReason", value.finishReason());
            try {
                output.set("toolCalls", JSON.valueToTree(value.toolCalls()));
                s.capture.save(s.fields, "response", output, key);
            } catch (IllegalArgumentException invalid) {
                s.fields.put("response", HIDDEN);
            }
        }
        return value;
    }

    public void finish(SessionCall call, ObjectNode event) {
        if (!enabled) return;
        var s = slot(call);
        if (s.capture == this && !s.fields.isEmpty()) event.set("debugDetails", s.fields);
        s.capture = null;
        s.fields = null;
    }

    public void field(ObjectNode event, String field, Object value) {
        if (enabled && value != null) save(event.withObjectProperty("debugDetails"), field, value, null);
    }

    // Per-value scope only. Never cache a model credential or its encodings on the session.
    private final class Filter {
        private final List<String> forms;
        private int budget = 262144;

        Filter(String key) {
            if (key == null || key.isBlank()) {
                forms = List.of();
                return;
            }
            var bytes = key.getBytes(StandardCharsets.UTF_8);
            forms = List.of(key, URLEncoder.encode(key, StandardCharsets.UTF_8),
                    Base64.getEncoder().withoutPadding().encodeToString(bytes),
                    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
        }

        String clean(String text) {
            budget -= text.length();
            if (budget < 0 || text.contains("_studioModelPins")) return HIDDEN;
            for (String form : forms) text = text.replace(form, HIDDEN);
            if (SECRET.matcher(text).find() || SIGNED.matcher(text).find()) return HIDDEN;
            return pii ? PII.matcher(text).replaceAll(HIDDEN) : text;
        }

        JsonNode sanitized(JsonNode value, int depth) {
            if (depth > 32 || --budget < 0) return JSON.getNodeFactory().textNode(HIDDEN);
            if (value.isObject()) {
                var copy = JSON.createObjectNode();
                var entries = value.fields();
                while (entries.hasNext() && budget >= 0) {
                    var e = entries.next();
                    if ("_studioModelPins".equals(e.getKey())) continue;
                    String name = clean(e.getKey());
                    if (PRIVATE_FIELD.matcher(name).matches() || HIDDEN.equals(name)) copy.put(name, HIDDEN);
                    else copy.set(name, sanitized(e.getValue(), depth + 1));
                }
                return copy;
            }
            if (value.isArray()) {
                var copy = JSON.createArrayNode();
                for (var item : value) {
                    copy.add(sanitized(item, depth + 1));
                    if (budget < 0) break;
                }
                return copy;
            }
            if (value.isTextual()) return JSON.getNodeFactory().textNode(clean(value.textValue()));
            if (value.isBinary() || (pii && value.isIntegralNumber() && PII.matcher(value.asText()).matches()))
                return JSON.getNodeFactory().textNode(HIDDEN);
            return value;
        }
    }

    private void save(ObjectNode out, String name, Object value, String key) {
        try {
            if (remaining <= 0) { out.put(name + "Truncated", true); return; }
            var filter = new Filter(key);
            String text = value instanceof JsonNode node
                    ? filter.sanitized(node, 0).toString() : filter.clean(value.toString());
            if (filter.budget < 0) out.put(name + "Truncated", true);
            int size = Math.min(remaining, LIMIT);
            if (text.length() > size) {
                if (Character.isHighSurrogate(text.charAt(size - 1))) size--;
                text = text.substring(0, size);
                out.put(name + "Truncated", true);
            }
            remaining -= text.length();
            out.put(name, text);
        } catch (RuntimeException invalid) {
            out.put(name, HIDDEN);
        }
    }
}
