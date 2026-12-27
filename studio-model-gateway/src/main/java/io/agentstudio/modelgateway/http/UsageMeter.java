package io.agentstudio.modelgateway.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Observe native usage reports without changing framing or retaining audio, images or whole streams. */
final class UsageMeter {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int LIMIT = 1024 * 1024;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private final boolean sse;
    private final boolean json;
    private final StringBuilder event = new StringBuilder();
    private boolean overflow;
    private boolean skipEvent;
    private boolean carriageReturn;
    private boolean failed;
    private boolean terminal;
    private long total = -1, input = -1, output = -1, cacheRead, cacheWrite;

    UsageMeter(String mime) {
        var type = mime.toLowerCase(Locale.ROOT);
        sse = type.contains("text/event-stream");
        json = type.contains("json");
    }

    void write(byte[] bytes, int size) {
        if (sse) {
            int start = 0;
            for (int i = 0; i < size; i++) {
                boolean cr = bytes[i] == '\r';
                boolean lf = bytes[i] == '\n';
                if (cr || lf) {
                    append(bytes, start, i - start);
                    if (!(lf && carriageReturn)) line();
                    start = i + 1;
                }
                carriageReturn = cr;
            }
            append(bytes, start, size - start);
        } else if (json) append(bytes, 0, size);
    }

    private void append(byte[] bytes, int start, int length) {
        if (buffer.size() + length > LIMIT) overflow = true;
        if (!overflow) buffer.write(bytes, start, length);
    }

    boolean complete() {
        if (sse) {
            if (buffer.size() > 0 || overflow) line();
            dispatch();
        } else if (json && !overflow && buffer.size() > 0) {
            parse(buffer.toString(StandardCharsets.UTF_8).strip());
        }
        return !failed && (!sse || terminal);
    }

    boolean streamCompleted() {
        return sse && terminal && !failed;
    }

    long tokens() {
        if (total >= 0) return total;
        if (input < 0 && output < 0) return -1;
        return Math.max(0, input) + Math.max(0, output) + cacheRead + cacheWrite;
    }

    private void line() {
        String line = buffer.toString(StandardCharsets.UTF_8);
        buffer.reset();
        if (overflow) {
            skipEvent = true;
            overflow = false;
        } else if (line.isEmpty()) {
            dispatch();
        } else if (line.startsWith("event:")) {
            if (line.substring(6).strip().equals("error")) failed = true;
        } else if (line.startsWith("data:") && !skipEvent) {
            if (event.length() + line.length() > LIMIT) skipEvent = true;
            else event.append(line.substring(5).stripLeading()).append('\n');
        }
    }

    private void dispatch() {
        if (!skipEvent && !event.isEmpty()) parse(event.toString().strip());
        event.setLength(0);
        skipEvent = false;
    }

    private void parse(String line) {
        if (line.isEmpty()) return;
        if (sse && line.equals("[DONE]")) {
            terminal = true;
            return;
        }
        try {
            var root = JSON.readTree(line);
            var type = root.path("type").asText();
            if (root.hasNonNull("error") || "error".equals(type) || "response.failed".equals(type)
                    || "response.incomplete".equals(type) || "failed".equals(root.path("status").asText()))
                failed = true;
            if ("response.completed".equals(type) || "message_stop".equals(type)
                    || root.path("candidates").path(0).hasNonNull("finishReason")) terminal = true;
            usage(root.path("usage"));
            usage(root.path("response").path("usage"));
            usage(root.path("message").path("usage"));
            total = Math.max(total, count(root.path("usageMetadata"), "totalTokenCount"));
        } catch (java.io.IOException malformed) {
            failed = true;
        }
    }

    private void usage(JsonNode node) {
        if (!node.isObject()) return;
        total = Math.max(total, count(node, "total_tokens"));
        input = Math.max(input, Math.max(count(node, "prompt_tokens"), count(node, "input_tokens")));
        output = Math.max(output, Math.max(count(node, "completion_tokens"), count(node, "output_tokens")));
        cacheRead = Math.max(cacheRead, count(node, "cache_read_input_tokens"));
        cacheWrite = Math.max(cacheWrite, count(node, "cache_creation_input_tokens"));
    }

    private static long count(JsonNode usage, String key) {
        var value = usage.path(key);
        return value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : -1;
    }
}
