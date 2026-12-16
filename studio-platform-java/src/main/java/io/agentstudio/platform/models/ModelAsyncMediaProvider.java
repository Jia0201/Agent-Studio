package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;

import okhttp3.*;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/**
 * Protocol adapter only: no retries, background polling, persistence, or synthetic terminal states.
 */
final class ModelAsyncMediaProvider {
    enum State {
        PENDING,
        SUCCEEDED,
        FAILED,
        CANCELLED,
        UNKNOWN
    }

    /**
     * provider-content is a job identifier, never an arbitrary URL carrying provider credentials.
     */
    record Source(String kind, String value) {}

    record Submitted(String jobId, String requestId, JsonNode usage, JsonNode evidence) {}

    record Status(
            String jobId,
            State state,
            List<Source> assets,
            JsonNode usage,
            Double videoSeconds,
            String errorCode,
            JsonNode evidence) {}

    record CancelReceipt(
            boolean accepted, State confirmedState, String requestId, JsonNode evidence) {}

    interface AssetLoader {
        ModelAssets.Opened load(JsonNode fixedPin) throws Exception;
    }

    interface FileAssetLoader {
        ModelAssets.OpenedFile load(JsonNode fixedPin) throws Exception;
    }

    interface Listener {
        void call(Call call) throws Exception;
    }

    private record Reply(JsonNode body, String requestId) {}

    private static final int RESPONSE_LIMIT = 2 * 1024 * 1024;

    static Submitted submitFile(
            Resources resources,
            JsonNode snapshot,
            String secret,
            FileAssetLoader loader,
            Listener listener)
            throws Exception {
        validate(snapshot, secret);
        String adapter = adapter(snapshot);
        var files = new ArrayList<ModelAssets.OpenedFile>();
        try {
            long total = 0;
            for (var pin : snapshot.path("assetPins")) {
                if (loader == null) throw fail(503, "MODEL_ASSET_LOADER_UNAVAILABLE");
                var file = loader.load(pin);
                files.add(file);
                total += ModelMediaFiles.size(file.path(), 32L * 1024 * 1024);
                if (total > 32L * 1024 * 1024) throw fail(413, "MODEL_INPUT_ASSET_LIMIT");
                var info =
                        ModelMediaFiles.inspect(
                                file.path(),
                                file.metadata().path("mime").asText(),
                                32L * 1024 * 1024);
                if (!info.mime().startsWith("image/")) throw fail(400, "IMAGE_INPUT_REQUIRED");
            }
            RequestBody body;
            if (adapter.equals("openai")) {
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
                for (var file : files)
                    form.addFormDataPart(
                            "input_reference",
                            ModelAssets.filename(file.metadata().path("name").asText("reference")),
                            RequestBody.create(
                                    file.path().toFile(),
                                    MediaType.get(file.metadata().path("mime").asText())));
                body = form.build();
            } else
                body =
                        new RequestBody() {
                            public MediaType contentType() {
                                return MediaType.get("application/json");
                            }

                            public void writeTo(okio.BufferedSink sink) throws IOException {
                                try {
                                    sink.writeUtf8(
                                            "{\"model\":"
                                                    + json(snapshot.path("model"))
                                                    + ",\"parameters\":"
                                                    + json(snapshot.path("parameters"))
                                                    + ",\"input\":{");
                                    if (adapter.equals("dashscope-image")) {
                                        sink.writeUtf8(
                                                "\"messages\":[{\"role\":\"user\",\"content\":[");
                                        for (var file : files) {
                                            sink.writeUtf8("{\"image\":");
                                            writeData(sink, file);
                                            sink.writeUtf8("},");
                                        }
                                        sink.writeUtf8(
                                                "{\"text\":"
                                                        + json(snapshot.path("input"))
                                                        + "}]}]");
                                    } else {
                                        sink.writeUtf8(
                                                "\"prompt\":" + json(snapshot.path("input")));
                                        if (!files.isEmpty()) {
                                            sink.writeUtf8(",\"img_url\":");
                                            writeData(sink, files.get(0));
                                        }
                                    }
                                    sink.writeUtf8("}}");
                                } catch (IOException e) {
                                    throw e;
                                } catch (Exception e) {
                                    throw new IOException("MEDIA_REQUEST_ENCODING_FAILED", e);
                                }
                            }
                        };
            var reply =
                    exchange(
                            resources,
                            snapshot,
                            secret,
                            snapshot.at("/endpoint/requestUrl").asText(),
                            "POST",
                            body,
                            adapter.startsWith("dashscope-"),
                            false,
                            listener);
            var task = reply.body().at(adapter.equals("openai") ? "/id" : "/output/task_id");
            if (!task.isTextual() || !safeId(task.asText(), secret))
                throw new IOException("MODEL_MEDIA_SUBMISSION_UNKNOWN");
            return new Submitted(
                    task.asText(),
                    reply.requestId(),
                    usage(reply.body()),
                    evidence(reply, State.UNKNOWN));
        } finally {
            for (var file : files) file.close();
        }
    }

    private static void writeData(okio.BufferedSink sink, ModelAssets.OpenedFile file)
            throws Exception {
        String mime = file.metadata().path("mime").asText();
        if (!Set.of("image/png", "image/jpeg", "image/webp").contains(mime))
            throw fail(400, "IMAGE_INPUT_REQUIRED");
        sink.writeUtf8("\"data:" + mime + ";base64,");
        sink.flush();
        OutputStream nonClosing =
                new FilterOutputStream(sink.outputStream()) {
                    public void close() throws IOException {
                        flush();
                    }

                    public void write(byte[] b, int off, int length) throws IOException {
                        out.write(b, off, length);
                    }
                };
        try (var encoded = Base64.getEncoder().wrap(nonClosing);
                var input = Files.newInputStream(file.path())) {
            input.transferTo(encoded);
        }
        sink.writeUtf8("\"");
    }

    static Submitted submit(
            Resources resources,
            JsonNode snapshot,
            String secret,
            AssetLoader assets,
            Listener listener)
            throws Exception {
        String adapter = adapter(snapshot);
        validate(snapshot, secret);
        RequestBody body;
        if (adapter.equals("openai")) {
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
                var image = image(assets, pin);
                form.addFormDataPart(
                        "input_reference",
                        image.metadata().path("name").asText("reference"),
                        RequestBody.create(
                                image.bytes(),
                                MediaType.get(image.metadata().path("mime").asText())));
            }
            body = form.build();
        } else {
            var request =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("model", snapshot.path("model").asText());
            request.set("parameters", snapshot.path("parameters"));
            var input = request.putObject("input");
            if (adapter.equals("dashscope-image")) {
                var content =
                        input.putArray("messages")
                                .addObject()
                                .put("role", "user")
                                .putArray("content");
                for (var pin : snapshot.path("assetPins"))
                    content.addObject().put("image", data(image(assets, pin)));
                content.addObject().put("text", snapshot.path("input").asText());
            } else {
                input.put("prompt", snapshot.path("input").asText());
                if (!snapshot.path("assetPins").isEmpty())
                    input.put("img_url", data(image(assets, snapshot.path("assetPins").get(0))));
            }
            body = RequestBody.create(json(request), MediaType.get("application/json"));
        }
        var reply =
                exchange(
                        resources,
                        snapshot,
                        secret,
                        snapshot.at("/endpoint/requestUrl").asText(),
                        "POST",
                        body,
                        adapter.startsWith("dashscope-"),
                        false,
                        listener);
        var task = reply.body().at(adapter.equals("openai") ? "/id" : "/output/task_id");
        String id = task.asText();
        if (!task.isTextual() || !safeId(id, secret))
            throw new IOException("MODEL_MEDIA_SUBMISSION_UNKNOWN");
        return new Submitted(
                id, reply.requestId(), usage(reply.body()), evidence(reply, State.UNKNOWN));
    }

    static Status poll(
            Resources resources, JsonNode snapshot, String secret, String jobId, Listener listener)
            throws Exception {
        validate(snapshot, secret);
        job(jobId, secret);
        var reply =
                exchange(
                        resources,
                        snapshot,
                        secret,
                        url(snapshot, "statusUrlTemplate", jobId),
                        "GET",
                        null,
                        false,
                        false,
                        listener);
        verifyIdentity(snapshot, reply.body(), jobId, true);
        State state = state(snapshot, reply.body());
        var sources = new LinkedHashSet<Source>();
        if (state == State.SUCCEEDED) {
            if (adapter(snapshot).equals("openai"))
                sources.add(new Source("provider-content", jobId));
            else {
                var output = reply.body().path("output");
                if (adapter(snapshot).equals("dashscope-image"))
                    for (var choice : output.path("choices"))
                        for (var item : choice.path("message").path("content"))
                            source(resources, snapshot, secret, item.path("image"), sources);
                var results = output.path("results");
                if (results.isArray())
                    for (var item : results)
                        resultSource(resources, snapshot, secret, item, sources);
                else if (results.isObject())
                    resultSource(resources, snapshot, secret, results, sources);
                if (adapter(snapshot).equals("dashscope-video"))
                    source(resources, snapshot, secret, output.path("video_url"), sources);
            }
        }
        Double seconds =
                seconds(
                        adapter(snapshot).equals("openai")
                                ? reply.body().path("seconds")
                                : reply.body().at("/usage/duration"));
        return new Status(
                jobId,
                state,
                List.copyOf(sources),
                usage(reply.body()),
                seconds,
                errorCode(reply.body(), secret),
                evidence(reply, state));
    }

    static CancelReceipt cancel(
            Resources resources, JsonNode snapshot, String secret, String jobId, Listener listener)
            throws Exception {
        validate(snapshot, secret);
        job(jobId, secret);
        var reply =
                exchange(
                        resources,
                        snapshot,
                        secret,
                        url(snapshot, "cancelUrlTemplate", jobId),
                        adapter(snapshot).equals("openai") ? "DELETE" : "POST",
                        adapter(snapshot).equals("openai")
                                ? null
                                : RequestBody.create(new byte[0], null),
                        false,
                        true,
                        listener);
        verifyIdentity(snapshot, reply.body(), jobId, false);
        var identity =
                reply.body().at(adapter(snapshot).equals("openai") ? "/id" : "/output/task_id");
        State state =
                identity.isTextual() && identity.asText().equals(jobId)
                        ? state(snapshot, reply.body())
                        : State.UNKNOWN;
        return new CancelReceipt(true, state, reply.requestId(), evidence(reply, state));
    }

    private static String adapter(JsonNode snapshot) {
        return snapshot.at("/endpoint/adapter").asText(snapshot.path("protocol").asText());
    }

    private static void validate(JsonNode s, String secret) {
        String a = adapter(s), op = s.path("operation").asText();
        if (!(a.equals("openai") && op.equals("video")
                || a.equals("dashscope-video") && op.equals("video")
                || a.equals("dashscope-image") && Set.of("image", "image-edit").contains(op)))
            throw fail(501, "MODEL_ASYNC_ADAPTER_UNSUPPORTED");
        if (secret == null
                || secret.length() < 4
                || s.at("/endpoint/requestUrl").asText().isBlank()
                || s.path("baseUrl").asText().isBlank()
                || s.path("model").asText().isBlank()
                || !s.path("parameters").isObject()
                || !s.path("assetPins").isArray()) throw fail(400, "INVALID_ASYNC_SNAPSHOT");
        if (a.equals("dashscope-video") && s.path("assetPins").size() > 1)
            throw fail(400, "VIDEO_REFERENCE_LIMIT");
        if (s.path("assetPins").size() > 8) throw fail(400, "MEDIA_REFERENCE_LIMIT");
        if (op.equals("image-edit") && s.path("assetPins").isEmpty())
            throw fail(400, "IMAGE_INPUT_REQUIRED");
        for (String reserved :
                List.of(
                        "model",
                        "prompt",
                        "input",
                        "input_reference",
                        "messages",
                        "Authorization",
                        "api_key"))
            if (s.path("parameters").has(reserved)) throw fail(400, "RESERVED_MEDIA_PARAMETER");
    }

    private static ModelAssets.Opened image(AssetLoader loader, JsonNode pin) throws Exception {
        if (loader == null) throw fail(503, "MODEL_ASSET_LOADER_UNAVAILABLE");
        var opened = loader.load(pin);
        String mime = opened.metadata().path("mime").asText();
        if (!Set.of("image/png", "image/jpeg").contains(mime)
                || opened.bytes().length > 32 * 1024 * 1024)
            throw fail(400, "IMAGE_INPUT_REQUIRED");
        if (!ModelAssets.image(opened.bytes()).mime().equals(mime))
            throw fail(400, "IMAGE_MIME_MISMATCH");
        return opened;
    }

    private static String data(ModelAssets.Opened image) {
        return "data:"
                + image.metadata().path("mime").asText()
                + ";base64,"
                + Base64.getEncoder().encodeToString(image.bytes());
    }

    private static boolean safeId(String id, String secret) {
        return id.matches("[A-Za-z0-9_-]{1,200}") && !id.contains(secret);
    }

    private static void job(String id, String secret) {
        if (id == null || !safeId(id, secret)) throw fail(400, "INVALID_PROVIDER_JOB_ID");
    }

    private static String url(JsonNode s, String field, String id) {
        String template = s.at("/endpoint/" + field).asText();
        if (template.isBlank()) {
            if (field.equals("cancelUrlTemplate")) throw fail(409, "MODEL_CANCEL_UNSUPPORTED");
            if (s.at("/endpoint/addressMode").asText().equals("full-url"))
                throw fail(400, "MODEL_STATUS_ENDPOINT_REQUIRED");
            return s.path("baseUrl").asText().replaceAll("/$", "")
                    + (adapter(s).equals("openai") ? "/videos/" : "/api/v1/tasks/")
                    + id;
        }
        if (template.indexOf("{taskId}") < 0
                || template.indexOf("{taskId}") != template.lastIndexOf("{taskId}")
                || template.replace("{taskId}", "").contains("{")
                || template.replace("{taskId}", "").contains("}"))
            throw fail(400, "INVALID_TASK_URL_TEMPLATE");
        return template.replace("{taskId}", id);
    }

    private static Reply exchange(
            Resources resources,
            JsonNode snapshot,
            String secret,
            String url,
            String method,
            RequestBody body,
            boolean async,
            boolean emptyAllowed,
            Listener listener)
            throws Exception {
        if (url.contains(secret) || url.contains(URLEncoder.encode(secret, StandardCharsets.UTF_8)))
            throw fail(400, "MODEL_ENDPOINT_CREDENTIAL_LEAK");
        var client =
                ModelMediaProvider.client(
                        resources,
                        url,
                        snapshot.path("baseUrl").asText(),
                        snapshot.at("/endpoint/timeoutMs").asLong(120000),
                        false);
        try {
            var request =
                    new Request.Builder()
                            .url(url)
                            .header("Authorization", "Bearer " + secret)
                            .header("Accept", "application/json")
                            .method(method, body);
            if (async) request.header("X-DashScope-Async", "enable");
            var call = client.newCall(request.build());
            if (listener != null) listener.call(call);
            try (var response = call.execute()) {
                if (!response.isSuccessful()) throw fail(502, "MODEL_HTTP_" + response.code());
                byte[] bytes =
                        response.body() == null
                                ? new byte[0]
                                : response.body().byteStream().readNBytes(RESPONSE_LIMIT + 1);
                if (bytes.length > RESPONSE_LIMIT)
                    throw new IOException("MODEL_MEDIA_RESPONSE_LIMIT_UNKNOWN");
                JsonNode parsed;
                if (bytes.length == 0 && emptyAllowed)
                    parsed = ConfigurationStore.JSON.createObjectNode();
                else
                    try {
                        parsed =
                                ConfigurationStore.JSON
                                        .reader()
                                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                                        .readTree(bytes);
                    } catch (Exception e) {
                        throw new IOException("MODEL_MEDIA_RESPONSE_INCOMPLETE", e);
                    }
                if (parsed == null || !parsed.isObject())
                    throw new IOException("MODEL_MEDIA_RESPONSE_INCOMPLETE");
                if (emptyAllowed && parsed.hasNonNull("error"))
                    throw fail(502, "MODEL_CANCEL_REJECTED");
                String requestId = response.header("x-request-id", response.header("request-id"));
                if (requestId == null) requestId = parsed.path("request_id").asText(null);
                if (requestId != null
                        && (!requestId.matches("[A-Za-z0-9_.:-]{1,200}")
                                || requestId.contains(secret))) requestId = null;
                return new Reply(parsed, requestId);
            }
        } finally {
            ModelMediaProvider.close(client);
        }
    }

    private static void verifyIdentity(JsonNode s, JsonNode body, String id, boolean required)
            throws IOException {
        var actual = body.at(adapter(s).equals("openai") ? "/id" : "/output/task_id");
        if (required && (actual.isMissingNode() || actual.isNull())
                || !actual.isMissingNode()
                        && !actual.isNull()
                        && (!actual.isTextual() || !actual.asText().equals(id)))
            throw new IOException("MODEL_MEDIA_JOB_MISMATCH");
    }

    private static State state(JsonNode s, JsonNode body) {
        String status =
                body.at(adapter(s).equals("openai") ? "/status" : "/output/task_status")
                        .asText("")
                        .toLowerCase(Locale.ROOT);
        return switch (status) {
            case "completed", "succeeded" -> State.SUCCEEDED;
            case "failed" -> State.FAILED;
            case "cancelled", "canceled" -> State.CANCELLED;
            case "queued", "in_progress", "running", "pending" -> State.PENDING;
            default -> State.UNKNOWN;
        };
    }

    private static String errorCode(JsonNode body, String secret) {
        String code =
                body.at("/output/code")
                        .asText(body.at("/error/code").asText(body.path("code").asText()));
        return code.matches("[A-Za-z0-9_.-]{1,80}") && !code.contains(secret) ? code : null;
    }

    private static JsonNode usage(JsonNode body) {
        if (!body.path("usage").isObject()) return null;
        var out = (ObjectNode) ModelMediaProvider.safeUsage(body.path("usage"));
        for (String field : List.of("duration", "video_count", "image_count")) {
            var value = body.path("usage").path(field);
            if (value.isNumber() && Double.isFinite(value.asDouble()) && value.asDouble() >= 0)
                out.set(field, value);
        }
        return out;
    }

    private static Double seconds(JsonNode node) {
        try {
            double value = Double.parseDouble(node.asText());
            return Double.isFinite(value) && value >= 0 ? value : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static JsonNode evidence(Reply reply, State state) {
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("state", state.name().toLowerCase(Locale.ROOT));
        if (reply.requestId() != null) out.put("requestId", reply.requestId());
        return out;
    }

    private static void resultSource(
            Resources r, JsonNode snapshot, String secret, JsonNode item, Set<Source> sources) {
        for (String field : List.of("url", "image", "video_url"))
            if (item.path(field).isTextual()) {
                source(r, snapshot, secret, item.get(field), sources);
                break;
            }
    }

    private static void source(
            Resources r, JsonNode snapshot, String secret, JsonNode node, Set<Source> sources) {
        if (node.isMissingNode() || node.isNull()) return;
        if (!node.isTextual() || node.asText().isBlank() || node.asText().length() > 8192)
            throw fail(502, "MEDIA_SOURCE_INVALID");
        String value = node.asText();
        if (value.contains(secret)
                || value.contains(URLEncoder.encode(secret, StandardCharsets.UTF_8)))
            throw fail(502, "MEDIA_SOURCE_CREDENTIAL_LEAK");
        try (var ignored =
                new ModelMediaProvider.ClientScope(
                        ModelMediaProvider.client(
                                r, value, snapshot.path("baseUrl").asText(), 30000, true))) {}
        sources.add(new Source("url", value));
        if (sources.size() > 32) throw fail(502, "MEDIA_SOURCE_LIMIT");
    }
}
