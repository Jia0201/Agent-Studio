package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Project only verified root reply deltas from the current gateway turn. */
final class BuilderReplyFeed {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BuilderReplyFeed.class);
    private static final int MAX_PROPOSAL_TAIL = 65_536;
    private record Fragment(String text, boolean proposalTail) {}

    private static final Pattern REPLY = Pattern.compile(
            "^\\s*(?:```(?i:json)?\\s*)?\\{\\s*\"reply\"\\s*:\\s*\"");

    private final String sessionId;
    private final boolean fileTools;
    private final int maxReply;
    private final Consumer<String> proposalPreview;
    private final Set<String> messages = new HashSet<>();
    private final ArrayDeque<Fragment> pending = new ArrayDeque<>();
    private final StringBuilder prefix = new StringBuilder();
    private String messageId;
    private boolean reading;
    private boolean skipMessage;
    private boolean escaped;
    private boolean finished;
    private boolean replyClosed;
    private boolean previewRejected;
    private int tailLength;
    private int emitted;

    BuilderReplyFeed(String sessionId) {
        this(sessionId, false, 2000);
    }

    BuilderReplyFeed(String sessionId, boolean fileTools, int maxReply) {
        this(sessionId, fileTools, maxReply, null);
    }

    BuilderReplyFeed(String sessionId, boolean fileTools, int maxReply, Consumer<String> proposalPreview) {
        this.sessionId = sessionId;
        this.fileTools = fileTools;
        this.maxReply = maxReply;
        this.proposalPreview = proposalPreview;
    }

    void pushed(JsonNode event, JsonNode delta) {
        if (finished || !LegacyExecutionProjection.root(event)) return;
        if (event.has("sessionId") && !sessionId.equals(event.path("sessionId").textValue())) {
            finished = true;
            return;
        }
        if ("span.model_request_start".equals(event.path("type").textValue())) messageId = null;
        if (delta == null) {
            // A rejected root fragment leaves a gap. Its suffix cannot be decoded safely.
            if ("agent.output.delta".equals(event.path("type").textValue())) finished = true;
            return;
        }
        var payload = delta.path("payload");
        String id = payload.path("reply_id").textValue();
        try {
            if (id == null || id.isBlank() || id.length() > 128 || !payload.path("delta").isTextual())
                throw new IOException();
            if (messageId == null) startMessage(id);
            if (!id.equals(messageId)) throw new IOException();
            if (!skipMessage) append(payload.get("delta").textValue());
        } catch (IOException malformed) {
            finished = true;
        }
    }

    private void startMessage(String id) throws IOException {
        // A tool preamble may precede a new model request. Never splice two different replies.
        if (reading || (!fileTools && !messages.isEmpty()) || messages.size() >= 32 || !messages.add(id))
            throw new IOException();
        prefix.setLength(0);
        skipMessage = false;
        messageId = id;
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
            if (proposalPreview == null || decoded.isBlank()) finished = true;
            else appendTail(chunk.substring(tailStart));
        }
    }

    private void appendTail(String text) throws IOException {
        if (text.isEmpty()) return;
        if (text.length() > MAX_PROPOSAL_TAIL - tailLength) throw new IOException();
        tailLength += text.length();
        pending.add(new Fragment(text, true));
    }

    // Deliver both channels in order on the owning thread, after receipt and run checks.
    private void deliver(Fragment fragment, Consumer<String> sink) {
        if (!fragment.proposalTail()) {
            if (sink != null) sink.accept(fragment.text());
        } else if (!previewRejected) {
            try {
                proposalPreview.accept(fragment.text());
            } catch (RuntimeException malformedPreview) {
                // An optional preview must never compromise the durable proposal.
                LOG.warn("builder_preview_unavailable");
                previewRejected = true;
            }
        }
    }

    void drain(Consumer<String> sink) {
        for (Fragment fragment; (fragment = pending.poll()) != null; ) deliver(fragment, sink);
    }
}
