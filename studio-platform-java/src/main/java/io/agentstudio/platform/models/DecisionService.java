package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationSecrets;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RequestFields;

import okhttp3.*;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Isolated structured decision adapter for Jev (/v1/systemone). Never sends chat sampling fields
 * and never fabricates confidence or usage values missing from the upstream response.
 */
public final class DecisionService {
    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final int MAX_STATE_BYTES = 64 * 1024;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_QUESTIONS = 32;

    private final Resources resources;

    public DecisionService(Resources resources) {
        this.resources = resources;
    }

    public Object run(Accounts.Actor actor, JsonNode input) throws Exception {
        fields(input, "deploymentId", "state", "questions");
        ConfigurationSecrets.check(input);
        String deploymentId = RequestFields.uuid(required(input, "deploymentId", 64));
        JsonNode state = validateState(input.get("state"));
        ObjectNode questions = validateQuestions(input.get("questions"));

        var triple =
                resources.db.read(
                        c -> {
                            var deployment =
                                    resources.get(c, actor, "deployment", deploymentId, null, false);
                            var provider =
                                    resources.get(
                                            c,
                                            actor,
                                            "provider",
                                            deployment.path("providerId").asText(),
                                            null,
                                            false);
                            var credential =
                                    resources.get(
                                            c,
                                            actor,
                                            "credential",
                                            deployment.path("credentialId").asText(),
                                            null,
                                            false);
                            if (!credential.path("enabled").asBoolean()
                                    || credential.path("revoked").asBoolean()
                                    || provider.has("enabled")
                                            && !provider.path("enabled").asBoolean())
                                throw fail(403, "MODEL_CREDENTIAL_UNAVAILABLE");
                            if (!supportsDecision(deployment, provider))
                                throw fail(422, "DECISION_MODEL_REQUIRED");
                            return List.of(deployment, provider, credential);
                        });

        var deployment = triple.get(0);
        var provider = triple.get(1);
        var credential = triple.get(2);
        String targetUrl = resolveDecisionUrl(deployment, provider);
        resources.modelEndpoint(targetUrl);

        String modelName = deployment.at("/config/model").asText();
        ObjectNode upstreamBody = ConfigurationStore.JSON.createObjectNode();
        upstreamBody.put("model", modelName);
        upstreamBody.set("state", state);
        upstreamBody.set("questions", questions);
        String encodedRequest = ConfigurationStore.JSON.writeValueAsString(upstreamBody);

        String secret = resources.modelSecret(actor, credential, provider.path("id").asText());
        URI uri = URI.create(targetUrl);
        boolean controlled =
                resources.testEndpoints.contains(targetUrl)
                        || resources.testEndpoints.contains(provider.path("baseUrl").asText());

        var client =
                new OkHttpClient.Builder()
                        .proxy(Proxy.NO_PROXY)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .retryOnConnectionFailure(false)
                        .connectTimeout(10, TimeUnit.SECONDS)
                        .readTimeout(30, TimeUnit.SECONDS)
                        .callTimeout(35, TimeUnit.SECONDS)
                        .dns(
                                host -> {
                                    if (!host.equals(uri.getHost()))
                                        throw new UnknownHostException("Host mismatch");
                                    var addresses = List.of(InetAddress.getAllByName(host));
                                    if (!controlled
                                            && addresses.stream()
                                                    .anyMatch(
                                                            addr ->
                                                                    !CredentialProbe.publicAddress(
                                                                            addr)))
                                        throw new UnknownHostException(
                                                "Non-public endpoint rejected");
                                    return addresses;
                                })
                        .build();

        long started = System.nanoTime();
        int status;
        String responseText;
        try {
            var request =
                    new Request.Builder()
                            .url(targetUrl)
                            .header("Authorization", "Bearer " + secret)
                            .header("Accept", "application/json")
                            .post(RequestBody.create(encodedRequest, JSON_MEDIA))
                            .build();
            try (var response = client.newCall(request).execute()) {
                status = response.code();
                responseText = readBounded(response.body());
            }
        } catch (java.io.IOException e) {
            throw fail(502, "DECISION_UPSTREAM_UNAVAILABLE");
        } finally {
            client.connectionPool().evictAll();
            client.dispatcher().executorService().shutdown();
        }
        long latencyMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));

        if (status < 200 || status >= 300) {
            throw fail(502, "DECISION_UPSTREAM_HTTP_" + status);
        }

        JsonNode raw;
        try {
            raw = ConfigurationStore.JSON.readTree(responseText);
        } catch (Exception invalidJson) {
            throw fail(502, "DECISION_INVALID_RESPONSE");
        }
        if (raw == null || !raw.isObject() || !raw.path("answers").isObject()) {
            throw fail(502, "DECISION_INVALID_RESPONSE");
        }

        resources.db.tx(
                c -> {
                    audit(c, actor, "decision.executed", deploymentId);
                    return null;
                });

        var result = ConfigurationStore.JSON.createObjectNode();
        result.put("deploymentId", deploymentId);
        result.put("requestedModel", modelName);
        if (raw.hasNonNull("model") && raw.path("model").isTextual()) {
            result.put("model", raw.path("model").asText());
        } else {
            result.putNull("model");
        }
        result.set("answers", raw.path("answers").deepCopy());
        if (raw.has("usage") && raw.path("usage").isObject()) {
            result.set("usage", raw.path("usage").deepCopy());
        } else {
            result.putNull("usage");
        }
        result.put("latencyMs", latencyMs);
        result.put("endpointUrl", targetUrl);
        result.set("requestPayload", upstreamBody);
        result.set("rawResponse", raw);
        return result;
    }

    private static boolean supportsDecision(JsonNode deployment, JsonNode provider) {
        if ("jev".equals(provider.path("protocol").asText())) return true;
        for (var op : deployment.at("/config/capabilities/operations")) {
            if ("decision".equals(op.asText())) return true;
        }
        return false;
    }

    static String resolveDecisionUrl(JsonNode deployment, JsonNode provider) {
        var endpoint = deployment.at("/config/endpointConfig/decision");
        String mode = endpoint.path("addressMode").asText("inherit");
        if ("full-url".equals(mode) && !endpoint.path("requestUrl").asText().isBlank()) {
            return endpoint.path("requestUrl").asText().trim();
        }
        String base =
                "model-base".equals(mode) && !endpoint.path("baseUrlOverride").asText().isBlank()
                        ? endpoint.path("baseUrlOverride").asText().trim()
                        : provider.path("baseUrl").asText().trim();
        String trimmed = base.replaceAll("/+$", "");
        if (trimmed.endsWith("/systemone") || trimmed.endsWith("/decide")) return trimmed;
        return trimmed + "/systemone";
    }

    private static JsonNode validateState(JsonNode state) throws Exception {
        if (state == null || state.isNull()) throw fail(400, "DECISION_STATE_REQUIRED");
        if (state.isTextual() && state.asText().isBlank())
            throw fail(400, "DECISION_STATE_REQUIRED");
        byte[] bytes =
                ConfigurationStore.JSON
                        .writeValueAsString(state)
                        .getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_STATE_BYTES) throw fail(400, "DECISION_STATE_TOO_LARGE");
        return state.deepCopy();
    }

    private static ObjectNode validateQuestions(JsonNode questions) {
        if (questions == null || !questions.isObject() || questions.isEmpty())
            throw fail(400, "DECISION_QUESTIONS_REQUIRED");
        if (questions.size() > MAX_QUESTIONS) throw fail(400, "DECISION_TOO_MANY_QUESTIONS");
        var out = ConfigurationStore.JSON.createObjectNode();
        var iter = questions.fields();
        while (iter.hasNext()) {
            var entry = iter.next();
            String key = entry.getKey();
            if (!key.matches("[a-zA-Z0-9_-]{1,64}"))
                throw fail(400, "INVALID_DECISION_QUESTION_ID");
            JsonNode q = entry.getValue();
            if (!q.isObject()) throw fail(400, "INVALID_DECISION_QUESTION");
            fields(q, "type", "instructions", "criteria");
            String type = required(q, "type", 16);
            String instructions = required(q, "instructions", 2000);
            var clean = ConfigurationStore.JSON.createObjectNode();
            clean.put("type", type).put("instructions", instructions);
            switch (type) {
                case "choice" -> {
                    var criteria = q.get("criteria");
                    if (criteria == null
                            || !criteria.isObject()
                            || criteria.size() < 2
                            || criteria.size() > 255)
                        throw fail(400, "INVALID_CHOICE_CRITERIA");
                    var cleanCriteria = clean.putObject("criteria");
                    var cIter = criteria.fields();
                    while (cIter.hasNext()) {
                        var cEntry = cIter.next();
                        String optKey = cEntry.getKey().trim();
                        String optDesc = cEntry.getValue().asText("").trim();
                        if (optKey.isEmpty()
                                || optKey.length() > 80
                                || !cEntry.getValue().isTextual()
                                || optDesc.isEmpty()
                                || optDesc.length() > 500)
                            throw fail(400, "INVALID_CHOICE_CRITERIA");
                        cleanCriteria.put(optKey, optDesc);
                    }
                }
                case "score" -> {
                    var criteria = q.get("criteria");
                    if (criteria == null
                            || !criteria.isArray()
                            || criteria.size() < 2
                            || criteria.size() > 10)
                        throw fail(400, "INVALID_SCORE_CRITERIA");
                    var cleanCriteria = clean.putArray("criteria");
                    for (var item : criteria) {
                        if (!item.isTextual()
                                || item.asText().isBlank()
                                || item.asText().length() > 500)
                            throw fail(400, "INVALID_SCORE_CRITERIA");
                        cleanCriteria.add(item.asText().trim());
                    }
                }
                case "noul" -> {
                    if (q.hasNonNull("criteria")) throw fail(400, "INVALID_NOUL_CRITERIA");
                }
                default -> throw fail(400, "INVALID_DECISION_TYPE");
            }
            out.set(key, clean);
        }
        return out;
    }

    private static String readBounded(ResponseBody body) throws java.io.IOException {
        if (body == null) return "";
        try (var stream = body.byteStream()) {
            var buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            int total = 0;
            while ((read = stream.read(chunk)) != -1) {
                total += read;
                if (total > MAX_RESPONSE_BYTES) throw fail(502, "DECISION_RESPONSE_TOO_LARGE");
                buffer.write(chunk, 0, read);
            }
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }
}
