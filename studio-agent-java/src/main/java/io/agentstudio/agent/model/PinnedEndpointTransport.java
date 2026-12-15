package io.agentstudio.agent.model;

import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.OkHttpTransport;
import java.io.IOException;
import java.util.Locale;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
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
    private final boolean responses;

    PinnedEndpointTransport(OkHttpTransport transport, String endpoint, String key, boolean responses) {
        this.transport = transport;
        this.endpoint = endpoint;
        this.key = key;
        this.responses = responses;
    }

    private Call call(HttpRequest request, boolean streaming, ResponsesCodec codec) throws IOException {
        String body = responses ? codec.request(request.getBody(), streaming) : request.getBody();
        var outgoing = new Request.Builder().url(endpoint)
                .header("Authorization", "Bearer " + key)
                .header("Accept", streaming ? "text/event-stream" : "application/json")
                .post(RequestBody.create(body, MediaType.get("application/json"))).build();
        // The existing client enforces checked DNS, disabled redirects, one attempt and call timeout.
        return transport.getClient().newCall(outgoing);
    }

    @Override
    public HttpResponse execute(HttpRequest request) {
        var codec = responses ? new ResponsesCodec(key) : null;
        try (var response = call(request, false, codec).execute()) {
            var result = json(body(response));
            if (responses) result = codec.complete(result, false);
            return HttpResponse.builder().statusCode(200).body(result).build();
        } catch (Exception ex) {
            throw unavailable();
        }
    }

    @Override
    public Flux<String> stream(HttpRequest request) {
        return Flux.<String>create(sink -> {
            try {
                var codec = responses ? new ResponsesCodec(key) : null;
                var call = call(request, true, codec);
                sink.onCancel(call::cancel);
                if (sink.isCancelled()) return;
                try (var response = call.execute()) {
                    var body = body(response);
                    if (response.header("Content-Type", "").toLowerCase(Locale.ROOT).contains("json")) {
                        // Some gateways return a complete JSON document even for stream=true.
                        var result = json(body);
                        sink.next(responses ? codec.complete(result, true) : result);
                    } else {
                        readEvents(body, codec, sink);
                    }
                    sink.complete();
                }
            } catch (Exception ex) {
                // Upstream errors and JSON exceptions can contain credentials or raw inputs.
                if (!sink.isCancelled()) sink.error(unavailable());
            }
        }).subscribeOn(Schedulers.boundedElastic(), false);
    }

    private static ResponseBody body(Response response) throws IOException {
        if (!response.isSuccessful() || response.body() == null) throw new IOException();
        return response.body();
    }

    private static String json(ResponseBody body) throws IOException {
        if (body.source().request(MAX_BODY + 1L)) throw new IOException();
        return body.source().readUtf8();
    }

    private static void readEvents(ResponseBody body, ResponsesCodec codec, FluxSink<String> sink)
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
        // An EOF or [DONE] cannot replace a Responses response.completed event.
        if (codec != null && !sink.isCancelled()) throw new IOException();
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("MODEL_RESPONSE_UNAVAILABLE");
    }

    @Override public void close() { transport.close(); }
}
