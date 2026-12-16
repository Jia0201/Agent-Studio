package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.parameters.ModelParameters;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;

import okhttp3.*;

import java.io.IOException;
import java.sql.Connection;
import java.util.*;

/** Native OpenAI embeddings and Cohere rerank operations; never translated into chat. */
final class ModelStructuredProvider {
    static final Set<String> OPERATIONS = Set.of("embedding", "rerank");
    static final int MAX_BODY = 16 * 1024 * 1024, MAX_VALUES = 1_000_000;

    record Result(JsonNode result, JsonNode usage) {}

    static JsonNode snapshot(
            ModelConversations models,
            Connection c,
            Accounts.Actor actor,
            JsonNode variant,
            JsonNode input)
            throws Exception {
        String op = input.path("operation").asText();
        if (!OPERATIONS.contains(op)) throw fail(501, "MODEL_OPERATION_NOT_MIGRATED");
        if (!input.path("mode").asText("conversation").equals("experiment")
                || input.hasNonNull("conversationId"))
            throw fail(400, "STRUCTURED_EXPERIMENT_REQUIRED");
        if (!input.path("attachments").isEmpty() || variant.hasNonNull("systemPromptTemplate"))
            throw fail(400, "STRUCTURED_INPUT_UNSUPPORTED");
        var documents = ConfigurationStore.JSON.createArrayNode();
        if (input.has("documents")) {
            var supplied = input.path("documents");
            if (!supplied.isArray()) throw fail(400, "INVALID_DOCUMENTS");
            for (var doc : supplied) {
                if (!doc.isTextual() || doc.asText().isEmpty() || doc.asText().length() > 16000)
                    throw fail(400, "INVALID_DOCUMENTS");
                documents.add(doc);
            }
        } else if (op.equals("embedding")) {
            for (String line : input.path("input").asText().split("\n", -1))
                if (!line.isEmpty()) {
                    if (line.length() > 16000) throw fail(400, "INVALID_DOCUMENTS");
                    documents.add(line);
                }
        }
        if (documents.isEmpty() || documents.size() > 100) throw fail(400, "INVALID_DOCUMENTS");
        String deployment = ModelConversations.uuid(variant, "deploymentId");
        var model = models.resources.get(c, actor, "deployment", deployment, null, false);
        if (!model.path("enabled").asBoolean()) throw fail(400, "MODEL_DISABLED");
        var config = model.path("config");
        String providerId = model.path("providerId").asText(),
                credentialId = model.path("credentialId").asText();
        var provider = models.resources.get(c, actor, "provider", providerId, null, false);
        var credential = models.resources.get(c, actor, "credential", credentialId, null, false);
        if (!credential.path("enabled").asBoolean()
                || credential.path("revoked").asBoolean()
                || !credential.path("providerId").asText().equals(providerId))
            throw fail(400, "CREDENTIAL_UNAVAILABLE");
        if (variant.has("parameters") && !ModelParameters.valid(variant.path("parameters")))
            throw fail(400, "INVALID_PARAMETERS");
        if (variant.has("parameterSettings"))
            models.resources.validate("parameter-settings", variant.get("parameterSettings"));
        var settings = ModelConversations.object();
        var defaults = model.at("/personalDefaults/" + op);
        if (defaults.isObject())
            defaults.fields().forEachRemaining(e -> settings.set(e.getKey(), e.getValue()));
        variant.path("parameters")
                .fields()
                .forEachRemaining(
                        e ->
                                settings.set(
                                        e.getKey(),
                                        ModelConversations.object()
                                                .put("mode", "custom")
                                                .set("value", e.getValue())));
        variant.path("parameterSettings")
                .fields()
                .forEachRemaining(
                        e -> {
                            if (!e.getValue().path("mode").asText().equals("inherit"))
                                settings.set(e.getKey(), e.getValue());
                        });
        var resolved = ModelParameters.resolve(ModelParameters.definitions(model, op), settings);
        if (op.equals("rerank") && resolved.parameters().path("top_n").asInt(1) > documents.size())
            throw fail(400, "RERANK_TOP_N_EXCEEDED");
        if (op.equals("embedding")
                && resolved.parameters().has("dimensions")
                && (long) resolved.parameters().path("dimensions").asInt() * documents.size()
                        > MAX_VALUES) throw fail(413, "EMBEDDING_VALUE_LIMIT");
        var endpoint =
                config.path("endpointConfig").path(op).isObject()
                        ? (ObjectNode) config.path("endpointConfig").path(op).deepCopy()
                        : ModelConversations.object();
        String adapter = endpoint.path("adapter").asText(provider.path("protocol").asText());
        if (!(op.equals("embedding") && adapter.equals("openai")
                || op.equals("rerank") && adapter.equals("cohere")))
            throw fail(501, "MODEL_STRUCTURED_ADAPTER_NOT_MIGRATED");
        endpoint.put("adapter", adapter);
        String base =
                endpoint.path("addressMode").asText().equals("model-base")
                        ? endpoint.path("baseUrlOverride").asText()
                        : provider.path("baseUrl").asText();
        String url =
                endpoint.path("addressMode").asText().equals("full-url")
                        ? endpoint.path("requestUrl").asText()
                        : base.replaceAll("/$", "")
                                + (op.equals("embedding") ? "/embeddings" : "/rerank");
        endpoint.put("requestUrl", url);
        if (!endpoint.has("timeoutMs")) endpoint.put("timeoutMs", 120000);
        var out =
                ModelConversations.object()
                        .put("operation", op)
                        .put("deploymentId", deployment)
                        .put("deploymentVersion", model.path("revision").asLong())
                        .put("providerId", providerId)
                        .put("providerVersion", provider.path("revision").asLong())
                        .put("credentialId", credentialId)
                        .put("credentialVersion", credential.path("revision").asLong())
                        .put("protocol", provider.path("protocol").asText())
                        .put("baseUrl", base)
                        .put("model", config.path("model").asText())
                        .put("input", input.path("input").asText())
                        .put("parameterDefinitionVersion", resolved.version());
        out.set("documents", documents);
        out.set("capabilities", config.path("capabilities"));
        out.set("parameters", resolved.parameters());
        out.set("parameterSettings", settings);
        out.set("omittedParameters", resolved.omitted());
        out.set("endpoint", endpoint);
        out.putArray("attachments");
        out.putArray("assetPins");
        out.putArray("messages");
        if (input.has("assetSessionId")) out.set("assetSessionId", input.get("assetSessionId"));
        if (input.hasNonNull("promptTemplate")) {
            var rendered = models.template(c, actor, input.get("promptTemplate"), op);
            if (!rendered.path("renderedPrompt").asText().equals(input.path("input").asText()))
                throw fail(400, "PROMPT_RENDER_MISMATCH");
            out.setAll(rendered);
        }
        return out;
    }

    static ObjectNode request(JsonNode snapshot) {
        var body = ModelConversations.object().put("model", snapshot.path("model").asText());
        if (snapshot.path("operation").asText().equals("embedding"))
            body.set("input", snapshot.path("documents"));
        else {
            body.put("query", snapshot.path("input").asText());
            body.set("documents", snapshot.path("documents"));
        }
        snapshot.path("parameters")
                .fields()
                .forEachRemaining(e -> body.set(e.getKey(), e.getValue()));
        return body;
    }

    static Result execute(
            Resources resources, JsonNode snapshot, String secret, ModelProvider.Sink sink)
            throws Exception {
        var client =
                ModelMediaProvider.client(
                        resources,
                        snapshot.at("/endpoint/requestUrl").asText(),
                        snapshot.path("baseUrl").asText(),
                        snapshot.at("/endpoint/timeoutMs").asLong(120000),
                        false);
        try {
            var call =
                    client.newCall(
                            new Request.Builder()
                                    .url(snapshot.at("/endpoint/requestUrl").asText())
                                    .header("Authorization", "Bearer " + secret)
                                    .header("Accept", "application/json")
                                    .post(
                                            RequestBody.create(
                                                    json(request(snapshot)),
                                                    MediaType.get("application/json")))
                                    .build());
            sink.call(call);
            try (var response = call.execute()) {
                if (!response.isSuccessful()) throw fail(502, "MODEL_HTTP_" + response.code());
                if (response.body() == null) throw new IOException("STRUCTURED_RESPONSE_EMPTY");
                if (response.body().contentLength() > MAX_BODY)
                    throw fail(502, "STRUCTURED_RESPONSE_LIMIT");
                byte[] bytes = response.body().byteStream().readNBytes(MAX_BODY + 1);
                if (bytes.length > MAX_BODY) throw fail(502, "STRUCTURED_RESPONSE_LIMIT");
                JsonNode raw;
                try {
                    raw =
                            ConfigurationStore.JSON
                                    .reader()
                                    .with(
                                            com.fasterxml.jackson.databind.DeserializationFeature
                                                    .FAIL_ON_TRAILING_TOKENS)
                                    .readTree(bytes);
                } catch (Exception e) {
                    throw new IOException("STRUCTURED_RESPONSE_INCOMPLETE", e);
                }
                if (raw == null || !raw.isObject())
                    throw new IOException("STRUCTURED_RESPONSE_INCOMPLETE");
                if (raw.hasNonNull("error")) throw fail(502, "MODEL_STRUCTURED_ERROR");
                var usage =
                        raw.path("usage").isObject()
                                ? raw.path("usage")
                                : raw.at("/meta/billed_units").isObject()
                                        ? raw.at("/meta/billed_units")
                                        : null;
                var result =
                        snapshot.path("operation").asText().equals("embedding")
                                ? embedding(snapshot, raw)
                                : rerank(snapshot, raw);
                return new Result(
                        result, usage == null ? null : ModelMediaProvider.safeUsage(usage));
            }
        } finally {
            ModelMediaProvider.close(client);
        }
    }

    static JsonNode embedding(JsonNode snapshot, JsonNode raw) {
        var expected = snapshot.path("documents");
        var data = raw.path("data");
        if (!data.isArray()
                || data.size() != expected.size()
                || data.isEmpty()
                || data.size() > 100) throw fail(502, "EMBEDDING_RESULT_INVALID");
        JsonNode[] ordered = new JsonNode[data.size()];
        int dimension = -1;
        for (var entry : data) {
            var index = entry.path("index");
            if (!index.isIntegralNumber()
                    || !index.canConvertToInt()
                    || index.asInt() < 0
                    || index.asInt() >= ordered.length
                    || ordered[index.asInt()] != null) throw fail(502, "EMBEDDING_INDEX_INVALID");
            var vector = entry.path("embedding");
            if (!vector.isArray()
                    || vector.isEmpty()
                    || vector.size() > 65536
                    || (long) vector.size() * data.size() > MAX_VALUES)
                throw fail(502, "EMBEDDING_VALUE_LIMIT");
            if (dimension < 0) dimension = vector.size();
            if (dimension != vector.size()
                    || snapshot.at("/parameters/dimensions").isNumber()
                            && dimension != snapshot.at("/parameters/dimensions").asInt())
                throw fail(502, "EMBEDDING_DIMENSIONS_MISMATCH");
            for (var value : vector)
                if (!value.isNumber() || !Double.isFinite(value.asDouble()))
                    throw fail(502, "EMBEDDING_VALUE_INVALID");
            ordered[index.asInt()] = vector;
        }
        var result = ModelConversations.object().put("dimensions", dimension);
        var vectors = result.putArray("vectors");
        var normalized = new double[ordered.length][];
        for (int row = 0; row < ordered.length; row++) {
            vectors.add(ordered[row]);
            double scale = 0;
            for (var v : ordered[row]) scale = Math.max(scale, Math.abs(v.asDouble()));
            if (scale == 0) continue;
            double norm = 0;
            for (var v : ordered[row]) {
                double scaled = v.asDouble() / scale;
                norm += scaled * scaled;
            }
            norm = Math.sqrt(norm);
            var values = new double[dimension];
            for (int j = 0; j < dimension; j++)
                values[j] = (ordered[row].get(j).asDouble() / scale) / norm;
            normalized[row] = values;
        }
        var similarity = result.putArray("similarity");
        Double[][] scores = new Double[ordered.length][ordered.length];
        for (int i = 0; i < ordered.length; i++)
            for (int j = i; j < ordered.length; j++)
                if (normalized[i] != null && normalized[j] != null) {
                    double dot = 0;
                    for (int k = 0; k < dimension; k++) dot += normalized[i][k] * normalized[j][k];
                    scores[i][j] = scores[j][i] = Math.max(-1, Math.min(1, dot));
                }
        for (int i = 0; i < ordered.length; i++) {
            var row = similarity.addArray();
            for (int j = 0; j < ordered.length; j++)
                if (scores[i][j] == null) row.addNull();
                else row.add(scores[i][j]);
        }
        result.set("inputs", expected);
        return result;
    }

    static JsonNode rerank(JsonNode snapshot, JsonNode raw) {
        var input = snapshot.path("documents");
        var results = raw.path("results");
        if (!results.isArray()
                || results.isEmpty()
                || results.size() > snapshot.at("/parameters/top_n").asInt(input.size()))
            throw fail(502, "RERANK_RESULT_INVALID");
        var seen = new HashSet<Integer>();
        var out = ConfigurationStore.JSON.createArrayNode();
        for (var result : results) {
            var index = result.path("index");
            var score = result.path("relevance_score");
            if (!index.isIntegralNumber()
                    || !index.canConvertToInt()
                    || index.asInt() < 0
                    || index.asInt() >= input.size()
                    || !seen.add(index.asInt())
                    || !score.isNumber()
                    || !Double.isFinite(score.asDouble())) throw fail(502, "RERANK_RESULT_INVALID");
            var row = out.addObject().put("index", index.asInt());
            row.set("score", score);
            row.set("document", input.get(index.asInt()));
        }
        return out;
    }
}
