package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** An owner-scoped index of observed official facts, never a writer of Run state. */
public final class DebugRunAssociations implements AutoCloseable {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(DebugRunAssociations.class);
    private static final String AMBIGUOUS = "{\"ambiguous\":true}";
    private record Locator(WorkspacePrincipal owner, String scope, String key) {}
    private final ThreadPoolExecutor workers;
    // Guarded by observed. Entries include failed writes and are bounded independently of the pool.
    private final Map<Locator, Pending> pending = new HashMap<>();
    private boolean closed;
    private final Jdbc db;
    private final Map<String, Boolean> observed =
            new LinkedHashMap<>(128, 0.75f, true) {
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 4096;
                }
            };
    private final Object[] stripes = new Object[128];

    DebugRunAssociations(Jdbc db) {
        this(db, null);
    }

    public DebugRunAssociations(Jdbc db, StudioExecutors pools) {
        this.db = db;
        workers = pools == null ? null : pools.workers(StudioExecutors.Lane.OBSERVABILITY);
        Arrays.setAll(stripes, ignored -> new Object());
    }

    private static String scope(WorkspacePrincipal actor) {
        return Passwords.digest(
                "debug-locator/1:"
                        + actor.tenantId()
                        + "/"
                        + actor.workspaceId()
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
        var owner = actor.principal();
        String scope = scope(owner);
        for (var event : raw) {
            if (!LegacyExecutionProjection.type(event).equals("session.run_started")
                    || !LegacyExecutionProjection.root(event)) continue;
            var fact = association(link.path("id").asText(), event);
            if (fact == null) continue;
            // Capture identifiers only. Never retain an actor, mutable transcript or credentials.
            String body = json(fact);
            enqueue(new Locator(owner, scope, "run:" + fact.path("runId").asText()), body);
            enqueue(new Locator(owner, scope, "trace:" + trace(actor, fact)), body);
            if (fact.has("attemptId"))
                enqueue(new Locator(owner, scope, "attempt:" + fact.path("attemptId").asText()), body);
        }
    }

    private void enqueue(Locator locator, String body) throws Exception {
        String cacheKey = locator.scope + ":" + locator.key + ":" + Passwords.digest(body);
        Pending write;
        synchronized (observed) {
            if (closed) throw fail(503, "RUN_LOCATOR_UNAVAILABLE");
            if (observed.get(cacheKey) != null) return;
            write = pending.get(locator);
            if (write != null) {
                // Conflicting evidence is sticky even when observation races the first commit.
                if (!write.body.equals(body)) write.body = AMBIGUOUS;
                if (write.scheduled) return;
                write.scheduled = true;
            } else if (workers != null && pending.size() < 4096) {
                write = new Pending(locator, body);
                pending.put(locator, write);
            }
        }
        if (write == null) {
            save(locator, body);
            return;
        }
        try {
            workers.execute(write);
        } catch (RejectedExecutionException saturated) {
            // Apply backpressure instead of dropping an admitted locator.
            write.persist();
        }
    }

    private final class Pending implements Runnable {
        final Locator locator;
        String body;
        boolean scheduled = true;

        Pending(Locator locator, String body) {
            this.locator = locator;
            this.body = body;
        }

        @Override public void run() {
            try {
                persist();
            } catch (Exception unavailable) {
                // Another observation, a deep link, or shutdown will retry this exact fact.
                LOG.warn("Debug locator deferred error={}", unavailable.getClass().getSimpleName());
            }
        }

        synchronized void persist() throws Exception {
            while (true) {
                String current;
                synchronized (observed) {
                    if (pending.get(locator) != this) return;
                    current = body;
                }
                try {
                    save(locator, current);
                } catch (Exception unavailable) {
                    synchronized (observed) { scheduled = false; }
                    throw unavailable;
                }
                synchronized (observed) {
                    if (!body.equals(current)) continue;
                    pending.remove(locator);
                    return;
                }
            }
        }
    }

    private void save(Locator locator, String body) throws Exception {
        String scopedKey = locator.scope + ":" + locator.key;
        String cacheKey = scopedKey + ":" + Passwords.digest(body);
        synchronized (stripes[Math.floorMod(scopedKey.hashCode(), stripes.length)]) {
            synchronized (observed) {
                if (observed.get(cacheKey) != null) return;
            }
            try {
                saveOnce(locator, body);
            } catch (SQLException race) {
                if (!"23505".equals(race.getSQLState()) && !"23000".equals(race.getSQLState())) throw race;
                saveOnce(locator, body);
            }
            synchronized (observed) {
                observed.put(cacheKey, Boolean.TRUE);
            }
        }
    }

    private void saveOnce(Locator locator, String body) throws Exception {
        var actor = locator.owner;
        String key = locator.key;
        db.tx(
                c -> {
                    var prior =
                            one(
                                    c,
                                    "SELECT digest,response_json FROM studio_biz_request_view"
                                        + " WHERE actor_id=? AND scope_id=? AND request_key=? FOR"
                                        + " UPDATE",
                                    actor.userId(),
                                    locator.scope,
                                    key);
                    String digest = Passwords.digest(body);
                    if (prior == null)
                        update(
                                c,
                                "INSERT INTO studio_biz_request_view"
                                    + " (actor_id,scope_id,request_key,digest,response_json) VALUES"
                                    + " (?,?,?,?,?)",
                                actor.userId(),
                                locator.scope,
                                key,
                                digest,
                                io.agentstudio.platform.persistence.Jdbc.document(c,body));
                    else if (!digest.equals(text(prior, "digest"))) {
                        update(
                                c,
                                "UPDATE studio_biz_request_view SET digest=?,response_json=?"
                                        + " WHERE actor_id=? AND scope_id=? AND request_key=?",
                                Passwords.digest(AMBIGUOUS),
                                io.agentstudio.platform.persistence.Jdbc.document(c, AMBIGUOUS),
                                actor.userId(),
                                locator.scope,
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
        var owner = actor.principal();
        var locator = new Locator(owner, scope(owner), kind + ":" + id);
        Pending write;
        synchronized (observed) { write = pending.get(locator); }
        // Help a queued write or join an in-flight commit for this owner and key only.
        // A pending fact is never returned directly or treated as authorization.
        if (write != null) write.persist();
        return db.read(
                c -> {
                    var row =
                            one(
                                    c,
                                    "SELECT digest,response_json FROM studio_biz_request_view"
                                            + " WHERE actor_id=? AND scope_id=? AND request_key=?",
                                    actor.userId(),
                                    locator.scope,
                                    locator.key);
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

    @Override public void close() throws Exception {
        List<Pending> drain;
        synchronized (observed) {
            closed = true;
            drain = List.copyOf(pending.values());
        }
        if (workers == null) return;
        workers.shutdown();
        for (var write : drain) write.run();
        if (!workers.awaitTermination(10, TimeUnit.SECONDS))
            LOG.warn("Debug locator shutdown timed out");
        synchronized (observed) {
            // The authoritative session.run_started events rebuild these rows on the next read.
            if (!pending.isEmpty()) LOG.warn("Debug locators awaiting reconstruction count={}", pending.size());
        }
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
