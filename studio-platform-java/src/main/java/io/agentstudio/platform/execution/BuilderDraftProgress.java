package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.async.ByteArrayFeeder;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

/** A transient projection of the authenticated root reply. Only the final proposal can edit a draft. */
final class BuilderDraftProgress implements Consumer<String>, AutoCloseable {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BuilderDraftProgress.class);
    private static final Set<String> FIELDS = Set.of(
            "name", "systemPrompt", "execution", "runtime", "deploymentId", "a2uiEnabled",
            "a2uiCardIds", "skillVersionIds", "mcpConnectionIds", "knowledgeBindings");
    private final Set<String> announced = new HashSet<>();
    private final Consumer<JsonNode> progress;
    private JsonParser parser;
    private int members;
    private boolean stopped;

    BuilderDraftProgress(Consumer<JsonNode> progress) {
        this.progress = progress;
    }

    @Override
    public void accept(String chunk) {
        if (stopped) return;
        try {
            if (parser == null) {
                parser = JSON.getFactory().createNonBlockingByteArrayParser();
                // BuilderReplyFeed already decoded the first scalar. Resume with its closing quote.
                chunk = "{\"reply\":\"\"" + chunk;
            }
            byte[] input = chunk.getBytes(StandardCharsets.UTF_8);
            ((ByteArrayFeeder) parser.getNonBlockingInputFeeder()).feedInput(input, 0, input.length);
            JsonToken token;
            while ((token = parser.nextToken()) != JsonToken.NOT_AVAILABLE && token != null) {
                if (!observe(token)) {
                    close();
                    return;
                }
            }
        } catch (IOException invalid) {
            LOG.warn("builder_draft_preview_rejected reason=malformed");
            // A rejected preview neither cancels the turn nor authorizes a draft change.
            close();
        }
    }

    private boolean observe(JsonToken token) throws IOException {
        var context = parser.getParsingContext();
        if (token == JsonToken.FIELD_NAME && context.getNestingDepth() == 2
                && "changes".equals(context.getParent().getCurrentName())) {
            String field = parser.currentName();
            if (!FIELDS.contains(field) || !announced.add(field)) return false;
            emit(field, 0);
        }
        if (token == JsonToken.END_OBJECT && context.inArray() && context.getNestingDepth() == 4
                && "members".equals(context.getParent().getCurrentName())
                && "execution".equals(context.getParent().getParent().getCurrentName())
                && "changes".equals(context.getParent().getParent().getParent().getCurrentName())) {
            if (members >= 15 || members != context.getCurrentIndex()) return false;
            emit("execution", ++members);
        }
        return !context.inRoot();
    }

    private void emit(String field, int count) {
        var record = JSON.createObjectNode().put("step", "draft")
                .put("at", Instant.now().toString()).put("field", field);
        if (count > 0) record.put("members", count);
        progress.accept(record);
    }

    @Override
    public void close() {
        if (stopped) return;
        stopped = true;
        try {
            if (parser != null) parser.close();
        } catch (IOException unavailable) {
            LOG.warn("builder_draft_parser_close_failed");
        }
    }
}
