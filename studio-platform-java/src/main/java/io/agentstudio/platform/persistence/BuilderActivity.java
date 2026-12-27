package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.context.WorkspacePrincipal;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** Reads a single immutable operation receipt. Never return the session snapshot to the settings page. */
public final class BuilderActivity {
    private static final ContractValidator DETAIL =
            new ContractValidator("builtin-activity.v1.schema.json");
    private static final Set<String> STEPS = Set.of(
            "accepted", "catalog", "runtime", "submitted", "model", "reply", "sandbox_closed", "session_retained", "validated");
    private final Jdbc db;

    public BuilderActivity(Jdbc db) {
        this.db = db;
    }

    public JsonNode read(WorkspacePrincipal owner, String id, String action, long createdAt)
            throws Exception {
        return db.read(c -> {
            var matches = PlatformOrm.page(c, """
                    SELECT state_code,finished_at,response_json
                    FROM studio_builder_operation_view
                    WHERE tenant_id=? AND space_id=? AND user_id=? AND session_id=?
                      AND action_code=? AND created_at=?
                    ORDER BY request_key DESC
                    """, List.of(owner.tenantId(), owner.workspaceId(), owner.userId(), id, action, createdAt), 0, 2);
            if (matches.isEmpty()) throw fail(404, "BUILDER_ACTIVITY_NOT_FOUND");
            // The legacy list has millisecond precision. Never guess between two matching operations.
            if (matches.size() != 1) throw fail(409, "BUILDER_ACTIVITY_AMBIGUOUS");
            var row = matches.get(0);
            String status = text(row, "state_code");
            var result = JSON.createObjectNode().put("sessionId", id).put("action", action)
                    .put("status", status).put("createdAt", Instant.ofEpochMilli(createdAt).toString());
            if (row.get("finished_at") == null) result.putNull("finishedAt");
            else result.put("finishedAt", Instant.ofEpochMilli(number(row, "finished_at")).toString());
            result.putArray("steps");
            if ("succeeded".equals(status) && ("start".equals(action) || "message".equals(action))) {
                var saved = JSON.readTree(text(row, "response_json"));
                if (!id.equals(saved.path("id").asText())) throw fail(409, "BUILDER_ACTIVITY_UNAVAILABLE");
                var turns = saved.path("turns");
                if (turns.isArray() && !turns.isEmpty()) projectTurn(result, turns.get(turns.size() - 1));
            }
            if (!DETAIL.valid(result)) throw fail(409, "BUILDER_ACTIVITY_UNAVAILABLE");
            return result;
        });
    }

    private static void projectTurn(ObjectNode result, JsonNode turn) {
        String state = turn.path("state").asText();
        if (Set.of("answered", "applied", "pending").contains(state)) result.put("result", state);
        for (var record : turn.path("records")) {
            String step = record.path("step").asText();
            if (STEPS.contains(step)) {
                result.withArray("steps").addObject().put("step", step).put("at", record.path("at").asText());
            }
        }
    }
}
