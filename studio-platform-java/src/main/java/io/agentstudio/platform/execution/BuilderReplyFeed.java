package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;

import io.agentstudio.platform.context.WorkspacePrincipal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * AgentScope's event_delta frames are transient and have no cursor. Keep the preview separate
 * from the durable projection. A missing stream can only cost us the preview, never the turn.
 */
final class BuilderReplyFeed implements AutoCloseable {
    private static final int MAX_SKILL_TAIL = 65_536;
    private record Fragment(String text, boolean skillTail) {}

    private static final ObjectReader FRAME = JSON.readerFor(JsonNode.class)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern REPLY = Pattern.compile(
            "^\\s*(?:```(?i:json)?\\s*)?\\{\\s*\"reply\"\\s*:\\s*\"");

    private final String sessionId;
    private final boolean fileTools;
    private final int maxReply;
    private final Consumer<String> skillPreview;
    private final Set<String> messages = new HashSet<>();
    private final BlockingQueue<Fragment> pending;
    private final CountDownLatch connected = new CountDownLatch(1);
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final StringBuilder prefix = new StringBuilder();
    private String data;
    private String messageId;
    private boolean reading;
    private boolean skipMessage;
    private boolean escaped;
    private boolean finished;
    private boolean replyClosed;
    private boolean previewRejected;
    private int tailLength;
    private int emitted;
    private int received;
    private CompletableFuture<?> subscription;

    BuilderReplyFeed(String sessionId) {
        this(sessionId, false, 2000);
    }

    BuilderReplyFeed(String sessionId, boolean fileTools, int maxReply) {
        this(sessionId, fileTools, maxReply, null);
    }

    BuilderReplyFeed(String sessionId, boolean fileTools, int maxReply, Consumer<String> skillPreview) {
        this.sessionId = sessionId;
        this.fileTools = fileTools;
        this.maxReply = maxReply;
        this.skillPreview = skillPreview;
        pending = new LinkedBlockingQueue<>(maxReply + (skillPreview == null ? 0 : MAX_SKILL_TAIL));
    }

    void subscribe(OfficialServiceClient official, WorkspacePrincipal owner) throws Exception {
        try {
            subscription = official.builderPreviews(owner, sessionId, this::accept);
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception unavailable) {
            // Only the live preview is optional. Use the existing durable event projection.
            return;
        }
        subscription.whenComplete((response, failure) -> connected.countDown());
        // AgentScope may not send even HTTP headers on a completely empty chat until admission.
        // Give the subscriber a head start, but do not deadlock the very turn that wakes it.
        connected.await(250, TimeUnit.MILLISECONDS);
    }

    /** Called only by the HTTP body subscriber. Never write to a slow browser on its thread. */
    void accept(byte[] chunk) {
        connected.countDown();
        if (finished) return;
        try {
            received += chunk.length;
            if (received > 4 * 1024 * 1024) throw new IOException();
            for (byte b : chunk) {
                if (b == '\n') {
                    var value = line.toString(StandardCharsets.UTF_8);
                    line.reset();
                    if (value.endsWith("\r")) value = value.substring(0, value.length() - 1);
                    if (value.isEmpty() && data != null) {
                        frame(FRAME.readTree(data));
                        data = null;
                        if (finished) return;
                    } else if (value.startsWith("data:")) {
                        // The official Spring writer puts one JSON DTO on a single data line.
                        if (data != null) throw new IOException();
                        data = value.substring(5);
                    }
                } else {
                    if (line.size() >= 1024 * 1024) throw new IOException();
                    line.write(b);
                }
            }
        } catch (IOException malformed) {
            finished = true;
        }
    }

    private void frame(JsonNode event) throws IOException {
        String type = LegacyExecutionProjection.type(event);
        if (!type.equals("event_start") && !type.equals("event_delta")) return;
        var payload = event.path("payload");
        if (!"agent.message".equals(payload.path("type").textValue())
                || !LegacyExecutionProjection.root(event)) return;
        String id = payload.path("event_id").textValue();
        if (!sessionId.equals(event.path("sessionId").textValue())
                || !event.path("seq").isIntegralNumber() || event.path("seq").asLong() != -1
                || id == null || id.isBlank() || id.length() > 128) throw new IOException();
        if (type.equals("event_start")) {
            // Tool calls can precede the final JSON reply. Restart only on a verified new
            // root message before any reply was started. Never combine text across messages.
            if (reading || (!fileTools && messageId != null) || messages.size() >= 8 || !messages.add(id))
                throw new IOException();
            prefix.setLength(0);
            skipMessage = false;
            messageId = id;
            return;
        }
        if (!type.equals("event_delta") || !id.equals(messageId)
                || !payload.path("delta").isTextual()) throw new IOException();
        if (!skipMessage) append(payload.path("delta").textValue());
    }

    // Parse only a leading top-level reply. A nested reply, unexpected preamble or a late
    // subscription must never make a change, tool argument or thought appear as assistant text.
    private void append(String chunk) throws IOException {
        if (replyClosed) {
            appendTail(chunk);
            return;
        }
        if (!reading) {
            prefix.append(chunk);
            var match = REPLY.matcher(prefix);
            if (!match.find()) {
                if (prefix.length() > 128) {
                    prefix.setLength(0);
                    skipMessage = true;
                }
                return;
            }
            chunk = prefix.substring(match.end());
            prefix.setLength(0);
            reading = true;
        }
        int tailStart = 0;
        for (int i = 0; i < chunk.length(); i++) {
            char ch = chunk.charAt(i);
            if (ch == '"' && !escaped) {
                replyClosed = true;
                tailStart = i + 1;
                break;
            }
            if (prefix.length() >= 24000) throw new IOException();
            prefix.append(ch);
            escaped = !escaped && ch == '\\';
        }
        if (escaped) return;
        // Decode a complete scalar prefix with Jackson. Hold incomplete Unicode escapes and
        // split surrogate pairs until the next delta. The full proposal is validated separately.
        String decoded;
        try {
            decoded = JSON.readValue("\"" + prefix + "\"", String.class);
        } catch (IOException incomplete) {
            if (replyClosed) throw incomplete;
            return;
        }
        if (decoded.codePointCount(0, decoded.length()) > maxReply) throw new IOException();
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(decoded)) {
            if (replyClosed) throw new IOException();
            return;
        }
        if (decoded.length() > emitted) {
            pending.add(new Fragment(decoded.substring(emitted), false));
            emitted = decoded.length();
        }
        if (replyClosed) {
            if (skillPreview == null || decoded.isBlank()) finished = true;
            else appendTail(chunk.substring(tailStart));
        }
    }

    private void appendTail(String text) throws IOException {
        if (text.isEmpty()) return;
        if (text.length() > MAX_SKILL_TAIL - tailLength) throw new IOException();
        tailLength += text.length();
        pending.add(new Fragment(text, true));
    }

    // Deliver both channels in order on the owning thread, after receipt and run checks.
    private void deliver(Fragment fragment, Consumer<String> sink) {
        if (!fragment.skillTail()) {
            if (sink != null) sink.accept(fragment.text());
        } else if (!previewRejected) {
            try {
                skillPreview.accept(fragment.text());
            } catch (RuntimeException malformedPreview) {
                // An optional preview must never compromise the durable proposal.
                previewRejected = true;
            }
        }
    }

    void drain(Consumer<String> sink) {
        for (Fragment fragment; (fragment = pending.poll()) != null; ) deliver(fragment, sink);
    }

    /** Preserve the normal snapshot cadence even if previews arrive continuously. */
    void await(long millis, Consumer<String> sink) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (long remaining; (remaining = until - System.nanoTime()) > 0; ) {
            var fragment = pending.poll(remaining, TimeUnit.NANOSECONDS);
            if (fragment == null) return;
            deliver(fragment, sink);
        }
    }

    @Override
    public void close() {
        if (subscription != null) subscription.cancel(true);
    }
}
