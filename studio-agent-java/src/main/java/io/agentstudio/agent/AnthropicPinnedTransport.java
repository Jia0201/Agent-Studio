package io.agentstudio.agent;

import com.anthropic.core.RequestOptions;
import com.anthropic.core.http.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import okhttp3.*;

/** SDK HTTP seam only. Official AgentScope owns formatting, stream parsing and ReAct. */
final class AnthropicPinnedTransport implements HttpClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final OkHttpClient client;
    private final String endpoint, key;
    private final JsonNode parameters;

    AnthropicPinnedTransport(String endpoint, String key, JsonNode parameters,
                             Set<String> allowed, Duration timeout) throws Exception {
        ModelParameters.validate("anthropic", parameters);
        this.endpoint = endpoint;
        this.key = key;
        this.parameters = parameters.deepCopy();
        client = PinnedModelTransport.client(endpoint, allowed, timeout,
            host -> List.of(java.net.InetAddress.getAllByName(host)));
    }

    Request rewrite(HttpRequest request) throws IOException {
        String sdkBase = request.baseUrl();
        if (request.method() != HttpMethod.POST ||
            !(sdkBase == null || sdkBase.equals("https://adapter.invalid")) ||
            !String.join("/", request.pathSegments()).equals("v1/messages") || !request.queryParams().isEmpty())
            throw new IOException("MODEL_OPERATION_NOT_ALLOWED");
        var bytes = new ByteArrayOutputStream();
        OutputStream bounded = new FilterOutputStream(bytes) {
            int size;
            public void write(int value) throws IOException {
                if (++size > 8 * 1024 * 1024) throw new IOException("MODEL_REQUEST_LIMIT");
                out.write(value);
            }
            public void write(byte[] value, int offset, int length) throws IOException {
                if (length > 8 * 1024 * 1024 - size) throw new IOException("MODEL_REQUEST_LIMIT");
                size += length;
                out.write(value, offset, length);
            }
        };
        request.body().writeTo(bounded);
        if (!(JSON.readTree(bytes.toByteArray()) instanceof ObjectNode body))
            throw new IOException("MODEL_REQUEST_INVALID");
        parameters.fields().forEachRemaining(entry -> body.set(entry.getKey(), entry.getValue()));
        if (body.path("system").isTextual() && body.path("system").asText().isEmpty()) body.remove("system");
        var builder = new Request.Builder().url(endpoint)
            .post(RequestBody.create(JSON.writeValueAsBytes(body), MediaType.get("application/json")));
        for (String name : request.headers().names()) {
            if (Set.of("host", "content-length", "transfer-encoding", "authorization", "x-api-key")
                .contains(name.toLowerCase(Locale.ROOT))) continue;
            for (String value : request.headers().values(name)) builder.addHeader(name, value);
        }
        // The pinned SDK owns its API version. Never overwrite it with a second hard-coded version.
        if (request.headers().values("anthropic-version").size() != 1)
            throw new IOException("ANTHROPIC_VERSION_REQUIRED");
        return builder.header("x-api-key", key).build();
    }

    private static HttpResponse wrap(Response response) {
        return new HttpResponse() {
            public int statusCode() { return response.code(); }
            public com.anthropic.core.http.Headers headers() {
                var headers = com.anthropic.core.http.Headers.builder();
                response.headers().toMultimap().forEach(headers::put);
                return headers.build();
            }
            public InputStream body() {
                return response.body() == null ? InputStream.nullInputStream() : response.body().byteStream();
            }
            public void close() { response.close(); }
        };
    }

    public HttpResponse execute(HttpRequest request, RequestOptions options) {
        try { return wrap(client.newCall(rewrite(request)).execute()); }
        catch (IOException error) { throw new UncheckedIOException(error); }
    }

    public CompletableFuture<HttpResponse> executeAsync(HttpRequest request, RequestOptions options) {
        var future = new CompletableFuture<HttpResponse>();
        try {
            var call = client.newCall(rewrite(request));
            future.whenComplete((value, error) -> { if (future.isCancelled()) call.cancel(); });
            call.enqueue(new Callback() {
                public void onFailure(Call call, IOException error) { future.completeExceptionally(error); }
                public void onResponse(Call call, Response response) {
                    if (!future.complete(wrap(response))) response.close();
                }
            });
        } catch (IOException error) { future.completeExceptionally(error); }
        return future;
    }

    public void close() {
        client.dispatcher().cancelAll();
        client.connectionPool().evictAll();
        client.dispatcher().executorService().shutdown();
    }
}
