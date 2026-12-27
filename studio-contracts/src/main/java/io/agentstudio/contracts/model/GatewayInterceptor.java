package io.agentstudio.contracts.model;

import static io.agentstudio.contracts.model.GatewayWire.*;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.LinkedHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Okio;

/** Adapter for native OkHttp model callers. No per-inference HTTP request or vendor connection. */
public final class GatewayInterceptor implements Interceptor, AutoCloseable {
    /** Platform and runtime each own a single process-level transport with a Spring shutdown hook. */
    public static final GatewayInterceptor SHARED = new GatewayInterceptor();
    /** Optional client-side inactivity budget. Checked by the connection's existing cancellation watcher. */
    @FunctionalInterface public interface Inactivity {
        boolean expired();
    }
    private GatewayConnection current;

    private GatewayInterceptor() {}

    private synchronized GatewayConnection acquire() throws IOException {
        var endpoint = GatewayEndpoint.resolve();
        if (current == null || !current.accepts(endpoint)) {
            close();
            current = new GatewayConnection(endpoint);
        }
        return current;
    }

    @Override public synchronized void close() {
        if (current != null) current.close();
        current = null;
    }

    @Override public Response intercept(Chain chain) throws IOException {
        var call = chain.call();
        long timeout = call.timeout().timeoutNanos();
        long deadline = System.nanoTime() + timeout;
        var link = acquire();
        var inactivity = chain.request().tag(Inactivity.class);
        var exchange = new Exchange(link, () -> call.isCanceled() || timeout > 0 && System.nanoTime() - deadline >= 0
                || inactivity != null && inactivity.expired());
        try {
            return exchange.execute(chain);
        } catch (IOException | RuntimeException failure) {
            exchange.close();
            throw failure;
        }
    }

    static final class Exchange {
        private final GatewayConnection link;
        private final long id;
        private final CompletableFuture<Boolean> accepted = new CompletableFuture<>();
        private final CompletableFuture<Frame> response = new CompletableFuture<>();
        private final GatewayStream stream;
        private final BooleanSupplier cancelled;

        Exchange(GatewayConnection link, BooleanSupplier cancelled) throws IOException {
            this.link = link;
            this.cancelled = cancelled;
            id = link.nextId();
            stream = new GatewayStream(id, link::write, cancelled);
            link.register(id, this);
        }

        void receive(Frame frame) throws IOException {
            switch (frame.type()) {
                case READY -> accepted.complete(true);
                case RESPONSE -> {
                    accepted.complete(false);
                    response.complete(frame);
                }
                case ERROR -> abort();
                default -> stream.receive(frame);
            }
        }

        void abort() {
            stream.abort();
            var failure = new IOException("Model request outcome unknown");
            accepted.completeExceptionally(failure);
            response.completeExceptionally(failure);
        }

        void close() {
            if (!stream.ended()) link.release(id);
            stream.abort();
        }

        void checkCancellation() {
            if (cancelled.getAsBoolean()) {
                link.release(id);
                abort();
            }
        }

        private <T> T await(CompletableFuture<T> future, int timeoutMillis) throws IOException {
            long start = System.nanoTime();
            for (;;) {
                stream.check();
                try {
                    return future.get(GatewayStream.waitNanos(start, timeoutMillis), TimeUnit.NANOSECONDS);
                } catch (TimeoutException waiting) {
                    // A local Call.cancel() must also interrupt the wait for initial response headers.
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                } catch (ExecutionException failure) {
                    throw new IOException("Model request outcome unknown");
                }
            }
        }

        Response execute(Chain chain) throws IOException {
            Request original = chain.request();
            var body = original.body();
            var values = new LinkedHashMap<String, String>();
            for (var name : REQUEST_HEADERS) {
                String value = original.header(name);
                if (value != null) values.put(name, value);
            }
            if (body != null && body.contentType() != null)
                values.put("Content-Type", body.contentType().toString());
            stream.send(OPEN, metadata(out -> {
                out.writeUTF(original.method());
                out.writeUTF(original.url().toString());
                out.writeLong(body == null ? -2 : body.contentLength());
                headers(out, values);
            }));
            if (await(accepted, chain.connectTimeoutMillis())) {
                if (body != null) {
                    var sink = Okio.buffer(Okio.sink(stream.output(chain.writeTimeoutMillis())));
                    body.writeTo(sink);
                    sink.flush();
                }
                stream.send(END);
            }
            var in = await(response, chain.readTimeoutMillis()).input();
            int status = in.readInt();
            long length = in.readLong();
            if (status < 100 || status > 599 || length < -1) throw new IOException("Invalid model response");
            var resultHeaders = headers(in, RESPONSE_HEADERS);
            // Only the tagged inference caller consumes typed details. Preserve transport
            // exceptions for catalog, media and other existing callers on this same link.
            if (original.tag(Inactivity.class) == null && resultHeaders.remove(DETAIL) != null
                    && (status == 502 || status == 504)) throw new IOException("Model gateway transport failure");
            var builder = new Response.Builder().request(original).protocol(Protocol.HTTP_1_1)
                    .code(status).message("Model gateway");
            resultHeaders.forEach(builder::header);
            if (length >= 0) builder.header("Content-Length", Long.toString(length));
            var input = new FilterInputStream(stream.input(length < 0 ? Long.MAX_VALUE : length,
                    chain.readTimeoutMillis())) {
                private long received;
                @Override public void close() { Exchange.this.close(); }
                @Override public int read(byte[] bytes, int off, int len) throws IOException {
                    try {
                        int n = super.read(bytes, off, len);
                        if (n < 0 && length >= 0 && received != length)
                            throw new IOException("Incomplete model response");
                        if (n > 0) received += n;
                        return n;
                    } catch (IOException failure) {
                        close();
                        throw failure;
                    }
                }
            };
            String type = resultHeaders.get("Content-Type");
            return builder.body(ResponseBody.create(Okio.buffer(Okio.source(input)),
                    type == null ? null : MediaType.parse(type), length)).build();
        }
    }
}
