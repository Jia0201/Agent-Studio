package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.resources.Resources;

import okhttp3.HttpUrl;
import okhttp3.Request;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Only model IDs and bounded numeric capacity leave the server-selected directory client. */
final class ProviderModelClient {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_PAGES = 20;
    private static final int MAX_MODELS = 5000;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,159}");

    record Result(List<String> ids, int requests, Map<String, Integer> contextWindows) {}

    // A separately reported input ceiling is a conservative upper bound for compaction.
    // Never infer capacity from output tokens, model names or vendor-supplied descriptions.
    static int contextWindow(JsonNode model) {
        int window = 0;
        for (String field : List.of("contextWindow", "context_window", "context_length", "max_context_length",
                "max_model_len", "inputTokenLimit", "max_input_tokens")) {
            var value = model.get(field);
            if (value == null || !value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() <= 0)
                continue;
            window = window == 0 ? value.intValue() : Math.min(window, value.intValue());
        }
        return window;
    }

    private ProviderModelClient() {}

    static String directoryProtocol(String providerId) {
        return switch (providerId) {
            case "google" -> "gemini";
            case "anthropic" -> "anthropic";
            default -> "openai";
        };
    }

    static Result list(Resources resources, String providerId, String url, String secret) {
        if (secret == null || secret.length() < 4 || secret.length() > 8192
                || secret.chars().anyMatch(c -> c < 33 || c > 126))
            throw fail(400, "INVALID_CREDENTIAL");
        var echoes = secretForms(secret);
        if (echoes.stream().anyMatch(url::contains))
            throw fail(400, "INVALID_CREDENTIAL_METADATA");
        boolean google = "google".equals(providerId);
        boolean anthropic = "anthropic".equals(providerId);
        String protocol = directoryProtocol(providerId);
        String parameter = google ? "pageToken" : anthropic ? "after_id" : "after";
        var modelsById = new LinkedHashMap<String, ProviderModelOrder>();
        var windows = new HashMap<String, Integer>();
        var cursors = new HashSet<String>();
        int remaining = MAX_BYTES;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        var client = CredentialProbe.directoryClient(resources, url);
        try {
            HttpUrl base = HttpUrl.get(url);
            HttpUrl target = base;
            for (int page = 1; page <= MAX_PAGES; page++) {
                var request = CredentialProbe.directoryRequest(
                        new Request.Builder().url(target).header("Cache-Control", "no-cache"),
                        protocol, secret);
                var call = client.newCall(request);
                long nanos = deadline - System.nanoTime();
                if (nanos <= 0) throw fail(502, "MODEL_DIRECTORY_UNAVAILABLE");
                call.timeout().timeout(nanos, TimeUnit.NANOSECONDS);
                byte[] bytes;
                try (var response = call.execute()) {
                    if (!response.isSuccessful()) throw failure(response.code());
                    var body = response.body();
                    if (body == null || body.contentLength() > remaining) throw invalid();
                    bytes = body.byteStream().readNBytes(remaining + 1);
                    remaining -= bytes.length;
                    if (remaining < 0) throw invalid();
                }
                var root = parse(bytes);
                var models = root.path(google ? "models" : "data");
                if (!models.isArray() || root.hasNonNull("error")) throw invalid();
                for (var model : models) {
                    String id = model.path(google ? "name" : "id").textValue();
                    if (id == null || unavailable(model)) continue;
                    if (google && id.startsWith("models/")) id = id.substring("models/".length());
                    if (ID.matcher(id).matches() && echoes.stream().noneMatch(id::contains)) {
                        modelsById.merge(id, ProviderModelOrder.from(id, model),
                                java.util.function.BinaryOperator.minBy(ProviderModelOrder.NEWEST_FIRST));
                        int window = contextWindow(model);
                        if (window > 0 && echoes.stream().noneMatch(Integer.toString(window)::contains))
                            windows.merge(id, window, Math::min);
                    }
                    if (modelsById.size() > MAX_MODELS) throw invalid();
                }
                String cursor = nextCursor(root, google);
                if (cursor == null) {
                    var ids = modelsById.values().stream()
                            .sorted(ProviderModelOrder.NEWEST_FIRST)
                            .map(ProviderModelOrder::id)
                            .toList();
                    return new Result(ids, page, Map.copyOf(windows));
                }
                if (cursor.isBlank() || cursor.length() > 2048 || !cursors.add(cursor)
                        || echoes.stream().anyMatch(cursor::contains)
                        || cursor.chars().anyMatch(Character::isISOControl))
                    throw invalid();
                target = base.newBuilder().addQueryParameter(parameter, cursor).build();
            }
            throw invalid();
        } catch (IOException e) {
            throw fail(502, "MODEL_DIRECTORY_UNAVAILABLE");
        } finally {
            CredentialProbe.close(client);
        }
    }

    private static JsonNode parse(byte[] bytes) {
        try {
            JsonNode root = JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(bytes);
            if (root == null || !root.isObject()) throw invalid();
            return root;
        } catch (IOException e) {
            throw invalid();
        }
    }

    private static boolean unavailable(JsonNode model) {
        // Missing capabilities or a deprecation notice do not mean the vendor retired a model.
        if (model.path("available").isBoolean() && !model.path("available").asBoolean()) return true;
        return switch (model.path("status").asText("").toLowerCase(Locale.ROOT)) {
            case "unavailable", "disabled", "offline", "retired", "removed", "deleted", "decommissioned" -> true;
            default -> false;
        };
    }

    private static String nextCursor(JsonNode root, boolean google) {
        if (google) {
            if (!root.hasNonNull("nextPageToken")) return null;
            String token = root.path("nextPageToken").textValue();
            if (token == null) throw invalid();
            return token.isEmpty() ? null : token;
        }
        if (!root.has("has_more")) return null;
        if (!root.path("has_more").isBoolean()) throw invalid();
        if (!root.path("has_more").booleanValue()) return null;
        String cursor = root.path("last_id").textValue();
        if (cursor == null) throw invalid();
        return cursor;
    }

    private static List<String> secretForms(String secret) {
        var bytes = secret.getBytes(UTF_8);
        return List.of(secret, Base64.getEncoder().withoutPadding().encodeToString(bytes),
                Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
                HexFormat.of().formatHex(bytes), HexFormat.of().withUpperCase().formatHex(bytes));
    }

    private static Failure failure(int status) {
        return switch (status) {
            case 401, 403 -> fail(422, "MODEL_DIRECTORY_AUTH_FAILED");
            case 404, 405 -> fail(422, "MODEL_DIRECTORY_UNSUPPORTED");
            case 429 -> fail(429, "MODEL_DIRECTORY_RATE_LIMITED");
            default -> fail(502, "MODEL_DIRECTORY_UNAVAILABLE");
        };
    }

    private static Failure invalid() {
        return fail(502, "MODEL_DIRECTORY_INVALID");
    }
}
