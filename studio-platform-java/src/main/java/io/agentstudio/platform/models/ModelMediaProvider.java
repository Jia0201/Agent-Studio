package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.parameters.ModelParameters;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;

import okhttp3.*;

import java.io.*;
import java.net.*;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Synchronous OpenAI image operations only. No image-generation POST is automatically replayed. */
final class ModelMediaProvider {
    static final Set<String> OPERATIONS = Set.of("image", "image-edit");
    static final int TOTAL_BYTES = 32 * 1024 * 1024;

    record ImageSource(String kind, String value) {}

    record Result(List<ImageSource> sources, JsonNode usage, JsonNode evidence) {}

    interface Listener {
        void call(Call call) throws Exception;
    }

    static JsonNode snapshot(
            ModelConversations models,
            Connection c,
            Accounts.Actor actor,
            JsonNode variant,
            JsonNode input)
            throws Exception {
        String op = input.path("operation").asText();
        if (!OPERATIONS.contains(op)) throw fail(501, "MODEL_OPERATION_NOT_MIGRATED");
        if (models.getModelAssets() == null
                || models.getModelAssets().generated == null
                || models.getModelAssets().blobs == null)
            throw fail(503, "GENERATED_ASSET_STORE_UNAVAILABLE");
        if (!input.path("mode").asText("conversation").equals("experiment")
                || input.hasNonNull("conversationId")) throw fail(400, "IMAGE_EXPERIMENT_REQUIRED");
        if (input.has("documents") || variant.hasNonNull("systemPromptTemplate"))
            throw fail(400, "IMAGE_INPUT_UNSUPPORTED");
        String session = ModelConversations.uuid(input, "assetSessionId");
        models.getModelAssets().session(c, actor, session);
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
        if (resolved.parameters().has("n")
                && (resolved.parameters().path("n").asInt() < 1
                        || resolved.parameters().path("n").asInt() > 4))
            throw fail(400, "IMAGE_COUNT_LIMIT");
        var endpoint =
                config.path("endpointConfig").path(op).isObject()
                        ? (ObjectNode) config.path("endpointConfig").path(op).deepCopy()
                        : ModelConversations.object();
        String adapter = endpoint.path("adapter").asText(provider.path("protocol").asText());
        if (!adapter.equals("openai")) throw fail(501, "MODEL_IMAGE_ADAPTER_NOT_MIGRATED");
        endpoint.put("adapter", adapter);
        String base =
                endpoint.path("addressMode").asText().equals("model-base")
                        ? endpoint.path("baseUrlOverride").asText()
                        : provider.path("baseUrl").asText();
        String url =
                endpoint.path("addressMode").asText().equals("full-url")
                        ? endpoint.path("requestUrl").asText()
                        : base.replaceAll("/$", "")
                                + (op.equals("image") ? "/images/generations" : "/images/edits");
        endpoint.put("requestUrl", url);
        if (!endpoint.has("timeoutMs")) endpoint.put("timeoutMs", 120000);
        var pins = models.getModelAssets().pin(c, actor, input.path("attachments"), session);
        for (var pin : pins)
            if (!pin.path("mime").asText().startsWith("image/"))
                throw fail(400, "IMAGE_INPUT_REQUIRED");
        if (op.equals("image-edit") && pins.isEmpty()) throw fail(400, "IMAGE_INPUT_REQUIRED");
        if (op.equals("image") && !pins.isEmpty())
            throw fail(400, "IMAGE_GENERATION_ATTACHMENTS_UNSUPPORTED");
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
                        .put("assetSessionId", session)
                        .put("parameterDefinitionVersion", resolved.version());
        out.set("capabilities", config.path("capabilities"));
        out.set("parameters", resolved.parameters());
        out.set("parameterSettings", settings);
        out.set("omittedParameters", resolved.omitted());
        out.set("endpoint", endpoint);
        out.set(
                "attachments",
                input.has("attachments")
                        ? input.get("attachments")
                        : ConfigurationStore.JSON.createArrayNode());
        out.set("assetPins", pins);
        out.putArray("messages");
        if (input.hasNonNull("promptTemplate")) {
            var rendered = models.template(c, actor, input.get("promptTemplate"), op);
            if (!rendered.path("renderedPrompt").asText().equals(input.path("input").asText()))
                throw fail(400, "PROMPT_RENDER_MISMATCH");
            out.setAll(rendered);
        }
        return out;
    }

    static ObjectNode request(JsonNode snapshot) {
        var body =
                ModelConversations.object()
                        .put("model", snapshot.path("model").asText())
                        .put("prompt", snapshot.path("input").asText());
        snapshot.path("parameters")
                .fields()
                .forEachRemaining(e -> body.set(e.getKey(), e.getValue()));
        if (snapshot.path("operation").asText().equals("image-edit")) {
            var files = body.putArray("image[]");
            for (var pin : snapshot.path("assetPins"))
                files.add(
                        ModelConversations.object()
                                .put("id", pin.path("id").asText())
                                .put("revision", pin.path("revision").asLong())
                                .put("sha256", pin.path("sha256").asText())
                                .put("mime", pin.path("mime").asText())
                                .put("size", pin.path("size").asLong()));
        }
        return body;
    }

    static OkHttpClient client(
            Resources resources, String url, String base, long timeout, boolean asset) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (Exception e) {
            throw fail(400, "MODEL_ENDPOINT_INVALID");
        }
        boolean controlled =
                resources.testEndpoints.contains(base)
                        && url.startsWith(base.replaceAll("/$", "") + "/")
                        && Objects.equals(uri.getHost(), URI.create(base).getHost())
                        && uri.getPort() == URI.create(base).getPort();
        if (asset) {
            if (uri.getUserInfo() != null
                    || uri.getFragment() != null
                    || uri.getHost() == null
                    || !(controlled || "https".equals(uri.getScheme())))
                throw fail(400, "IMAGE_SOURCE_URL_DENIED");
        } else if (!controlled) resources.modelEndpoint(url);
        return new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .callTimeout(Math.max(1000, Math.min(timeout, 600000)), TimeUnit.MILLISECONDS)
                .dns(
                        host -> {
                            if (!host.equals(uri.getHost()))
                                throw new UnknownHostException("Host mismatch");
                            var resolved = List.of(InetAddress.getAllByName(host));
                            if (!controlled
                                    && resolved.stream()
                                            .anyMatch(v -> !CredentialProbe.publicAddress(v)))
                                throw new UnknownHostException("Non-public endpoint rejected");
                            return resolved;
                        })
                .build();
    }

    static void close(OkHttpClient client) {
        client.connectionPool().evictAll();
        client.dispatcher().executorService().shutdown();
    }

    static Result execute(
            Resources resources,
            ModelAssets assets,
            Accounts.Actor actor,
            JsonNode snapshot,
            String secret,
            Listener listener)
            throws Exception {
        String url = snapshot.at("/endpoint/requestUrl").asText();
        var client =
                client(
                        resources,
                        url,
                        snapshot.path("baseUrl").asText(),
                        snapshot.at("/endpoint/timeoutMs").asLong(120000),
                        false);
        try {
            RequestBody body;
            if (snapshot.path("operation").asText().equals("image"))
                body =
                        RequestBody.create(
                                json(request(snapshot)), MediaType.get("application/json"));
            else {
                var form =
                        new MultipartBody.Builder()
                                .setType(MultipartBody.FORM)
                                .addFormDataPart("model", snapshot.path("model").asText())
                                .addFormDataPart("prompt", snapshot.path("input").asText());
                snapshot.path("parameters")
                        .fields()
                        .forEachRemaining(
                                e ->
                                        form.addFormDataPart(
                                                e.getKey(),
                                                e.getValue().isTextual()
                                                        ? e.getValue().asText()
                                                        : e.getValue().toString()));
                for (var pin : snapshot.path("assetPins")) {
                    var image = assets.openPin(actor, pin);
                    form.addFormDataPart(
                            "image[]",
                            image.metadata().path("name").asText(),
                            RequestBody.create(
                                    image.bytes(),
                                    MediaType.get(image.metadata().path("mime").asText())));
                }
                body = form.build();
            }
            Call call =
                    client.newCall(
                            new Request.Builder()
                                    .url(url)
                                    .header("Authorization", "Bearer " + secret)
                                    .header("Accept", "application/json")
                                    .post(body)
                                    .build());
            listener.call(call);
            try (var response = call.execute()) {
                if (!response.isSuccessful()) throw fail(502, "MODEL_HTTP_" + response.code());
                if (response.body() == null) throw new IOException("IMAGE_RESPONSE_EMPTY");
                byte[] bytes = response.body().byteStream().readNBytes(48 * 1024 * 1024 + 1);
                if (bytes.length > 48 * 1024 * 1024) throw fail(502, "IMAGE_RESPONSE_LIMIT");
                JsonNode parsed;
                try {
                    parsed =
                            ConfigurationStore.JSON
                                    .reader()
                                    .with(
                                            com.fasterxml.jackson.databind.DeserializationFeature
                                                    .FAIL_ON_TRAILING_TOKENS)
                                    .readTree(bytes);
                } catch (Exception e) {
                    throw new IOException("IMAGE_RESPONSE_INCOMPLETE", e);
                }
                if (parsed == null || !parsed.isObject())
                    throw new IOException("IMAGE_RESPONSE_INCOMPLETE");
                if (parsed.has("error")) throw fail(502, "MODEL_IMAGE_ERROR");
                var data = parsed.path("data");
                if (!data.isArray() || data.isEmpty() || data.size() > 4)
                    throw fail(502, "IMAGE_RESULT_INVALID");
                var sources = new ArrayList<ImageSource>();
                long total = 0;
                var evidence = ModelConversations.object().put("images", data.size());
                if (parsed.path("created").isIntegralNumber())
                    evidence.set("created", parsed.get("created"));
                for (var item : data) {
                    if (item.hasNonNull("b64_json")) {
                        if (!item.path("b64_json").isTextual()
                                || item.path("b64_json").asText().length()
                                        > (assets.maxBytes + 2L) / 3 * 4)
                            throw fail(502, "IMAGE_RESULT_LIMIT");
                        byte[] image;
                        try {
                            image = Base64.getDecoder().decode(item.path("b64_json").asText());
                        } catch (Exception e) {
                            throw fail(502, "IMAGE_BASE64_INVALID");
                        }
                        total += image.length;
                        if (image.length > assets.maxBytes || total > TOTAL_BYTES)
                            throw fail(502, "IMAGE_RESULT_LIMIT");
                        ModelAssets.image(image);
                        sources.add(new ImageSource("base64", item.path("b64_json").asText()));
                    } else if (item.path("url").isTextual()
                            && !item.path("url").asText().isBlank()
                            && item.path("url").asText().length() <= 8192) {
                        String source = item.path("url").asText();
                        if (source.contains(secret)
                                || source.contains(
                                        URLEncoder.encode(
                                                secret, java.nio.charset.StandardCharsets.UTF_8)))
                            throw fail(502, "IMAGE_SOURCE_CREDENTIAL_LEAK");
                        try (var ignored =
                                new ClientScope(
                                        client(
                                                resources,
                                                source,
                                                snapshot.path("baseUrl").asText(),
                                                30000,
                                                true))) {}
                        sources.add(new ImageSource("url", source));
                    } else throw fail(502, "IMAGE_RESULT_INVALID");
                }
                return new Result(
                        List.copyOf(sources),
                        parsed.path("usage").isObject() ? safeUsage(parsed.path("usage")) : null,
                        evidence);
            }
        } finally {
            close(client);
        }
    }

    record ClientScope(OkHttpClient client) implements AutoCloseable {
        public void close() {
            ModelMediaProvider.close(client);
        }
    }

    static JsonNode safeUsage(JsonNode raw) {
        var out = ModelConversations.object();
        for (String key :
                List.of(
                        "prompt_tokens",
                        "input_tokens",
                        "completion_tokens",
                        "output_tokens",
                        "total_tokens",
                        "cache_read_input_tokens",
                        "reasoning_tokens")) {
            var value = raw.path(key);
            if (value.isIntegralNumber() && value.asLong(-1) >= 0) out.set(key, value);
        }
        for (String key :
                List.of(
                        "prompt_tokens_details",
                        "completion_tokens_details",
                        "input_tokens_details",
                        "output_tokens_details")) {
            var detail = ModelConversations.object();
            for (String metric :
                    List.of(
                            "cached_tokens",
                            "reasoning_tokens",
                            "audio_tokens",
                            "text_tokens",
                            "image_tokens")) {
                var value = raw.path(key).path(metric);
                if (value.isIntegralNumber() && value.asLong(-1) >= 0) detail.set(metric, value);
            }
            if (!detail.isEmpty()) out.set(key, detail);
        }
        return out;
    }
}
