package io.agentstudio.agent.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.KnowledgeMessages;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.*;
import java.io.*;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import io.agentstudio.agent.runtime.support.SessionCall;

/** The credential and the destination come only from a freshly resolved platform pin. */
public final class SessionModelProxy {
    private SessionModelProxy() {}
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Shared by model resolution, context expansion, retries and the first provider response. */
    public static long firstDeadline(SessionCall transport, long deadline) {
        return firstDeadline(transport, deadline, Long.MAX_VALUE);
    }

    public static long firstDeadline(SessionCall transport, long deadline, long modelTimeoutNanos) {
        return ModelTiming.firstDeadline(transport, deadline, modelTimeoutNanos);
    }

    /** A failed credential or media lookup belongs to the inference, before its first provider attempt. */
    public static <T> T prepare(SessionCall transport, Callable<T> lookup) throws Exception {
        var timing = ModelTiming.current(transport);
        boolean prepared = false;
        try {
            var value = lookup.call();
            prepared = true;
            return value;
        } catch (InterruptedIOException timeout) {
            throw preparationTimeout(transport, timing);
        } finally {
            if (!prepared) timing.stopPreparation(transport);
        }
    }

    private static ModelFailure preparationTimeout(SessionCall transport, ModelTiming timing)
            throws InterruptedException {
        if (transport.cancelled().get() || Thread.currentThread().isInterrupted() || transport.remainingNanos() <= 0)
            throw new InterruptedException();
        var failure = new ModelFailure(System.nanoTime() - timing.start >= timing.firstTimeout
                ? "FIRST_RESPONSE_TIMEOUT" : "TIMEOUT");
        timing.failure = failure.code();
        return failure;
    }

    /** Observe the next call on this transport, bounded by the active turn's absolute nanoTime deadline. */
    public static ModelTiming observe(SessionCall transport, long deadline) {
        return ModelTiming.observe(transport, deadline);
    }

    public static CompletionResult complete(RuntimeModelConfig model, Set<String> approved,
            List<ChatMessage> messages, List<ToolDefinition> tools, SessionCall transport,
            StreamListener listener) throws Exception {
        return complete(model, approved, messages, tools, transport, listener, null);
    }

    public static CompletionResult complete(RuntimeModelConfig model, Set<String> approved,
            List<ChatMessage> messages, List<ToolDefinition> tools, SessionCall transport,
            StreamListener listener, JsonNode media) throws Exception {
        return complete(model, approved, messages, tools, transport, listener, media, false);
    }

    /** Only the server-owned proposal builder opts into strict Chat completion checks. */
    public static CompletionResult complete(RuntimeModelConfig model, Set<String> approved,
            List<ChatMessage> messages, List<ToolDefinition> tools, SessionCall transport,
            StreamListener listener, JsonNode media, boolean requireCompleteChat) throws Exception {
        var timing = ModelTiming.take(transport);
        try {
            if (transport.cancelled().get()) throw new InterruptedException();
            return invoke(model, approved, messages, tools, transport, listener, media, requireCompleteChat, timing);
        } catch (KnowledgeMessages.Timeout timeout) {
            throw preparationTimeout(transport, timing);
        } catch (IOException error) {
            if (transport.cancelled().get() || Thread.currentThread().isInterrupted()) throw new InterruptedException();
            var failure = ModelFailure.from(error);
            timing.failure = failure.code();
            throw failure;
        } finally {
            timing.end = System.nanoTime();
        }
    }

    private static CompletionResult invoke(RuntimeModelConfig model, Set<String> approved,
            List<ChatMessage> messages, List<ToolDefinition> tools, SessionCall transport,
            StreamListener listener, JsonNode media, boolean requireCompleteChat, ModelTiming timing) throws Exception {
        var codec = "openai-responses".equals(model.protocol())
                ? new ResponsesCodec(model.apiKey(),
                        transport.attachment(ResponsesTurn.class, ResponsesTurn::new, ResponsesTurn::clear))
                : ModelWireCodec.forProtocol(model.protocol(), model.apiKey());
        boolean responses = codec instanceof ResponsesCodec;
        // Responses previews are useful for any live turn. Internal summaries have no listener.
        boolean stream = !responses || listener != null;
        String url = codec != null || "openai-chat-full".equals(model.protocol()) ? model.baseUrl()
                : OpenAiCompatibleClient.chatCompletionsUri(model.baseUrl()).toString();
        var body = OpenAiCompatibleClient.requestBody(model, messages, tools, stream);
        KnowledgeMessages.apply(body, model, io.agentstudio.agent.runtime.support.ModelPinClient.forCall(
                transport, timing.deadline(Math.min(model.requestTimeout().toNanos(), timing.firstTimeout))));
        MemberInputBudget.check(body, (Integer) model.extraParameters().get("studioMaxInputTokens"));
        var http = PinnedModelTransport.client(model.baseUrl(), approved, model.requestTimeout(),
                name -> List.of(InetAddress.getAllByName(name)));
        DebugCapture.request(transport, body, model.apiKey());
        // Anthropic consumes the verified Chat media blocks, Responses uses its own input format.
        boolean attachments = media != null && !media.isEmpty();
        String raw = body.toString();
        if (attachments && !responses) raw = attach(raw, media, false);
        if (codec != null) raw = codec.request(raw, stream);
        if (attachments && responses) raw = attach(raw, media, true);
        final String encoded = raw;
        var cancel = transport.cancelled();
        try {
            var completion = ModelAttempts.execute(http,
                    () -> ModelWireCodec.outgoing(model.protocol(), url, model.apiKey(), encoded, stream),
                    transport, timing, timing.deadline(model.requestTimeout().toNanos()), listener, (response, progress) -> {
                boolean sse = stream && response.header("Content-Type", "").startsWith("text/event-stream");
                var input = new Limited(response.body().byteStream(), progress, sse);
                if (sse) {
                    return codec != null
                            ? OpenAiCompatibleClient.parseStream(model, cancel, progress, input, new ProviderFrames(codec))
                            : OpenAiCompatibleClient.parseStream(model, cancel, progress, input, requireCompleteChat);
                }
                String json = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                if (codec != null) json = codec.complete(json, false);
                var result = JSON.readTree(json);
                if (!result.at("/choices/0/message").isObject()) throw new IOException("Invalid model response");
                return OpenAiCompatibleClient.parseChecked(result, model.apiKey(), listener, requireCompleteChat && codec == null);
            });
            return DebugCapture.response(transport, completion, model.apiKey());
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

    /** Only the provider's verified completion event can finish a stream. */
    static final class ProviderFrames implements StreamFrames {
        private final ModelWireCodec codec;
        private boolean completed;
        private String chunk;

        ProviderFrames(ModelWireCodec codec) {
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
        private final ModelAttempts.Progress progress;
        private final boolean sse;
        Limited(InputStream input, ModelAttempts.Progress progress, boolean sse) {
            super(input);
            this.progress = progress;
            this.sse = sse;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            int read;
            try { read = super.read(b, off, Math.min(len, remaining + 1)); }
            catch (IOException interrupted) { throw new ModelFailure("TRUNCATED"); }
            if (read > 0) progress.bytes(sse);
            if (read > 0 && (remaining -= read) < 0) throw new IOException("Model output too large");
            return read;
        }
        @Override public int read() throws IOException {
            int value = super.read();
            if (value >= 0) progress.bytes(sse);
            if (value >= 0 && --remaining < 0) throw new IOException("Model output too large");
            return value;
        }
    }
}
