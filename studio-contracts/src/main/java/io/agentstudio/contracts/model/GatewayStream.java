package io.agentstudio.contracts.model;

import static io.agentstudio.contracts.model.GatewayWire.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Per-request credit window. Socket callbacks never wait on an application reader. */
public final class GatewayStream {
    @FunctionalInterface public interface Sender {
        void send(byte[] bytes) throws IOException;
    }

    private static final byte[] EOF = new byte[0];
    private final long id;
    private final Sender sender;
    private final BooleanSupplier cancelled;
    private final Semaphore credit = new Semaphore(WINDOW);
    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(WINDOW + 1);
    private volatile boolean aborted;
    private volatile boolean ended;

    public GatewayStream(long id, Sender sender, BooleanSupplier cancelled) {
        this.id = id;
        this.sender = sender;
        this.cancelled = cancelled;
    }

    public void check() throws IOException {
        if (aborted || cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("Model gateway stream interrupted");
    }

    public void send(byte type) throws IOException { send(type, EOF); }

    public void send(byte type, byte[] bytes) throws IOException {
        check();
        sender.send(new Frame(type, id, bytes).bytes());
    }

    public void abort() {
        aborted = true;
        queue.clear();
        queue.offer(EOF);
        credit.release();
    }

    public boolean ended() { return ended; }

    // Keep cancellation responsive, while enforcing the calling adapter's shorter idle timeout.
    static long waitNanos(long start, int timeoutMillis) throws SocketTimeoutException {
        long poll = TimeUnit.MILLISECONDS.toNanos(50);
        if (timeoutMillis == 0) return poll;
        long left = TimeUnit.MILLISECONDS.toNanos(timeoutMillis) - (System.nanoTime() - start);
        if (left <= 0) throw new SocketTimeoutException("Model gateway I/O timed out");
        return Math.min(poll, left);
    }

    public void receive(Frame frame) throws IOException {
        if (aborted) return;
        switch (frame.type()) {
            case ACK -> {
                if (credit.availablePermits() >= WINDOW) throw new IOException("Unexpected acknowledgement");
                credit.release();
            }
            case DATA -> {
                if (ended || !queue.offer(frame.payload())) throw new IOException("Gateway window exceeded");
            }
            case END -> {
                if (ended) throw new IOException("Duplicate end of stream");
                ended = true;
                if (!queue.offer(EOF)) throw new IOException("Gateway window exceeded");
            }
            default -> throw new IOException("Unexpected gateway frame");
        }
    }

    public OutputStream output() { return output(0); }

    OutputStream output(int timeoutMillis) {
        return new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}); }
            @Override public void write(byte[] data, int offset, int len) throws IOException {
                for (int at = offset; at < offset + len; at += CHUNK) {
                    try {
                        long start = System.nanoTime();
                        while (!credit.tryAcquire(waitNanos(start, timeoutMillis), TimeUnit.NANOSECONDS)) check();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException();
                    }
                    send(DATA, Arrays.copyOfRange(data, at, Math.min(offset + len, at + CHUNK)));
                }
            }
        };
    }

    public InputStream input(long limit) { return input(limit, 0); }

    InputStream input(long limit, int timeoutMillis) {
        return new InputStream() {
            private byte[] data;
            private int at;
            private long count;
            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
            }
            @Override public int read(byte[] buffer, int offset, int len) throws IOException {
                if (len == 0) return 0;
                check();
                if (data == EOF) return -1;
                if (data == null || at == data.length) {
                    try {
                        long start = System.nanoTime();
                        while ((data = queue.poll(waitNanos(start, timeoutMillis), TimeUnit.NANOSECONDS)) == null)
                            check();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException();
                    }
                    check();
                    if (data == EOF) return -1;
                    at = 0;
                    count += data.length;
                    if (count > limit) throw new IOException("Model request too large");
                }
                int n = Math.min(len, data.length - at);
                System.arraycopy(data, at, buffer, offset, n);
                at += n;
                if (at == data.length && !ended) send(ACK);
                return n;
            }
        };
    }
}
