package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.resources.Resources;

import java.util.*;
import java.util.concurrent.Executor;

/** A disposable encrypted projection. No runtime calls, authorization decisions or Run writes. */
final class SessionSummaryIndex {
    // The root is one encrypted string. Join the scalar so even a full page needs no value hydration.
    static final String JOIN = """
             LEFT JOIN studio_biz_request_view h ON h.actor_id=s.user_id AND h.scope_id=? AND h.request_key=s.session_id
             LEFT JOIN studio_value_node v ON v.id=h.response_json AND v.root_id=v.id AND v.value_type='string'
            """;
    private static final Set<String> CHANGES = Set.of("session.run_started", "user.message", "session.error",
            "session.interrupted", "session.status_idle", "session.status_terminated",
            "session.requires_action", "session.status_requires_action");
    private final Resources resources;
    private final Executor readers;
    private final Map<String, Long> scheduled = new LinkedHashMap<>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) { return size() > 2048; }
    };

    SessionSummaryIndex(Resources resources, Executor readers) {
        this.resources = resources;
        this.readers = readers;
    }

    static String scope(WorkspacePrincipal owner) {
        return Passwords.digest(String.join("/", "session-summary/v1", owner.tenantId(),
                owner.workspaceId(), owner.userId()));
    }

    private static String binding(WorkspacePrincipal owner, Map<String, Object> row) throws Exception {
        return json(List.of(scope(owner), text(row, "session_id"), text(row, "agent_id"),
                number(row, "configuration_revision"), text(row, "origin"), text(row, "engine"),
                text(row, "official_session_id"), text(row, "official_runtime_session_id"), text(row, "created_at")));
    }

    private JsonNode open(Map<String, Object> row, String aad) {
        String sealed = text(row, "sealed_summary");
        if (sealed.isBlank() || !Passwords.digest(sealed).equals(text(row, "summary_digest"))) return null;
        try {
            return JSON.readTree(resources.decrypt(sealed, aad));
        } catch (Exception unavailable) {
            // Key rotation or a changed binding is a miss. Never substitute another session's title.
            return null;
        }
    }

    ObjectNode read(WorkspacePrincipal owner, Map<String, Object> row) throws Exception {
        var pending = DebugSessionHistory.unavailable(row).put("summaryPending", true);
        var value = open(row, binding(owner, row));
        if (value == null || !(value.get("item") instanceof ObjectNode item)
                || !pending.get("sessionId").equals(item.get("sessionId"))) return pending;
        // A new claim or a new ACK invalidates both the last-run identity and deletion status.
        if (number(row, "unresolved") != 0 || number(row, "admitted") != value.path("admitted").asLong(-1))
            return pending.put("title", item.get("title").asText());
        if (!item.path("canDelete").asBoolean()) item.put("summaryPending", true);
        return item;
    }

    private static long checkpoint(JsonNode raw) {
        long latest = 0;
        boolean started = false;
        for (var event : raw) {
            String type = LegacyExecutionProjection.type(event);
            if (!CHANGES.contains(type) || !LegacyExecutionProjection.root(event)) continue;
            if ("session.run_started".equals(type)) started = true;
            latest = Math.max(latest, LegacyExecutionProjection.sequence(event));
        }
        return started ? latest : 0;
    }

    // Keep ordering and identity for the same input matching used by the live projection.
    // Only title-sized user text may enter the queue. Never retain answers, tools or file payloads.
    private static JsonNode evidence(JsonNode raw) {
        var copy = JSON.createArrayNode();
        for (var event : raw) {
            String type = LegacyExecutionProjection.type(event);
            var item = copy.addObject().put("type", type);
            for (String key : List.of("id", "sessionId", "seq", "createdAt", "occurredAt", "occurred_at"))
                if (event.path(key).isValueNode()) item.set(key, event.get(key));
            if (!LegacyExecutionProjection.root(event)) item.put("source", "child");
            var payload = event.path("payload");
            var target = item.putObject("payload");
            for (String key : List.of("run_id", "turn_id", "status", "occurred_at"))
                if (payload.path(key).isValueNode()) target.set(key, payload.get(key));
            if (type.equals("user.message") && !item.has("source") && payload.path("text").isTextual())
                target.put("text", DebugSessionHistory.title(payload.get("text").textValue()));
            if (type.equals("session.error") && payload.at("/error/code").isTextual())
                target.putObject("error").set("code", payload.at("/error/code"));
        }
        return copy;
    }

    void observe(WorkspacePrincipal owner, JsonNode link, JsonNode raw) {
        long sequence = checkpoint(raw);
        if (sequence > 0) enqueue(owner, link, sequence, raw, null);
    }

    // A verified first ACK supplies a title only. Never infer a Run or permission to delete.
    void firstAccepted(WorkspacePrincipal owner, JsonNode link, String title) {
        if (!title.isBlank()) enqueue(owner, link, 0, null, title);
    }

    private void enqueue(WorkspacePrincipal owner, JsonNode link, long sequence, JsonNode raw, String title) {
        String key = scope(owner) + "/" + link.path("id").asText() + "/" + link.path("configurationRevision").asText()
                + "/" + link.path("officialRuntimeSessionId").asText();
        synchronized (scheduled) {
            if (scheduled.getOrDefault(key, -1L) >= sequence) return;
            scheduled.put(key, sequence);
        }
        try {
            JsonNode session = link.deepCopy();
            var events = raw == null ? null : evidence(raw);
            readers.execute(() -> {
                try {
                    synchronized (scheduled) {
                        if (scheduled.getOrDefault(key, -1L) > sequence) return;
                    }
                    var row = resources.db.read(c -> DebugSessionHistory.observed(c, owner, session));
                    if (row != null) {
                        var item = events == null
                                ? DebugSessionHistory.unavailable(row).put("title", title).put("summaryPending", true)
                                : DebugSessionHistory.project(owner, row, events);
                        if (save(owner, row, sequence, item)) return;
                    }
                } catch (Exception unavailable) {
                    if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
                }
                synchronized (scheduled) { scheduled.remove(key, sequence); }
            });
        } catch (RuntimeException unavailable) {
            // Pool saturation must never block the event response or the observability exporter.
            synchronized (scheduled) { scheduled.remove(key, sequence); }
        }
    }

    void remember(WorkspacePrincipal owner, Map<String, Object> row, JsonNode raw, ObjectNode item) {
        try {
            save(owner, row, checkpoint(raw), item);
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            // A failed projection must not discard a successful single-session read.
        }
    }

    private boolean save(WorkspacePrincipal owner, Map<String, Object> row, long sequence,
            ObjectNode item) throws Exception {
        // project() only supplies a last run when every admitted root is accounted for.
        if (sequence == 0) {
            if (!item.path("summaryPending").asBoolean() || number(row, "admitted") != 1
                    || number(row, "unresolved") != 0) return false;
        } else if (!item.hasNonNull("lastRunId")) return false;
        String id = text(row, "session_id"), scope = scope(owner), aad = binding(owner, row);
        String body = json(Map.of("admitted", number(row, "admitted"), "sequence", sequence, "item", item));
        return resources.db.tx(c -> {
            var prior = one(c, """
                    SELECT h.digest AS summary_digest,v.value_text AS sealed_summary
                      FROM studio_biz_request_view h
                      LEFT JOIN studio_value_node v ON v.id=h.response_json AND v.root_id=v.id AND v.value_type='string'
                     WHERE h.actor_id=? AND h.scope_id=? AND h.request_key=? FOR UPDATE
                    """, owner.userId(), scope, id);
            if (prior != null) {
                var previous = open(prior, aad);
                // Older background work must not supersede a newer observation.
                if (previous != null && previous.path("sequence").asLong() >= sequence) return true;
            }
            String sealed = resources.encrypt(body, aad);
            String digest = Passwords.digest(sealed);
            Object root = document(c, json(sealed));
            if (prior == null)
                update(c, "INSERT INTO studio_biz_request_view"
                        + " (actor_id,scope_id,request_key,digest,response_json) VALUES (?,?,?,?,?)",
                        owner.userId(), scope, id, digest, root);
            else
                update(c, "UPDATE studio_biz_request_view SET digest=?,response_json=?"
                        + " WHERE actor_id=? AND scope_id=? AND request_key=?",
                        digest, root, owner.userId(), scope, id);
            return true;
        });
    }
}
