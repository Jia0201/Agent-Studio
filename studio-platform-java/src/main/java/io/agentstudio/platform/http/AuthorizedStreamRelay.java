package io.agentstudio.platform.http;

import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A bounded authorization lease for an already authenticated stream. Never dispatches or retries.
 */
final class AuthorizedStreamRelay {
    @FunctionalInterface
    interface Authorization {
        boolean valid() throws Exception;
    }

    static void copy(
            InputStream input,
            OutputStream output,
            Authorization authorization,
            ScheduledExecutorService checks,
            long intervalMs)
            throws IOException {
        var revoked = new AtomicBoolean();
        Runnable revoke =
                () -> {
                    if (revoked.compareAndSet(false, true)) {
                        close(input);
                        close(output);
                    }
                };
        ScheduledFuture<?> check =
                authorization == null
                        ? null
                        : checks.scheduleWithFixedDelay(
                                () -> {
                                    try {
                                        if (!authorization.valid()) revoke.run();
                                    } catch (Exception unavailable) {
                                        revoke.run();
                                    }
                                },
                                intervalMs,
                                intervalMs,
                                TimeUnit.MILLISECONDS);
        try {
            byte[] buffer = new byte[8192];
            int count;
            while (!revoked.get() && (count = input.read(buffer)) != -1) {
                if (revoked.get()) break;
                output.write(buffer, 0, count);
                output.flush();
            }
        } finally {
            if (check != null) check.cancel(false);
        }
    }

    private static void close(Closeable stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
        }
    }
}
