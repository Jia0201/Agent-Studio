package io.agentstudio.agent.model;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.OkHttpTransport;
import java.io.IOException;
import java.util.Locale;
import okhttp3.Call;
import okhttp3.Response;
import okhttp3.ResponseBody;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

/** Exact platform URLs bypass SDK path construction. Only the pin supplies the destination and key. */
final class PinnedEndpointTransport implements HttpTransport {
    private static final int MAX_EVENT = 1 << 20;
    private static final int MAX_BODY = 8 << 20;
    private final OkHttpTransport transport;
    private final String endpoint;
    private final String key;
    private final String protocol;

    PinnedEndpointTransport(OkHttpTransport transport, String endpoint, String key, String protocol) {
        this.transport = transport;
        this.endpoint = endpoint;
        this.key = key;
        this.protocol = protocol;
    }

    private Call call(HttpRequest request, boolean streaming, ModelWireCodec codec, JsonNode media) throws IOException {
        String body = request.getBody();
        boolean responses = codec instanceof ResponsesCodec;
        if (media != null && !media.isEmpty() && !responses) body = SessionModelProxy.attach(body, media, false);
        if (codec != null) body = codec.request(body, streaming);
        if (media != null && !media.isEmpty() && responses) body = SessionModelProxy.attach(body, media, true);
        var outgoing = ModelWireCodec.outgoing(protocol, endpoint, key, body, streaming);
        // The existing client enforces checked DNS, disabled redirects, one attempt and call timeout.
        return transport.getClient().newCall(outgoing);
    }

    @Override
    public HttpResponse execute(HttpRequest request) {
        var codec = ModelWireCodec.forProtocol(protocol, key);
        try (var response = call(request, false, codec, null).execute()) {
            var result = json(body(response));
            if (codec != null) result = codec.complete(result, false);
            return HttpResponse.builder().statusCode(200).body(result).build();
        } catch (Exception ex) {
            throw unavailable(ex);
        }
    }

    @Override
    public Flux<String> stream(HttpRequest request) {
        return Flux.<String>create(sink -> {
            try {
                var context = sink.contextView();
                var codec = "openai-responses".equals(protocol)
                        ? new ResponsesCodec(key, context.getOrDefault(ResponsesTurn.class, null))
                        : ModelWireCodec.forProtocol(protocol, key);
                var call = call(request, true, codec, NativeToolsMiddleware.media(context));
                sink.onCancel(call::cancel);
                if (sink.isCancelled()) return;
                try (var response = call.execute()) {
                    var body = body(response);
                    if (response.header("Content-Type", "").toLowerCase(Locale.ROOT).contains("json")) {
                        // Some gateways return a complete JSON document even for stream=true.
                        var result = json(body);
                        sink.next(codec != null ? codec.complete(result, true) : result);
                    } else {
                        readEvents(body, codec, sink);
                    }
                    sink.complete();
                }
            } catch (Exception ex) {
                // Upstream errors and JSON exceptions can contain credentials or raw inputs.
                if (!sink.isCancelled()) sink.error(unavailable(ex));
            }
        }).subscribeOn(Schedulers.boundedElastic(), false);
    }

    private static ResponseBody body(Response response) throws IOException {
        if (!response.isSuccessful()) throw new ProviderStatus(response.code());
        if (response.body() == null) throw new IOException();
        return response.body();
    }

    private static String json(ResponseBody body) throws IOException {
        if (body.source().request(MAX_BODY + 1L)) throw new IOException();
        return body.source().readUtf8();
    }

    private static void readEvents(ResponseBody body, ModelWireCodec codec, FluxSink<String> sink)
            throws IOException {
        var source = body.source();
        var data = new StringBuilder();
        int total = 0;
        while (!sink.isCancelled() && !source.exhausted()) {
            String line = source.readUtf8LineStrict(MAX_EVENT);
            total += line.length() + 1;
            if (total > MAX_BODY) throw new IOException();
            if (line.isEmpty()) {
                if (data.isEmpty()) continue;
                String event = data.toString();
                data.setLength(0);
                if (codec == null) {
                    if ("[DONE]".equals(event)) return;
                    sink.next(event);
                } else if (codec.event(event, sink::next)) {
                    return;
                }
            } else if (line.startsWith("data:")) {
                if (!data.isEmpty()) data.append('\n');
                data.append(line.substring(5).stripLeading());
                if (data.length() > MAX_EVENT) throw new IOException();
            }
        }
        // An EOF or [DONE] cannot replace a provider completion event.
        if (codec != null && !sink.isCancelled()) throw new IOException();
    }

    private static final class ProviderStatus extends IOException {
        final int status;
        ProviderStatus(int status) { this.status = status; }
    }

    // Only bounded categories and an HTTP status may leave the transport. Even exception
    // messages from JSON parsing, TLS and the SDK can include input or credentials.
    private static IllegalStateException unavailable(Exception failure) {
        return new IllegalStateException("MODEL_RESPONSE_UNAVAILABLE_" + category(failure));
    }

    private static String category(Exception failure) {
        if (failure instanceof ProviderStatus status) return "HTTP_" + status.status;
        if (failure instanceof java.net.SocketTimeoutException) return "TIMEOUT";
        if (failure instanceof java.io.InterruptedIOException) return "INTERRUPTED";
        if (failure instanceof java.net.UnknownHostException) return "DNS";
        if (failure instanceof javax.net.ssl.SSLException) return "TLS";
        if (failure instanceof java.net.SocketException) return "CONNECTION";
        if (failure instanceof java.io.EOFException) return "TRUNCATED";
        if (failure instanceof ResponsesCodec.MissingContinuation) return "TOOL_CONTINUATION";
        if (failure instanceof com.fasterxml.jackson.core.JsonProcessingException) return "JSON";
        return "PROTOCOL";
    }

    @Override public void close() { transport.close(); }
}
