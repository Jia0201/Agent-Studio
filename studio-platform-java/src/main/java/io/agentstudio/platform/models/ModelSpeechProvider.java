package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;

import okhttp3.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Fixed OpenAI speech requests. Transport never retries a POST or interprets network loss as
 * failure proof.
 */
final class ModelSpeechProvider {
    static final Set<String> OPERATIONS = Set.of("tts", "asr");
    static final int MAX_AUDIO_BYTES = 32 * 1024 * 1024, MAX_JSON_BYTES = 2 * 1024 * 1024;
    static final Set<String> FORMATS = Set.of("mp3", "wav", "aac", "flac", "opus");

    record AudioInput(byte[] bytes, String mime, String name) {}

    record AudioFormat(String mime, String extension) {}

    record Result(
            byte[] audio,
            String mime,
            String name,
            String text,
            JsonNode usage,
            JsonNode evidence) {}

    interface AssetLoader {
        AudioInput load(JsonNode pin) throws Exception;
    }

    interface FileAssetLoader {
        ModelAssets.OpenedFile load(JsonNode pin) throws Exception;
    }

    record FileResult(
            Path audioFile,
            String mime,
            String name,
            String text,
            JsonNode usage,
            JsonNode evidence)
            implements AutoCloseable {
        public void close() throws IOException {
            if (audioFile != null) Files.deleteIfExists(audioFile);
        }
    }

    interface Listener {
        void call(Call call) throws Exception;
    }

    static final class SpeechUnknownException extends IOException {
        SpeechUnknownException(String code) {
            super(code);
        }

        SpeechUnknownException(String code, Throwable cause) {
            super(code, cause);
        }
    }

    /**
     * Production path: neither the multipart audio input nor binary response is materialized as
     * byte[].
     */
    static FileResult executeFile(
            Resources resources,
            JsonNode snapshot,
            String secret,
            FileAssetLoader loader,
            Listener listener,
            int outputLimit)
            throws Exception {
        var debug = request(snapshot);
        boolean speech = snapshot.path("operation").asText().equals("tts");
        ModelAssets.OpenedFile input = null;
        Path output = null;
        boolean retained = false;
        try {
            RequestBody body;
            if (speech) body = RequestBody.create(json(debug), MediaType.get("application/json"));
            else {
                if (loader == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
                input = loader.load(snapshot.at("/assetPins/0"));
                if (input == null) throw fail(404, "ASSET_NOT_FOUND");
                ModelMediaFiles.size(input.path(), MAX_AUDIO_BYTES);
                var info =
                        ModelMediaFiles.inspect(
                                input.path(),
                                input.metadata().path("mime").asText(),
                                MAX_AUDIO_BYTES);
                if (!info.mime().startsWith("audio/")) throw fail(400, "ASR_AUDIO_REQUIRED");
                String name = ModelAssets.filename(input.metadata().path("name").asText());
                var form =
                        new MultipartBody.Builder()
                                .setType(MultipartBody.FORM)
                                .addFormDataPart("model", snapshot.path("model").asText());
                snapshot.path("parameters")
                        .fields()
                        .forEachRemaining(
                                e ->
                                        form.addFormDataPart(
                                                e.getKey(),
                                                e.getValue().isTextual()
                                                        ? e.getValue().asText()
                                                        : e.getValue().toString()));
                form.addFormDataPart(
                        "file",
                        name,
                        RequestBody.create(input.path().toFile(), MediaType.get(info.mime())));
                body = form.build();
            }
            String url = snapshot.at("/endpoint/requestUrl").asText();
            var client =
                    ModelMediaProvider.client(
                            resources,
                            url,
                            snapshot.path("baseUrl").asText(),
                            snapshot.at("/endpoint/timeoutMs").asLong(120000),
                            false);
            try {
                var call =
                        client.newCall(
                                new Request.Builder()
                                        .url(url)
                                        .header("Authorization", "Bearer " + secret)
                                        .header("Accept", speech ? "audio/*" : "application/json")
                                        .post(body)
                                        .build());
                listener.call(call);
                try (var response = call.execute()) {
                    if (!response.isSuccessful()) throw fail(502, "MODEL_HTTP_" + response.code());
                    if (response.body() == null)
                        throw new SpeechUnknownException("MODEL_SPEECH_RESPONSE_EMPTY");
                    String mime =
                            response.header("Content-Type", "")
                                    .split(";", 2)[0]
                                    .strip()
                                    .toLowerCase(Locale.ROOT);
                    if (speech) {
                        if (response.body().contentLength() > outputLimit)
                            throw new SpeechUnknownException("MODEL_SPEECH_RESPONSE_LIMIT");
                        output = ModelMediaFiles.temporary();
                        long count;
                        try {
                            count =
                                    ModelMediaFiles.copy(
                                            response.body().byteStream(), output, outputLimit);
                        } catch (ConfigurationStore.Failure tooLarge) {
                            throw new SpeechUnknownException(
                                    "MODEL_SPEECH_RESPONSE_LIMIT", tooLarge);
                        }
                        if (count == 0
                                || response.body().contentLength() >= 0
                                        && count != response.body().contentLength())
                            throw new SpeechUnknownException("MODEL_SPEECH_RESPONSE_INCOMPLETE");
                        ModelAssets.ImageInfo info;
                        try {
                            info = ModelMediaFiles.inspect(output, mime, outputLimit);
                        } catch (Exception invalid) {
                            throw new SpeechUnknownException("MODEL_SPEECH_AUDIO_INVALID", invalid);
                        }
                        String extension = audioExtension(info.mime());
                        if (!extension.equals(
                                snapshot.at("/parameters/response_format").asText("mp3")))
                            throw new SpeechUnknownException("MODEL_SPEECH_FORMAT_MISMATCH");
                        retained = true;
                        return new FileResult(
                                output,
                                info.mime(),
                                "speech." + extension,
                                null,
                                null,
                                ConfigurationStore.JSON
                                        .createObjectNode()
                                        .put("mime", info.mime())
                                        .put("bytes", count)
                                        .put("format", extension));
                    }
                    if (!mime.equals("application/json") && !mime.endsWith("+json"))
                        throw new SpeechUnknownException("MODEL_ASR_CONTENT_TYPE_INVALID");
                    byte[] bytes = bounded(response.body(), MAX_JSON_BYTES);
                    JsonNode parsed;
                    try {
                        parsed =
                                ConfigurationStore.JSON
                                        .reader()
                                        .with(
                                                com.fasterxml.jackson.databind
                                                        .DeserializationFeature
                                                        .FAIL_ON_TRAILING_TOKENS)
                                        .readTree(bytes);
                    } catch (Exception invalid) {
                        throw new SpeechUnknownException("MODEL_ASR_RESPONSE_INCOMPLETE", invalid);
                    }
                    if (parsed == null || !parsed.isObject())
                        throw new SpeechUnknownException("MODEL_ASR_RESPONSE_INVALID");
                    if (parsed.hasNonNull("error")) throw fail(502, "MODEL_ASR_ERROR");
                    if (!parsed.path("text").isTextual()
                            || parsed.path("text").asText().length() > 1_000_000)
                        throw new SpeechUnknownException("MODEL_ASR_RESPONSE_INVALID");
                    String text = redact(parsed.path("text").asText(), secret);
                    var evidence = ConfigurationStore.JSON.createObjectNode().put("text", text);
                    if (parsed.path("language").isTextual()
                            && parsed.path("language").asText().length() <= 80)
                        evidence.put("language", redact(parsed.path("language").asText(), secret));
                    if (parsed.path("duration").isNumber()
                            && Double.isFinite(parsed.path("duration").asDouble())
                            && parsed.path("duration").asDouble() >= 0)
                        evidence.set("duration", parsed.get("duration"));
                    JsonNode usage = null;
                    if (parsed.path("usage").isObject()) {
                        var safe = (ObjectNode) ModelMediaProvider.safeUsage(parsed.path("usage"));
                        for (String key : List.of("seconds", "duration", "audio_seconds")) {
                            var value = parsed.path("usage").path(key);
                            if (value.isNumber()
                                            && Double.isFinite(value.asDouble())
                                            && value.asDouble() >= 0
                                    || value.isTextual()
                                            && value.asText()
                                                    .matches("[0-9]{1,18}(\\.[0-9]{1,9})?"))
                                safe.set(key, value);
                        }
                        if (!safe.isEmpty()) usage = safe;
                    }
                    return new FileResult(null, null, null, text, usage, evidence);
                } catch (SpeechUnknownException e) {
                    throw e;
                } catch (IOException e) {
                    throw new SpeechUnknownException("MODEL_SPEECH_RESULT_UNKNOWN", e);
                }
            } finally {
                ModelMediaProvider.close(client);
            }
        } finally {
            if (input != null) input.close();
            if (!retained && output != null) Files.deleteIfExists(output);
        }
    }

    static String audioExtension(String mime) {
        return switch (mime) {
            case "audio/mpeg" -> "mp3";
            case "audio/wav" -> "wav";
            case "audio/aac" -> "aac";
            case "audio/flac" -> "flac";
            case "audio/ogg" -> "opus";
            default -> throw fail(400, "AUDIO_FORMAT_UNSUPPORTED");
        };
    }

    static ObjectNode request(JsonNode snapshot) {
        validate(snapshot);
        var body =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("model", snapshot.path("model").asText());
        if (snapshot.path("operation").asText().equals("tts"))
            body.put("input", snapshot.path("input").asText()).put("voice", "alloy");
        snapshot.path("parameters")
                .fields()
                .forEachRemaining(e -> body.set(e.getKey(), e.getValue()));
        if (snapshot.path("operation").asText().equals("asr")) {
            var pin = snapshot.path("assetPins").get(0);
            var file = body.putObject("file");
            for (String key : List.of("id", "revision", "sha256", "mime", "size"))
                if (pin.has(key)) file.set(key, pin.get(key));
        }
        return body;
    }

    static void validate(JsonNode snapshot) {
        String op = snapshot.path("operation").asText();
        if (!OPERATIONS.contains(op)) throw fail(400, "INVALID_SPEECH_OPERATION");
        if (!snapshot.at("/endpoint/adapter").asText().equals("openai"))
            throw fail(501, "MODEL_SPEECH_ADAPTER_NOT_MIGRATED");
        required(snapshot, "model", 512);
        if (op.equals("tts")) required(snapshot, "input", 64000);
        var parameters = snapshot.path("parameters");
        if (!parameters.isMissingNode() && !parameters.isObject())
            throw fail(400, "INVALID_PARAMETERS");
        for (String reserved : List.of("model", "input", "file", "stream", "messages", "system"))
            if (parameters.has(reserved)) throw fail(400, "SPEECH_RESERVED_PARAMETER");
        parameters
                .fields()
                .forEachRemaining(
                        e -> {
                            if (!e.getKey().matches("[A-Za-z_][A-Za-z0-9_]{0,63}")
                                    || e.getValue().isContainerNode()
                                    || e.getValue().isNull())
                                throw fail(400, "INVALID_SPEECH_PARAMETER");
                        });
        var pins = snapshot.path("assetPins");
        if (op.equals("tts")) {
            if (!pins.isMissingNode() && (!pins.isArray() || !pins.isEmpty()))
                throw fail(400, "TTS_ATTACHMENTS_UNSUPPORTED");
            if (!FORMATS.contains(parameters.path("response_format").asText("mp3")))
                throw fail(400, "AUDIO_FORMAT_UNSUPPORTED");
        } else {
            if (!pins.isArray() || pins.size() != 1) throw fail(400, "ASR_SINGLE_AUDIO_REQUIRED");
            if (parameters.has("response_format")
                    && !Set.of("json", "verbose_json")
                            .contains(parameters.path("response_format").asText()))
                throw fail(400, "ASR_RESPONSE_FORMAT_UNSUPPORTED");
        }
    }

    static Result execute(
            Resources resources,
            JsonNode snapshot,
            String secret,
            AssetLoader loader,
            Listener listener)
            throws Exception {
        var debugRequest = request(snapshot);
        String operation = snapshot.path("operation").asText();
        RequestBody body;
        if (operation.equals("tts"))
            body = RequestBody.create(json(debugRequest), MediaType.get("application/json"));
        else {
            if (loader == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
            var input = loader.load(snapshot.path("assetPins").get(0));
            if (input == null) throw fail(404, "ASSET_NOT_FOUND");
            AudioFormat format = audio(input.bytes(), input.mime());
            String name = input.name();
            if (name == null
                    || name.isBlank()
                    || name.length() > 160
                    || name.chars().anyMatch(c -> c < 32 || c == 127)
                    || name.contains("/")
                    || name.contains("\\")) throw fail(400, "INVALID_ASSET_NAME");
            var form =
                    new MultipartBody.Builder()
                            .setType(MultipartBody.FORM)
                            .addFormDataPart("model", snapshot.path("model").asText());
            snapshot.path("parameters")
                    .fields()
                    .forEachRemaining(
                            e ->
                                    form.addFormDataPart(
                                            e.getKey(),
                                            e.getValue().isTextual()
                                                    ? e.getValue().asText()
                                                    : e.getValue().toString()));
            form.addFormDataPart(
                    "file", name, RequestBody.create(input.bytes(), MediaType.get(format.mime())));
            body = form.build();
        }
        String url = snapshot.at("/endpoint/requestUrl").asText();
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
                            .header(
                                    "Accept",
                                    operation.equals("tts") ? "audio/*" : "application/json")
                            .post(body)
                            .build();
            Call call = client.newCall(request);
            listener.call(call);
            try (var response = call.execute()) {
                if (!response.isSuccessful()) throw fail(502, "MODEL_HTTP_" + response.code());
                if (response.body() == null)
                    throw new SpeechUnknownException("MODEL_SPEECH_RESPONSE_EMPTY");
                String mime =
                        response.header("Content-Type", "")
                                .split(";", 2)[0]
                                .strip()
                                .toLowerCase(Locale.ROOT);
                if (operation.equals("tts")) {
                    byte[] bytes = bounded(response.body(), MAX_AUDIO_BYTES);
                    AudioFormat format;
                    try {
                        format = audio(bytes, mime);
                    } catch (ConfigurationStore.Failure invalid) {
                        throw new SpeechUnknownException("MODEL_SPEECH_AUDIO_INVALID", invalid);
                    }
                    String expected = snapshot.at("/parameters/response_format").asText("mp3");
                    if (!format.extension().equals(expected))
                        throw new SpeechUnknownException("MODEL_SPEECH_FORMAT_MISMATCH");
                    var evidence =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("mime", format.mime())
                                    .put("bytes", bytes.length)
                                    .put("format", format.extension());
                    return new Result(
                            bytes,
                            format.mime(),
                            "speech." + format.extension(),
                            null,
                            null,
                            evidence);
                }
                if (!mime.equals("application/json") && !mime.endsWith("+json"))
                    throw new SpeechUnknownException("MODEL_ASR_CONTENT_TYPE_INVALID");
                byte[] bytes = bounded(response.body(), MAX_JSON_BYTES);
                JsonNode parsed;
                try {
                    parsed =
                            ConfigurationStore.JSON
                                    .reader()
                                    .with(
                                            com.fasterxml.jackson.databind.DeserializationFeature
                                                    .FAIL_ON_TRAILING_TOKENS)
                                    .readTree(bytes);
                } catch (Exception invalid) {
                    throw new SpeechUnknownException("MODEL_ASR_RESPONSE_INCOMPLETE", invalid);
                }
                if (parsed == null || !parsed.isObject())
                    throw new SpeechUnknownException("MODEL_ASR_RESPONSE_INVALID");
                if (parsed.hasNonNull("error")) throw fail(502, "MODEL_ASR_ERROR");
                if (!parsed.path("text").isTextual()
                        || parsed.path("text").asText().length() > 1_000_000)
                    throw new SpeechUnknownException("MODEL_ASR_RESPONSE_INVALID");
                String text = redact(parsed.path("text").asText(), secret);
                var evidence = ConfigurationStore.JSON.createObjectNode();
                evidence.put("text", text);
                if (parsed.path("language").isTextual()
                        && parsed.path("language").asText().length() <= 80)
                    evidence.put("language", redact(parsed.path("language").asText(), secret));
                if (parsed.path("duration").isNumber()
                        && Double.isFinite(parsed.path("duration").asDouble())
                        && parsed.path("duration").asDouble() >= 0)
                    evidence.set("duration", parsed.get("duration"));
                JsonNode usage = null;
                if (parsed.path("usage").isObject()) {
                    var safe = (ObjectNode) ModelMediaProvider.safeUsage(parsed.path("usage"));
                    for (String key : List.of("seconds", "duration", "audio_seconds")) {
                        var value = parsed.path("usage").path(key);
                        if (value.isNumber()
                                        && Double.isFinite(value.asDouble())
                                        && value.asDouble() >= 0
                                || value.isTextual()
                                        && value.asText().matches("[0-9]{1,18}(\\.[0-9]{1,9})?"))
                            safe.set(key, value);
                    }
                    if (!safe.isEmpty()) usage = safe;
                }
                return new Result(null, null, null, text, usage, evidence);
            } catch (SpeechUnknownException e) {
                throw e;
            } catch (IOException e) {
                throw new SpeechUnknownException("MODEL_SPEECH_RESULT_UNKNOWN", e);
            }
        } finally {
            ModelMediaProvider.close(client);
        }
    }

    private static byte[] bounded(ResponseBody body, int limit) throws IOException {
        if (body.contentLength() > limit)
            throw new SpeechUnknownException("MODEL_SPEECH_RESPONSE_LIMIT");
        byte[] bytes = body.byteStream().readNBytes(limit + 1);
        if (bytes.length > limit) throw new SpeechUnknownException("MODEL_SPEECH_RESPONSE_LIMIT");
        if (bytes.length == 0 || body.contentLength() >= 0 && bytes.length != body.contentLength())
            throw new SpeechUnknownException("MODEL_SPEECH_RESPONSE_INCOMPLETE");
        return bytes;
    }

    static AudioFormat audio(byte[] bytes, String declared) {
        if (bytes == null || bytes.length == 0) throw fail(400, "AUDIO_EMPTY");
        if (bytes.length > MAX_AUDIO_BYTES) throw fail(413, "AUDIO_TOO_LARGE");
        String mime =
                declared == null ? "" : declared.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        if (mime.equals("audio/x-wav")) mime = "audio/wav";
        if (mime.equals("audio/mp3")) mime = "audio/mpeg";
        AudioFormat detected;
        if (starts(bytes, 0, "RIFF") && starts(bytes, 8, "WAVE") && bytes.length >= 44) {
            wav(bytes);
            detected = new AudioFormat("audio/wav", "wav");
        } else if (flac(bytes)) detected = new AudioFormat("audio/flac", "flac");
        else if (opus(bytes)) detected = new AudioFormat("audio/ogg", "opus");
        else if (bytes.length >= 7
                && (bytes[0] & 255) == 255
                && (bytes[1] & 246) == 240
                && aacLength(bytes) >= 7
                && aacLength(bytes) <= bytes.length) detected = new AudioFormat("audio/aac", "aac");
        else if (mp3(bytes)) detected = new AudioFormat("audio/mpeg", "mp3");
        else throw fail(400, "AUDIO_FORMAT_UNSUPPORTED");
        if (!mime.equals("application/octet-stream")
                && !mime.equals(detected.mime())
                && !(mime.equals("audio/opus") && detected.extension().equals("opus")))
            throw fail(400, "AUDIO_MIME_MISMATCH");
        return detected;
    }

    private static String redact(String text, String secret) {
        return secret == null || secret.isEmpty()
                ? text
                : text.replace(secret, "[REDACTED]")
                        .replace(
                                java.net.URLEncoder.encode(secret, StandardCharsets.UTF_8),
                                "[REDACTED]");
    }

    private static void wav(byte[] bytes) {
        if (u32(bytes, 4) + 8 != bytes.length) throw fail(400, "AUDIO_CONTAINER_INCOMPLETE");
        boolean format = false, data = false;
        int offset = 12;
        while (offset + 8 <= bytes.length) {
            long length = u32(bytes, offset + 4);
            long next = offset + 8L + length + (length & 1);
            if (next > bytes.length) throw fail(400, "AUDIO_CONTAINER_INCOMPLETE");
            if (starts(bytes, offset, "fmt ")) {
                if (length < 16) throw fail(400, "AUDIO_CONTAINER_INVALID");
                format = true;
            }
            if (starts(bytes, offset, "data")) {
                if (length == 0) throw fail(400, "AUDIO_EMPTY");
                data = true;
            }
            offset = (int) next;
        }
        if (offset != bytes.length || !format || !data) throw fail(400, "AUDIO_CONTAINER_INVALID");
    }

    private static boolean flac(byte[] bytes) {
        if (!starts(bytes, 0, "fLaC")
                || bytes.length <= 42
                || (bytes[4] & 127) != 0
                || (bytes[5] & 255) != 0
                || (bytes[6] & 255) != 0
                || (bytes[7] & 255) != 34) return false;
        int offset = 4;
        while (offset + 4 <= bytes.length) {
            boolean last = (bytes[offset] & 128) != 0;
            int length =
                    (bytes[offset + 1] & 255) << 16
                            | (bytes[offset + 2] & 255) << 8
                            | (bytes[offset + 3] & 255);
            offset += 4;
            if (length > bytes.length - offset) return false;
            offset += length;
            if (last)
                return offset + 4 < bytes.length
                        && (bytes[offset] & 255) == 255
                        && (bytes[offset + 1] & 254) == 248;
        }
        return false;
    }

    private static boolean opus(byte[] bytes) {
        if (!starts(bytes, 0, "OggS") || !contains(bytes, "OpusHead", 512)) return false;
        int offset = 0;
        boolean end = false;
        while (offset < bytes.length) {
            if (offset + 27 > bytes.length
                    || !starts(bytes, offset, "OggS")
                    || bytes[offset + 4] != 0) return false;
            int segments = bytes[offset + 26] & 255;
            if (offset + 27 + segments > bytes.length) return false;
            int size = 0;
            for (int i = 0; i < segments; i++) size += bytes[offset + 27 + i] & 255;
            end = (bytes[offset + 5] & 4) != 0;
            offset += 27 + segments + size;
            if (offset > bytes.length) return false;
        }
        return end;
    }

    private static int aacLength(byte[] bytes) {
        return (bytes[3] & 3) << 11 | (bytes[4] & 255) << 3 | (bytes[5] & 224) >> 5;
    }

    private static boolean mp3(byte[] bytes) {
        int offset = 0;
        if (starts(bytes, 0, "ID3")) {
            if (bytes.length < 10) return false;
            for (int i = 6; i < 10; i++) if ((bytes[i] & 128) != 0) return false;
            offset =
                    10
                            + ((bytes[6] & 127) << 21)
                            + ((bytes[7] & 127) << 14)
                            + ((bytes[8] & 127) << 7)
                            + (bytes[9] & 127);
            if ((bytes[5] & 16) != 0) offset += 10;
        }
        if (offset + 4 > bytes.length) return false;
        int first = bytes[offset] & 255,
                second = bytes[offset + 1] & 255,
                third = bytes[offset + 2] & 255;
        int version = second >> 3 & 3,
                layer = second >> 1 & 3,
                bitrate = third >> 4,
                rate = third >> 2 & 3;
        if (first != 255
                || (second & 224) != 224
                || version == 1
                || layer == 0
                || bitrate == 0
                || bitrate == 15
                || rate == 3) return false;
        int[][] mpeg1 = {
            {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320},
            {0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384},
            {0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448}
        };
        int kbps =
                version == 3
                        ? mpeg1[layer - 1][bitrate]
                        : (layer == 3
                                ? new int[] {
                                            0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192,
                                            224, 256
                                        }
                                        [bitrate]
                                : new int[] {
                                            0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144,
                                            160
                                        }
                                        [bitrate]);
        int hz = new int[] {44100, 48000, 32000}[rate] / (version == 3 ? 1 : version == 2 ? 2 : 4),
                padding = third >> 1 & 1;
        int length =
                layer == 3
                        ? (12 * kbps * 1000 / hz + padding) * 4
                        : (layer == 1 && version != 3 ? 72 : 144) * kbps * 1000 / hz + padding;
        return length >= 4 && offset + length <= bytes.length;
    }

    private static long u32(byte[] bytes, int offset) {
        return (bytes[offset] & 255L)
                | ((bytes[offset + 1] & 255L) << 8)
                | ((bytes[offset + 2] & 255L) << 16)
                | ((bytes[offset + 3] & 255L) << 24);
    }

    private static boolean starts(byte[] bytes, int offset, String value) {
        byte[] prefix = value.getBytes(StandardCharsets.US_ASCII);
        if (bytes.length < offset + prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if (bytes[offset + i] != prefix[i]) return false;
        return true;
    }

    private static boolean contains(byte[] bytes, String value, int limit) {
        for (int i = 0; i < Math.min(bytes.length, limit); i++)
            if (starts(bytes, i, value)) return true;
        return false;
    }
}
