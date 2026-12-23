package io.agentstudio.mcp.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Wire-level field validation and safe results for the management API and HTTP adapter. */
public final class ToolPayloads {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern TOOL_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,79}");

    private ToolPayloads() {}

    public static boolean validToolName(String value) {
        return value != null && TOOL_NAME.matcher(value).matches();
    }

    public static void fields(JsonNode n, String... allowed) {
        if (n == null || !n.isObject()) throw new McpFailure("INVALID_MANAGEMENT_REQUEST");
        var permitted = Set.of(allowed);
        n.fieldNames()
                .forEachRemaining(
                        k -> {
                            if (!permitted.contains(k))
                                throw new McpFailure("INVALID_MANAGEMENT_REQUEST");
                        });
    }

    public static JsonNode redact(JsonNode input) {
        return redact(input, 0);
    }

    private static JsonNode redact(JsonNode input, int depth) {
        if (depth > 48) return JSON.getNodeFactory().textNode("[REDACTED]");
        if (input.isObject()) {
            var out = JSON.createObjectNode();
            input.fields()
                    .forEachRemaining(
                            e -> {
                                String key =
                                        e.getKey().toLowerCase(Locale.ROOT).replaceAll("[_-]", "");
                                out.set(
                                        e.getKey(),
                                        key.matches(
                                                        ".*(password|secret|token|authorization|apikey|credential).*")
                                                ? JSON.getNodeFactory().textNode("[REDACTED]")
                                                : redact(e.getValue(), depth + 1));
                            });
            return out;
        }
        if (input.isArray()) {
            var out = JSON.createArrayNode();
            input.forEach(n -> out.add(redact(n, depth + 1)));
            return out;
        }
        if (input.isTextual()) {
            String trimmed = input.asText().stripLeading();
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                try {
                    JsonNode embedded = JSON.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readTree(trimmed);
                    JsonNode clean = redact(embedded, depth + 1);
                    if (!embedded.equals(clean)) return JSON.getNodeFactory().textNode(clean.toString());
                } catch (java.io.IOException ignored) {
                    // Free-form text can also start with braces. Apply the bearer rule below.
                }
            }
            return JSON.getNodeFactory()
                    .textNode(
                            input.asText()
                                    .replaceAll(
                                            "(?i)Bearer\\s+[A-Za-z0-9._~+/-]+=*",
                                            "Bearer [REDACTED]"));
        }
        return input;
    }
}
