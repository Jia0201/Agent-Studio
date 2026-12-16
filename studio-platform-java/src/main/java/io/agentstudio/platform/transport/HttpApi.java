package io.agentstudio.platform.transport;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

/** Wire types and parsing shared by the workbench HTTP adapters. */
public final class HttpApi {
    private static final ObjectReader JSON_OBJECT =
            ConfigurationStore.JSON.readerFor(JsonNode.class)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern JSON_TYPE =
            Pattern.compile(
                    "application/json(?:[ \\t]*;[ \\t]*charset[ \\t]*=[ \\t]*(?:utf-8|\"utf-8\"))?",
                    Pattern.CASE_INSENSITIVE);

    private HttpApi() {}

    public record Binary(byte[] bytes, String type) {}

    public record StreamBinary(
            java.io.InputStream stream, String type, long length, AutoCloseable source)
            implements AutoCloseable {
        public void close() throws Exception {
            source.close();
        }
    }

    public record Result(int status, Object body) {}

    @FunctionalInterface
    public interface EventStream {
        void write(HttpExchange exchange, Callable<WorkspacePrincipal> current) throws Exception;
    }

    public static boolean acceptsEvents(Headers headers) {
        for (String accept : headers.getOrDefault("Accept", List.of()))
            for (String type : accept.split(","))
                if (type.strip().equalsIgnoreCase("text/event-stream")) return true;
        return false;
    }

    public static String cookie(HttpExchange x, String name) {
        return cookie(x.getRequestHeaders(), name);
    }

    public static String cookie(Headers headers, String name) {
        var lines = headers.get("Cookie");
        if (lines == null) return null;
        String value = null;
        for (String raw : lines) {
            for (String pair : raw.split(";")) {
                String[] p = pair.trim().split("=", 2);
                if (p.length != 2 || !p[0].trim().equals(name)) continue;
                if (value != null || p[1].contains(",")) throw fail(400, "AMBIGUOUS_COOKIE");
                value = p[1].replaceAll("^\"|\"$", "");
            }
        }
        return value;
    }

    public static Result ok(Object body) {
        return new Result(200, body);
    }

    public static Map<String, String> query(String query) {
        var out = new LinkedHashMap<String, String>();
        if (query != null)
            for (String item : query.split("&")) {
                String[] pair = item.split("=", 2);
                String key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                        value =
                                pair.length == 2
                                        ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8)
                                        : "";
                if (out.put(key, value) != null) throw fail(400, "DUPLICATE_QUERY_PARAMETER");
            }
        return out;
    }

    public static com.fasterxml.jackson.databind.JsonNode body(HttpExchange exchange)
            throws Exception {
        return body(exchange, 1_048_576);
    }

    public static void requireJson(HttpExchange exchange) {
        var types = exchange.getRequestHeaders().get("Content-Type");
        if (types == null || types.size() != 1 || !JSON_TYPE.matcher(types.get(0).trim()).matches())
            throw new ConfigurationStore.Failure(415, "JSON_REQUIRED");
    }

    public static com.fasterxml.jackson.databind.JsonNode body(
            HttpExchange exchange, int maximumBytes) throws Exception {
        requireJson(exchange);
        byte[] bytes = exchange.getRequestBody().readNBytes(maximumBytes + 1);
        if (bytes.length > maximumBytes)
            throw new ConfigurationStore.Failure(413, "BODY_TOO_LARGE");
        try {
            JsonNode value = JSON_OBJECT.readValue(bytes);
            if (value == null || !value.isObject())
                throw new ConfigurationStore.Failure(400, "JSON_OBJECT_REQUIRED");
            return value;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ConfigurationStore.Failure(400, "INVALID_JSON");
        }
    }
}
