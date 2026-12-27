package io.agentstudio.agent.model;

import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.CompletionResult;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.StreamListener;
import io.agentstudio.agent.runtime.support.SessionCall;
import io.agentstudio.contracts.model.GatewayInterceptor;
import io.agentstudio.contracts.model.GatewayWire;
import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Retry an explicitly rejected inference only. Never replay transport failures or accepted responses. */
final class ModelAttempts {
    @FunctionalInterface interface Decoder {
        CompletionResult decode(Response response, Progress progress) throws Exception;
    }

    static CompletionResult execute(OkHttpClient http, Supplier<Request> request, SessionCall transport,
            ModelTiming timing, long deadline, StreamListener listener, Decoder decoder) throws Exception {
        for (;;) {
            checkCancellation(transport);
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new ModelFailure("TIMEOUT");
            var progress = new Progress(timing, deadline, listener);
            progress.check();
            var call = http.newCall(request.get().newBuilder().tag(GatewayInterceptor.Inactivity.class, progress).build());
            call.timeout().timeout(remaining, TimeUnit.NANOSECONDS);
            transport.watch(call);
            long delay;
            boolean received = false;
            timing.attempts++;
            try (var response = call.execute()) {
                received = true;
                checkCancellation(transport);
                progress.check();
                if (response.code() == 200) {
                    if (response.body() == null) throw new ModelFailure("PROTOCOL");
                    var result = decoder.decode(response, progress);
                    checkCancellation(transport);
                    progress.check();
                    return result;
                }
                delay = retryDelay(response, timing, deadline);
            } catch (IOException error) {
                checkCancellation(transport);
                progress.check();
                if (!received) throw new ModelFailure("OUTCOME_UNKNOWN");
                throw error;
            } finally {
                progress.finish();
            }
            long start = System.nanoTime();
            try {
                while ((remaining = delay - (System.nanoTime() - start)) > 0) {
                    checkCancellation(transport);
                    TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(25)));
                }
            } finally {
                timing.backoff += System.nanoTime() - start;
            }
        }
    }

    private static void checkCancellation(SessionCall transport) throws InterruptedException {
        if (transport.cancelled().get() || Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    static long retryDelay(Response response, ModelTiming timing, long deadline) throws ModelFailure {
        var policy = timing.policy;
        int attempt = timing.attempts;
        int status = response.code();
        String detail = response.header(GatewayWire.DETAIL, "");
        String category = "HTTP_" + status;
        long hint = -1;
        if (status == 503 && detail.equals("BUSY")) {
            category = "GATEWAY_BUSY";
            hint = 0;
        } else if (status == 502 && (detail.equals("NOT_SENT_CONNECTION") || detail.equals("NOT_SENT_DNS"))) {
            category = detail.substring("NOT_SENT_".length());
            hint = 0;
        } else if (status == 429 && detail.equals("RATE_LIMIT")) {
            category = "GATEWAY_RATE_LIMIT";
        } else if (status == 429 && detail.matches("THROTTLED:[012]")) {
            hint = (detail.charAt(detail.length() - 1) - '0') * 1000L;
        } else if (status == 504 && detail.equals("TIMEOUT")
                || status == 502 && detail.matches("DNS|TLS|CONNECTION|OUTCOME_UNKNOWN")) {
            category = detail;
        }
        if (hint < 0 || hint > policy.maxRetryAfterMs() || attempt >= policy.maxAttempts())
            throw new ModelFailure(category);
        long jitter = policy.jitterMs() == 0 ? 0 : ThreadLocalRandom.current().nextLong(policy.jitterMs());
        long pause = (policy.initialBackoffMs() << (attempt - 1)) + jitter;
        long delay = TimeUnit.MILLISECONDS.toNanos(Math.max(hint, pause));
        long now = System.nanoTime();
        long available = Math.min(deadline - now, timing.firstTimeout - (now - timing.start));
        if (available <= delay + TimeUnit.MILLISECONDS.toNanos(policy.retryMarginMs()))
            throw new ModelFailure(category);
        return delay;
    }

    /** Also checked from the shared gateway cancellation watcher while reads are blocked. */
    static final class Progress implements GatewayInterceptor.Inactivity, StreamListener {
        private final ModelTiming timing;
        private final StreamListener downstream;
        private final long deadline;
        private volatile long last;
        private volatile String expired;

        Progress(ModelTiming timing, long deadline, StreamListener downstream) {
            this.timing = timing;
            this.deadline = deadline;
            this.downstream = downstream;
        }

        @Override public boolean expired() {
            long previous = last;
            long now = System.nanoTime();
            if (expired == null) {
                if (now - deadline >= 0) expired = "TIMEOUT";
                else if (previous == 0 && now - timing.start >= timing.firstTimeout) expired = "FIRST_RESPONSE_TIMEOUT";
                else if (previous != 0 && now - previous >= timing.idleTimeout) expired = "IDLE_TIMEOUT";
            }
            return expired != null;
        }

        void check() throws ModelFailure {
            if (expired()) throw new ModelFailure(expired);
        }

        void bytes(boolean sse) throws ModelFailure {
            check();
            if (timing.firstByte == 0) timing.firstByte = System.nanoTime();
            if (!sse) onProgress();
        }

        @Override public void onProgress() {
            if (expired()) return;
            long now = System.nanoTime();
            if (last != 0) timing.maxIdle = Math.max(timing.maxIdle, now - last);
            else timing.firstProgress = now;
            last = now;
            if (downstream != null) downstream.onProgress();
        }

        void finish() {
            if (last != 0) timing.maxIdle = Math.max(timing.maxIdle, System.nanoTime() - last);
        }

        @Override public void onTextDelta(String delta) {
            if (downstream != null && !expired()) downstream.onTextDelta(delta);
        }

        @Override public void onReasoningDelta(String delta) {
            if (downstream != null && !expired()) downstream.onReasoningDelta(delta);
        }
    }
}
