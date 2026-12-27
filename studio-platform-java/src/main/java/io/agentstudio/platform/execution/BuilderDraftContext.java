package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Project only the locked editor snapshot. No pending approvals, run IDs, file receipts or queued inputs. */
final class BuilderDraftContext {
    private static final int HISTORY_LIMIT = 6;

    private BuilderDraftContext() {}

    static ObjectNode from(JsonNode state) {
        ObjectNode draft = state.required("draft").deepCopy();
        draft.retain("runtime", "name", "deploymentId", "systemPrompt", "skillVersionIds", "mcpConnectionIds",
                "knowledgeBindings", "a2uiEnabled", "a2uiCardIds", "execution");
        if (draft.path("execution") instanceof ObjectNode execution) execution.remove("modelRoles");
        var context = JSON.createObjectNode();
        context.set("draft", draft);
        var history = context.putArray("history");
        // Existing native chats restore their own checkpoints. Only legacy closed chats need a seed.
        if (state.has("runtimeBinding")) return context;
        var turns = state.path("turns");
        for (int i = Math.max(0, turns.size() - HISTORY_LIMIT); i < turns.size(); i++) {
            var item = turns.get(i);
            if (!item.path("input").isTextual() || !item.path("reply").isTextual()) continue;
            history.addObject().put("input", item.get("input").textValue()).put("reply", item.get("reply").textValue());
        }
        return context;
    }
}
