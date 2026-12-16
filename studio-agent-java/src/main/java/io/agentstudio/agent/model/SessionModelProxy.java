package io.agentstudio.agent.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.*;
import java.io.*;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import io.agentstudio.agent.runtime.support.SessionCall;
import okhttp3.Request;

/** The credential and the destination come only from a freshly resolved platform pin. */
public final class SessionModelProxy {
    private SessionModelProxy() {}
    private static final ObjectMapper JSON = new ObjectMapper();

    public static CompletionResult complete(RuntimeModelConfig model, Set<String> approved,
            List<ChatMessage> messages, List<ToolDefinition> tools, SessionCall transport,
            StreamListener listener) throws Exception {
        return complete(model, approved, messages, tools, transport, listener, false);
    }

    public static CompletionResult complete(RuntimeModelConfig model, Set<String> approved,
            List<ChatMessage> messages, List<ToolDefinition> tools, SessionCall transport,
            StreamListener listener, boolean builder) throws Exception {
        return complete(model, approved, messages, tools, transport, listener, builder, null);
    }

    public static CompletionResult complete(RuntimeModelConfig model, Set<String> approved,
            List<ChatMessage> messages, List<ToolDefinition> tools, SessionCall transport,
            StreamListener listener, boolean builder, JsonNode media) throws Exception {
        boolean responses = "openai-responses".equals(model.protocol());
        boolean stream = !responses || builder;
        String url = responses || "openai-chat-full".equals(model.protocol()) ? model.baseUrl()
                : OpenAiCompatibleClient.chatCompletionsUri(model.baseUrl()).toString();
        var http = PinnedModelTransport.client(model.baseUrl(), approved, model.requestTimeout(),
                name -> List.of(InetAddress.getAllByName(name)));
        var body = OpenAiCompatibleClient.requestBody(model, messages, tools, stream);
        KnowledgeMessages.apply(body, model);
        var codec = responses ? new ResponsesCodec(model.apiKey()) : null;
        String raw = codec == null ? body.toString() : codec.request(body.toString(), stream);
        if (media != null && !media.isEmpty()) raw = attach(raw, media, responses);
        Request request = new Request.Builder().url(url)
                .header("Authorization", "Bearer " + model.apiKey())
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .post(SessionCall.once(raw.getBytes(StandardCharsets.UTF_8))).build();
        var cancel = transport.cancelled();
        if (cancel.get()) throw new InterruptedException();
        var call = http.newCall(request);
        transport.watch(call);
        try (var response = call.execute()) {
            if (response.code() != 200 || response.body() == null) throw new IOException("Model unavailable");
            var input = new Limited(response.body().byteStream());
            if (stream && response.header("Content-Type", "").startsWith("text/event-stream")) {
                if (responses) return OpenAiCompatibleClient.parseStream(
                        model, cancel, listener, input, new ResponsesFrames(codec));
                return OpenAiCompatibleClient.parseStream(model, cancel, listener, input);
            }
            String json = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            if (codec != null) json = codec.complete(json, false);
            var result = JSON.readTree(json);
            if (!result.at("/choices/0/message").isObject()) throw new IOException("Invalid model response");
            return OpenAiCompatibleClient.parseChecked(result, model.apiKey(), listener);
        } finally {
            http.connectionPool().evictAll();
        }
    }

    // Add only the current turn's verified bytes, after converting to the provider's wire format.
    static String attach(String raw, JsonNode media, boolean responses) throws IOException {
        var request = JSON.readTree(raw);
        var messages = request.path(responses ? "input" : "messages");
        for (int i = messages.size() - 1; i >= 0; i--) {
            var item = messages.get(i);
            if (!"user".equals(item.path("role").textValue())) continue;
            if (!item.path("content").isTextual()) throw new IOException("Invalid user message");
            String text = item.get("content").textValue();
            var parts = ((ObjectNode) item).putArray("content");
            parts.addObject().put("type", responses ? "input_text" : "text").put("text", text);
            for (var file : media) {
                String mime = file.path("mimeType").asText();
                if (!Set.of("image/png", "image/jpeg", "image/gif", "image/webp", "application/pdf").contains(mime)
                        || !file.path("contentBase64").isTextual()) throw new IOException("Invalid media");
                String data = "data:" + mime + ";base64," + file.get("contentBase64").textValue();
                if (mime.equals("application/pdf")) {
                    var part = parts.addObject().put("type", responses ? "input_file" : "file");
                    (responses ? part : part.putObject("file"))
                            .put("filename", file.path("name").asText()).put("file_data", data);
                } else if (responses) {
                    parts.addObject().put("type", "input_image").put("image_url", data);
                } else {
                    parts.addObject().put("type", "image_url").putObject("image_url").put("url", data);
                }
            }
            return request.toString();
        }
        throw new IOException("Missing user message");
    }

    /** Only the codec's verified response.completed can finish a Responses stream. */
    static final class ResponsesFrames implements StreamFrames {
        private final ResponsesCodec codec;
        private boolean completed;
        private String chunk;

        ResponsesFrames(ResponsesCodec codec) {
            this.codec = codec;
        }

        @Override public String next(BufferedReader source) throws IOException {
            if (completed) return null;
            var data = new StringBuilder();
            for (String line; (line = source.readLine()) != null; ) {
                if (line.startsWith("data:")) {
                    if (!data.isEmpty()) data.append('\n');
                    data.append(line.substring(5).stripLeading());
                    if (data.length() > 1 << 20) throw new IOException("Model event too large");
                } else if (line.isEmpty() && !data.isEmpty()) {
                    chunk = null;
                    completed = codec.event(data.toString(), value -> chunk = value);
                    if (chunk != null) return chunk;
                    data.setLength(0);
                }
            }
            throw new EOFException("Incomplete model stream");
        }
    }

    private static final class Limited extends FilterInputStream {
        private int remaining = 4 << 20;
        Limited(InputStream input) { super(input); }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            int read = super.read(b, off, Math.min(len, remaining + 1));
            if (read > 0 && (remaining -= read) < 0) throw new IOException("Model output too large");
            return read;
        }
        @Override public int read() throws IOException {
            int value = super.read();
            if (value >= 0 && --remaining < 0) throw new IOException("Model output too large");
            return value;
        }
    }
}
