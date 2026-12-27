package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.validation.RequestFields;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;

/** Single attempt per committed delivery. An in-flight notification is never evidence of admission. */
public final class WorkbenchDispatch implements AutoCloseable {
    public static final String PREFERENCE = "respond-async, wait=0";
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(WorkbenchDispatch.class);
    private final Jdbc db;
    private final ThreadPoolExecutor workers;
    private record Ticket(WorkspacePrincipal owner, String session, String key) {}
    private final ConcurrentMap<Ticket, CompletableFuture<Void>> active = new ConcurrentHashMap<>();

    public WorkbenchDispatch(Jdbc db, StudioExecutors pools) {
        this.db = db;
        workers = pools.workers(StudioExecutors.Lane.CHAT_DISPATCH);
    }

    static ObjectNode pending(String id, String key, String version) {
        return ConfigurationStore.JSON.createObjectNode().put("state", "submitting")
                .put("requestKey", key).put("sessionId", id).put("applicationVersionId", version).putNull("run");
    }

    void schedule(WorkspacePrincipal owner, String session, String key, String hash, Callable<JsonNode> send) throws Exception {
        var ticket = new Ticket(owner, session, key);
        var done = new CompletableFuture<Void>();
        if (active.putIfAbsent(ticket, done) != null) throw fail(409, "DELIVERY_RESULT_UNKNOWN");
        try {
            workers.execute(() -> {
                long start = System.nanoTime();
                try (var timing = JdbcTiming.begin()) {
                    JdbcTiming.mark(JdbcTiming.TurnPhase.AUTH);
                    try {
                        send.call();
                    } catch (Exception failure) {
                        // The delivery itself, not an HTTP exception, determines whether it is safe to retry.
                        LOG.warn("workbench_dispatch_incomplete error={}", failure.getClass().getSimpleName());
                    } finally {
                        JdbcTiming.mark(JdbcTiming.TurnPhase.ACK);
                        LOG.info("workbench_dispatch durationMs={}{}", TimeUnit.NANOSECONDS.toMillis(
                                System.nanoTime() - start), timing.fields());
                    }
                } finally {
                    done.complete(null);
                    active.remove(ticket, done);
                }
            });
        } catch (RejectedExecutionException busy) {
            active.remove(ticket, done);
            done.complete(null);
            reject(owner, session, key, hash, busy);
            throw fail(429, "CHAT_DISPATCH_BUSY");
        }
    }

    /** Only before the outbound turn, never on a transport timeout or a missing ACK. */
    void reject(WorkspacePrincipal owner, String session, String key, String hash, Exception reason) throws Exception {
        String code = reason instanceof ConfigurationStore.Failure f && f.getMessage() != null
                && f.getMessage().matches("[A-Z][A-Z0-9_]{0,80}") ? f.getMessage() : "CHAT_PREPARATION_FAILED";
        db.tx(c -> update(c, """
                UPDATE studio_agent_delivery_view SET delivery_status='not_dispatched',receipt_json=?
                 WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND request_key=?
                   AND delivery_status='dispatching' AND request_sha256=?
                """, document(c, ConfigurationStore.JSON.createObjectNode().put("rejection", code).toString()),
                owner.tenantId(), owner.workspaceId(), owner.userId(), session, key, hash));
    }

    // While waiting in the worker queue a deployment can change, a user can be removed
    // or the application can be deleted. Recheck those mutable facts in one indexed read.
    void requireActive(WorkspacePrincipal owner, JsonNode link, String origin, String key, String hash) throws Exception {
        boolean plaza = origin.startsWith("origin:plaza:");
        var args = new java.util.ArrayList<Object>(java.util.List.of(owner.tenantId(), owner.workspaceId(),
                owner.userId(), link.get("id").asText(), link.get("agentId").asText(),
                link.get("configurationRevision").asLong(), link.get("officialSessionId").asText(), key, hash,
                owner.userId(), owner.workspaceId(), owner.tenantId()));
        if (plaza) args.add(origin.substring("origin:plaza:".length()));
        String sql = """
                SELECT d.session_id FROM studio_agent_delivery_view d
                JOIN studio_agent_session_view ss ON ss.tenant_id=d.tenant_id AND ss.workspace_id=d.workspace_id
                  AND ss.user_id=d.user_id AND ss.session_id=d.session_id
                WHERE d.tenant_id=? AND d.workspace_id=? AND d.user_id=? AND d.session_id=?
                  AND ss.agent_id=? AND ss.configuration_revision=? AND ss.official_session_id=?
                  AND d.request_key=? AND d.request_sha256=? AND d.delivery_status='dispatching'
                  AND EXISTS (%s AND u.id=? AND s.id=? AND t.id=?)
                """.formatted(io.agentstudio.platform.identity.Accounts.CONTEXT);
        String deployed = plaza ? """
                  AND EXISTS (SELECT 1 FROM studio_agent_deployment_view p
                     WHERE p.tenant_id=ss.tenant_id AND p.space_id=ss.workspace_id AND p.user_id=ss.user_id
                       AND p.agent_id=ss.agent_id AND p.release_id=?)
                """ : "";
        if (db.read(c -> one(c, sql + deployed, args.toArray())) == null)
            throw fail(409, "CHAT_ACCESS_CHANGED");
    }

    /** Wait once without a JDBC connection. Always authorise and read the durable receipt. */
    public ObjectNode status(WorkspacePrincipal owner, String id, String clientKey, String deployment) throws Exception {
        RequestFields.uuid(id);
        RequestFields.requestKey(clientKey);
        String key = deployment == null ? clientKey : ConfigurationStore.hash("published-turn:"
                + ConfigurationStore.hash("web:" + RequestFields.uuid(deployment) + ":" + clientKey));
        var completion = active.get(new Ticket(owner, id, key));
        if (completion != null) {
            try { completion.get(30, TimeUnit.SECONDS); }
            catch (TimeoutException waiting) { /* still pending, or acknowledged concurrently */ }
        }
        return db.read(c -> {
            var record = one(c, """
                    SELECT d.delivery_status,d.receipt_json,s.agent_id,s.configuration_revision,o.request_key AS origin,
                           s.official_session_id
                      FROM studio_agent_session_view s
                      JOIN studio_agent_app_view a ON a.tenant_id=s.tenant_id AND a.workspace_id=s.workspace_id
                       AND a.agent_id=s.agent_id AND a.created_by=s.user_id
                      JOIN studio_agent_delivery_view d ON d.tenant_id=s.tenant_id AND d.workspace_id=s.workspace_id
                       AND d.user_id=s.user_id AND d.session_id=s.session_id AND d.request_key=?
                      JOIN studio_agent_delivery_view o ON o.tenant_id=s.tenant_id AND o.workspace_id=s.workspace_id
                       AND o.user_id=s.user_id AND o.session_id=s.session_id AND o.delivery_status='acknowledged'
                       AND (o.request_key IN ('origin:debug','origin:python_debug') OR o.request_key LIKE 'origin:plaza:%')
                     WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=? AND s.session_id=?
                    """, key, owner.tenantId(), owner.workspaceId(), owner.userId(), id);
            if (record == null) throw fail(404, "SESSION_NOT_FOUND");
            String origin = text(record, "origin");
            if (deployment == null) {
                if (!origin.equals("origin:debug") && !origin.equals("origin:python_debug"))
                    throw fail(404, "SESSION_NOT_FOUND");
            } else if (one(c, """
                    SELECT d.id FROM studio_agent_deployment_view d JOIN studio_agent_release_view r
                      ON d.tenant_id=r.tenant_id AND d.space_id=r.space_id AND d.user_id=r.user_id
                     AND d.agent_id=r.agent_id AND d.release_id=r.id
                     WHERE d.tenant_id=? AND d.space_id=? AND d.user_id=? AND d.id=? AND d.agent_id=?
                       AND r.configuration_revision=? AND CONCAT('origin:plaza:',d.release_id)=?
                    """, owner.tenantId(), owner.workspaceId(), owner.userId(), deployment, text(record,"agent_id"),
                    number(record,"configuration_revision"), origin) == null) throw fail(404, "SESSION_NOT_FOUND");
            var result = ConfigurationStore.JSON.createObjectNode().put("sessionId", id)
                    .put("requestKey", clientKey).putNull("run");
            String state = text(record, "delivery_status");
            if ("dispatching".equals(state)) return result.put("state", "submitting");
            String raw = text(record, "receipt_json");
            var receipt = raw.isBlank() ? null : ConfigurationStore.JSON.readTree(raw);
            if ("not_dispatched".equals(state)) return result.put("state", "rejected").put("code",
                    receipt == null ? "CHAT_PREPARATION_FAILED" : receipt.path("rejection").asText("CHAT_PREPARATION_FAILED"));
            if (!"acknowledged".equals(state) || receipt == null || text(record, "official_session_id").isBlank()
                    || !key.equals(receipt.at("/studio/requestKey").asText())) throw fail(409, "DELIVERY_RESULT_UNKNOWN");
            // Never expose private capabilities, knowledge metadata or sandbox grants.
            var safe = result.put("accepted", true).putObject("receipt");
            safe.putObject("studio").put("requestKey", clientKey);
            String sequence = receipt.path("inputEventSeq").asText("");
            if (!sequence.matches("[1-9][0-9]{0,18}")
                    || (sequence.length() == 19 && sequence.compareTo(Long.toString(Long.MAX_VALUE)) > 0))
                throw fail(409, "DELIVERY_RESULT_UNKNOWN");
            safe.put("inputEventSeq", sequence);
            if (receipt.hasNonNull("runId")) safe.put("runId", RequestFields.uuid(receipt.get("runId").asText()));
            if (receipt.hasNonNull("inputEventId")) safe.put("inputEventId", receipt.get("inputEventId").asText());
            return result;
        });
    }

    @Override public void close() {
        workers.shutdown();
        try {
            if (!workers.awaitTermination(30, TimeUnit.SECONDS)) StudioExecutors.stop(workers);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            StudioExecutors.stop(workers);
        }
    }
}
