package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;

import okhttp3.*;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Ordinary model playground HTTP transport. Never used for native Agent runs. */
final class ModelProvider {
    interface Sink {
        void call(Call call);

        void delta(String text) throws Exception;

        void usage(JsonNode usage) throws Exception;
    }

    static ObjectNode request(JsonNode snapshot) {
        String adapter = snapshot.path("endpoint").path("adapter").asText();
        var body = ConfigurationStore.JSON.createObjectNode();
        body.put("model", snapshot.path("model").asText()).put("stream", true);
        body.set("messages", snapshot.path("messages").deepCopy());
        snapshot.path("parameters")
                .fields()
                .forEachRemaining(
                        e -> {
                            if (!e.getKey().equals("system")) body.set(e.getKey(), e.getValue());
                        });
        if (adapter.equals("openai") && body.has("thinking_mode")) {
            switch (snapshot.at("/endpoint/parameterDialect").asText()) {
                case "deepseek" -> body.putObject("thinking").set("type", body.remove("thinking_mode"));
                case "qwen" -> body.put("enable_thinking",
                        "enabled".equals(body.remove("thinking_mode").textValue()));
            }
        }
        if (adapter.equals("anthropic")) {
            var messages = ConfigurationStore.JSON.createArrayNode();
            for (var m : snapshot.path("messages")) {
                if (m.path("role").asText().equals("system"))
                    body.put("system", m.path("content").asText());
                else messages.add(m);
            }
            body.set("messages", messages);
            if (!body.has("max_tokens")) body.put("max_tokens", 4096);
        }
        if (adapter.equals("openai-responses")) {
            body.set("input", body.remove("messages"));
            if (body.has("max_tokens")) body.set("max_output_tokens", body.remove("max_tokens"));
            if (body.has("reasoning_effort"))
                body.putObject("reasoning").set("effort", body.remove("reasoning_effort"));
        }
        return body;
    }

    static void execute(Resources resources, JsonNode snapshot, String secret, Sink sink)
            throws Exception {
        String url = snapshot.path("endpoint").path("requestUrl").asText();
        URI uri = URI.create(url);
        String base = snapshot.path("baseUrl").asText();
        boolean controlled =
                resources.testEndpoints.contains(base)
                        && url.startsWith(base.replaceAll("/$", "") + "/");
        if (!controlled) resources.modelEndpoint(url);
        var client =
                new OkHttpClient.Builder()
                        .proxy(Proxy.NO_PROXY)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .retryOnConnectionFailure(false)
                        .callTimeout(
                                snapshot.path("endpoint").path("timeoutMs").asLong(120000),
                                TimeUnit.MILLISECONDS)
                        .dns(
                                host -> {
                                    if (!host.equals(uri.getHost()))
                                        throw new UnknownHostException("Host mismatch");
                                    var addresses = List.of(InetAddress.getAllByName(host));
                                    if (!controlled
                                            && addresses.stream()
                                                    .anyMatch(
                                                            v -> !CredentialProbe.publicAddress(v)))
                                        throw new UnknownHostException(
                                                "Non-public endpoint rejected");
                                    return addresses;
                                })
                        .build();
        String adapter = snapshot.path("endpoint").path("adapter").asText();
        var req =
                new Request.Builder()
                        .url(url)
                        .header("Accept", "text/event-stream")
                        .post(
                                RequestBody.create(
                                        json(request(snapshot)),
                                        MediaType.get("application/json")));
        if (adapter.equals("anthropic"))
            req.header("x-api-key", secret).header("anthropic-version", "2023-06-01");
        else req.header("Authorization", "Bearer " + secret);
        Call call = client.newCall(req.build());
        var protectedStream = new CredentialSafeStream(secret, sink);
        protectedStream.call(call);
        try (var response = call.execute()) {
            if (!response.isSuccessful()) throw fail(502, "MODEL_HTTP_" + response.code());
            if (response.body() == null) throw new IOException("MODEL_EMPTY_RESPONSE");
            boolean terminal = false;
            var data = new StringBuilder();
            try (var reader =
                    new BufferedReader(
                            new InputStreamReader(
                                    response.body().byteStream(),
                                    java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                int frameBytes = 0;
                while ((line = reader.readLine()) != null) {
                    frameBytes += line.length();
                    if (frameBytes > 1_048_576) throw new IOException("MODEL_EVENT_TOO_LARGE");
                    if (line.isEmpty()) {
                        if (!data.isEmpty()) {
                            terminal |= frame(data.toString(), adapter, protectedStream);
                            data.setLength(0);
                        }
                        frameBytes = 0;
                        if (terminal) break;
                    } else if (line.startsWith("data:")) {
                        if (!data.isEmpty()) data.append('\n');
                        data.append(line.substring(5).stripLeading());
                    }
                }
            }
            if (!terminal) throw new IOException("MODEL_STREAM_INCOMPLETE");
            protectedStream.finish();
        } finally {
            client.connectionPool().evictAll();
            client.dispatcher().executorService().shutdown();
        }
    }

    static boolean frame(String text, String adapter, Sink sink) throws Exception {
        if (text.equals("[DONE]")) return true;
        JsonNode event = ConfigurationStore.JSON.readTree(text);
        if (event.has("error") || event.path("type").asText().equals("error"))
            throw fail(502, "MODEL_STREAM_ERROR");
        if (adapter.equals("anthropic")) {
            String type = event.path("type").asText();
            if (type.equals("content_block_delta")
                    && event.path("delta").path("type").asText().equals("text_delta"))
                sink.delta(event.path("delta").path("text").asText());
            if (event.path("message").has("usage")) sink.usage(event.path("message").path("usage"));
            if (event.has("usage")) sink.usage(event.get("usage"));
            return type.equals("message_stop");
        }
        if (adapter.equals("openai-responses")) {
            String type = event.path("type").asText();
            if (type.equals("response.output_text.delta")) sink.delta(event.path("delta").asText());
            if (type.equals("response.failed") || type.equals("response.incomplete"))
                throw fail(502, "MODEL_RESPONSE_INCOMPLETE");
            if (type.equals("response.completed")) {
                if (event.path("response").has("usage"))
                    sink.usage(event.path("response").get("usage"));
                return true;
            }
            return false;
        }
        for (var choice : event.path("choices")) {
            if (choice.path("delta").path("content").isTextual())
                sink.delta(choice.path("delta").path("content").asText());
            if (choice.path("delta").has("tool_calls"))
                throw fail(400, "PLAYGROUND_TOOL_EXECUTION_UNSUPPORTED");
        }
        if (event.hasNonNull("usage")) sink.usage(event.get("usage"));
        return false;
    }
}
