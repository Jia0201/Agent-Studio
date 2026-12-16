package io.agentstudio.eval.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Masks credentials, API keys, bearer/basic headers, URL userinfo, private keys, and runtime
 * secrets before anything touches logs, database rows, telemetry exports, or HTTP responses.
 */
public final class SecretScrubber {
    public static final String MASK = "[REDACTED]";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Pattern SENSITIVE_KEY =
            Pattern.compile(
                    "(?:apikey|authorization|password|passwd|secret|accesstoken|refreshtoken|"
                            + "sessiontoken|authtoken|apitoken|privatekey|cookie|setcookie|"
                            + "accesskey|^token$|credential)");

    private static final Pattern CREDENTIAL_VALUE =
            Pattern.compile(
                    "\\bsk-(?:proj-|ant-)?[A-Za-z0-9_.-]{10,}"
                            + "|\\bAIza[0-9A-Za-z_-]{20,}"
                            + "|\\bgh[pousr]_[A-Za-z0-9]{20,}"
                            + "|\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}"
                            + "|(?i)\\b(?:bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}"
                            + "|-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----[\\s\\S]*?-----END (?:RSA |EC |OPENSSH )?PRIVATE KEY-----");

    private static final Pattern URL_USERINFO =
            Pattern.compile("(?i)(https?://)[^/\\s?#@]+@");

    private static final Pattern INLINE_ASSIGNMENT =
            Pattern.compile(
                    "(?i)((?:\\b|_)(?:api[-_. ]?key|access[-_. ]?token|password|passwd|secret|token)|[?&]key)"
                            + "([\"']?\\s*[:=]\\s*[\"']?)([^\\s\"',;&{}\\[\\]]+)");

    private SecretScrubber() {}

    public static boolean isSensitiveKey(String key) {
        if (key == null) return false;
        String normalized = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return SENSITIVE_KEY.matcher(normalized).find();
    }

    public static String scrubText(String input) {
        return scrubText(input, List.of());
    }

    public static String scrubText(String input, Collection<String> runtimeSecrets) {
        if (input == null || input.isEmpty()) return input;
        String out = input;
        if (runtimeSecrets != null) {
            for (String secret : runtimeSecrets) {
                if (secret != null && !secret.isEmpty() && (secret.length() >= 8 || out.equals(secret))) {
                    out = out.replace(secret, MASK);
                }
            }
        }
        out = URL_USERINFO.matcher(out).replaceAll("$1" + MASK + "@");
        out = CREDENTIAL_VALUE.matcher(out).replaceAll(MASK);
        out = INLINE_ASSIGNMENT.matcher(out).replaceAll("$1$2" + MASK);
        return out;
    }

    public static JsonNode scrubJson(JsonNode node) {
        return scrubJson(node, List.of());
    }

    public static JsonNode scrubJson(JsonNode node, Collection<String> runtimeSecrets) {
        if (node == null || node.isNull()) return node;
        if (node.isTextual()) {
            return TextNode.valueOf(scrubText(node.asText(), runtimeSecrets));
        }
        if (node.isArray()) {
            ArrayNode arr = JSON.createArrayNode();
            for (JsonNode item : node) {
                arr.add(scrubJson(item, runtimeSecrets));
            }
            return arr;
        }
        if (node.isObject()) {
            ObjectNode obj = JSON.createObjectNode();
            String pairName =
                    node.has("key") && node.get("key").isTextual()
                            ? node.get("key").asText()
                            : (node.has("name") && node.get("name").isTextual()
                                    ? node.get("name").asText()
                                    : null);
            boolean sensitivePair = pairName != null && isSensitiveKey(pairName);
            var fields = node.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String key = entry.getKey();
                if (isSensitiveKey(key) || (sensitivePair && "value".equals(key))) {
                    obj.put(key, MASK);
                } else {
                    obj.set(key, scrubJson(entry.getValue(), runtimeSecrets));
                }
            }
            return obj;
        }
        return node;
    }

    public static boolean containsSecretLeak(String text) {
        if (text == null || text.isEmpty()) return false;
        return CREDENTIAL_VALUE.matcher(text).find();
    }
}
