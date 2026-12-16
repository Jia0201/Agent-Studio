package io.agentstudio.platform.http;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.*;

import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

class AuthorizedStreamRelayTest {
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService reader = Executors.newSingleThreadExecutor();

    @AfterEach
    void stop() {
        scheduler.shutdownNow();
        reader.shutdownNow();
    }

    static final class WaitingInput extends InputStream {
        final CountDownLatch closed = new CountDownLatch(1);

        public int read() throws IOException {
            try {
                closed.await();
                return -1;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }

        public void close() {
            closed.countDown();
        }
    }

    @Test
    void revocationClosesAnIdleUpstreamWithoutWaitingForAnotherEvent() throws Exception {
        var input = new WaitingInput();
        var calls = new AtomicInteger();
        var result =
                reader.submit(
                        () -> {
                            try {
                                AuthorizedStreamRelay.copy(
                                        input,
                                        new ByteArrayOutputStream(),
                                        () -> {
                                            calls.incrementAndGet();
                                            return false;
                                        },
                                        scheduler,
                                        20);
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        });
        result.get(2, TimeUnit.SECONDS);
        assertEquals(1, calls.get());
        assertEquals(0, input.closed.getCount());
    }

    @Test
    void authorizationFailureAlsoClosesStreamAndDoesNotRetry() throws Exception {
        var input = new WaitingInput();
        var calls = new AtomicInteger();
        var result =
                reader.submit(
                        () -> {
                            try {
                                AuthorizedStreamRelay.copy(
                                        input,
                                        new ByteArrayOutputStream(),
                                        () -> {
                                            calls.incrementAndGet();
                                            throw new IOException("unavailable");
                                        },
                                        scheduler,
                                        20);
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        });
        result.get(2, TimeUnit.SECONDS);
        assertEquals(1, calls.get());
    }

    @Test
    void immediateCompletionPreservesBytesAndCancelsScheduledChecks() throws Exception {
        byte[] bytes =
                "id: 7\ndata: {\"text\":\"sample\"}\n\n"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var out = new ByteArrayOutputStream();
        var calls = new AtomicInteger();
        AuthorizedStreamRelay.copy(
                new ByteArrayInputStream(bytes),
                out,
                () -> {
                    calls.incrementAndGet();
                    return true;
                },
                scheduler,
                1000);
        assertArrayEquals(bytes, out.toByteArray());
        assertEquals(0, calls.get());
    }

    @Test
    void configuredInternalIdentityDoesNotPollAccountDatabase() throws Exception {
        var out = new ByteArrayOutputStream();
        AuthorizedStreamRelay.copy(
                new ByteArrayInputStream(new byte[] {1, 2}), out, null, scheduler, 1);
        assertArrayEquals(new byte[] {1, 2}, out.toByteArray());
    }
}
