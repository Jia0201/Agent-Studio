package io.agentstudio.agent.runtime.support;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.RequestBody;
import okio.BufferedSink;

/** A turn uses one outbound call at a time. Close the live socket even during a blocking read. */
public final class SessionCall {
    private record Attachment<T>(T value, Consumer<T> onCancel) {
        void cancel() { onCancel.accept(value); }
    }

    private final Map<Class<?>, Attachment<?>> attachments = new ConcurrentHashMap<>();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile Call current;

    @SuppressWarnings("unchecked")
    public <T> T attachment(Class<T> type, Supplier<T> factory, Consumer<T> onCancel) {
        return (T) attachments.computeIfAbsent(type, ignored -> new Attachment<>(factory.get(), onCancel)).value;
    }

    public AtomicBoolean cancelled() { return cancelled; }

    public void watch(Call call) {
        current = call;
        if (cancelled.get()) call.cancel();
    }

    public void clearAttachments() {
        attachments.values().forEach(Attachment::cancel);
    }

    public void cancel() {
        cancelled.set(true);
        clearAttachments();
        var pending = current;
        if (pending != null) pending.cancel();
    }

    /** Prevent automatic replay on an HTTP follow-up, including 503 with Retry-After 0. */
    public static RequestBody once(byte[] bytes) {
        return new RequestBody() {
            @Override public boolean isOneShot() { return true; }
            @Override public MediaType contentType() { return MediaType.get("application/json"); }
            @Override public long contentLength() { return bytes.length; }
            @Override public void writeTo(BufferedSink out) throws IOException { out.write(bytes); }
        };
    }
}
