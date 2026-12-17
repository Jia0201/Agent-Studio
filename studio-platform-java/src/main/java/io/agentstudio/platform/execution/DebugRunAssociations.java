package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.SQLException;
import java.util.*;

/** An owner-scoped index of observed official facts, never a writer of Run state. */
final class DebugRunAssociations {
    private final Jdbc db;
    private final Map<String, Boolean> observed =
            new LinkedHashMap<>(128, 0.75f, true) {
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 4096;
                }
            };
    private final Object[] stripes = new Object[128];

    DebugRunAssociations(Jdbc db) {
        this.db = db;
        Arrays.setAll(stripes, ignored -> new Object());
    }

    private static String scope(Accounts.Actor actor) {
        return Passwords.digest(
                "debug-locator/1:"
                        + actor.tenantId()
                        + "/"
                        + actor.spaceId()
                        + "/"
                        + actor.userId());
    }

    static JsonNode association(String session, JsonNode event) {
        String run = event.at("/payload/run_id").asText();
        String seq = event.path("seq").asText();
        if (!LegacyExecutionProjection.uuid(run) || !seq.matches("[1-9][0-9]{0,17}")) return null;
        var result =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("schemaVersion", "debug-locator/1")
                        .put("sessionId", session)
                        .put("runId", run)
                        .put("startSequence", seq)
                        .put("startEventId", event.path("id").asText());
        String attempt = event.at("/payload/attempt_id").asText();
        if (LegacyExecutionProjection.uuid(attempt)) result.put("attemptId", attempt);
        return result;
    }

    void observe(Accounts.Actor actor, JsonNode link, JsonNode raw) throws Exception {
        for (var event : raw) {
            if (!LegacyExecutionProjection.type(event).equals("session.run_started")
                    || !LegacyExecutionProjection.root(event)) continue;
            var association = association(link.path("id").asText(), event);
            if (association == null) continue;
            save(actor, "run:" + association.path("runId").asText(), association);
            save(actor, "trace:" + trace(actor, association), association);
            if (association.has("attemptId"))
                save(actor, "attempt:" + association.path("attemptId").asText(), association);
        }
    }

    private void save(Accounts.Actor actor, String key, JsonNode value) throws Exception {
        String scopedKey = scope(actor) + ":" + key;
        String cacheKey = scopedKey + ":" + Passwords.digest(json(value));
        synchronized (observed) {
            if (observed.get(cacheKey) != null) return;
        }
        // Serialize only colliding keys; no process-wide monitor is held while accessing the
        // database.
        synchronized (stripes[Math.floorMod(scopedKey.hashCode(), stripes.length)]) {
            synchronized (observed) {
                if (observed.get(cacheKey) != null) return;
            }
            try {
                saveOnce(actor, key, value);
            } catch (SQLException race) {
                if (!Set.of("23505", "23000").contains(race.getSQLState())) throw race;
                saveOnce(actor, key, value);
            }
            synchronized (observed) {
                observed.put(cacheKey, Boolean.TRUE);
            }
        }
    }

    private void saveOnce(Accounts.Actor actor, String key, JsonNode value) throws Exception {
        db.tx(
                c -> {
                    var prior =
                            one(
                                    c,
                                    "SELECT digest,response_json FROM studio_biz_request_view"
                                        + " WHERE actor_id=? AND scope_id=? AND request_key=? FOR"
                                        + " UPDATE",
                                    actor.userId(),
                                    scope(actor),
                                    key);
                    String body = json(value), digest = Passwords.digest(body);
                    if (prior == null)
                        update(
                                c,
                                "INSERT INTO studio_biz_request_view"
                                    + " (actor_id,scope_id,request_key,digest,response_json) VALUES"
                                    + " (?,?,?,?,?)",
                                actor.userId(),
                                scope(actor),
                                key,
                                digest,
                                io.agentstudio.platform.persistence.Jdbc.document(c,body));
                    else if (!digest.equals(text(prior, "digest"))) {
                        String ambiguous = "{\"ambiguous\":true}";
                        update(
                                c,
                                "UPDATE studio_biz_request_view SET digest=?,response_json=?"
                                        + " WHERE actor_id=? AND scope_id=? AND request_key=?",
                                Passwords.digest(ambiguous),
                                io.agentstudio.platform.persistence.Jdbc.document(c,ambiguous),
                                actor.userId(),
                                scope(actor),
                                key);
                    }
                    return null;
                });
    }

    JsonNode lookup(Accounts.Actor actor, String kind, String id) throws Exception {
        if ("trace".equals(kind)) {
            if (!id.matches("[a-f0-9]{32}")) throw fail(400, "INVALID_TRACE_ID");
        } else {
            if (!Set.of("run", "attempt").contains(kind)) throw fail(400, "INVALID_DEBUG_LOCATOR");
            RequestFields.uuid(id);
        }
        return db.read(
                c -> {
                    var row =
                            one(
                                    c,
                                    "SELECT digest,response_json FROM studio_biz_request_view"
                                            + " WHERE actor_id=? AND scope_id=? AND request_key=?",
                                    actor.userId(),
                                    scope(actor),
                                    kind + ":" + id);
                    if (row == null) throw fail(404, "RUN_LOCATOR_NOT_CAPTURED");
                    String body = text(row, "response_json");
                    if (!Passwords.digest(body).equals(text(row, "digest")))
                        throw fail(409, "RUN_LOCATOR_INVALID");
                    var value = ConfigurationStore.JSON.readTree(body);
                    if (value.path("ambiguous").asBoolean())
                        throw fail(409, "RUN_LOCATOR_AMBIGUOUS");
                    String observedId = switch (kind) {
                        case "trace" -> trace(actor, value);
                        case "run" -> value.path("runId").asText();
                        default -> value.path("attemptId").asText();
                    };
                    if (!value.path("schemaVersion").asText().equals("debug-locator/1")
                            || !id.equals(observedId)) throw fail(409, "RUN_LOCATOR_INVALID");
                    RequestFields.uuid(value.path("sessionId").asText());
                    return value;
                });
    }

    private static String trace(Accounts.Actor actor, JsonNode association) {
        return OfficialRunExport.traceId(actor.principal(), association.path("sessionId").asText(),
                association.path("runId").asText());
    }

    static void corroborate(JsonNode association, JsonNode raw) {
        for (var event : raw)
            if (LegacyExecutionProjection.type(event).equals("session.run_started")
                    && LegacyExecutionProjection.root(event)) {
                var observed = association(association.path("sessionId").asText(), event);
                if (association.equals(observed)) return;
            }
        throw fail(409, "RUN_LOCATOR_EVIDENCE_MISMATCH");
    }
}
