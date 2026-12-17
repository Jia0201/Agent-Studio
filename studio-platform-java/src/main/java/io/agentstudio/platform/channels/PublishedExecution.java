package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.validation.RequestFields;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Authenticated published-channel adapter. Official Service remains the sole Run writer. */
public final class PublishedExecution {
    private final ConfigurationStore configurations;
    private final Resources resources;
    private final ExecutionLinks execution;
    private final AgentPublications publications;
    private final LegacyExecutionProjection projection;

    public PublishedExecution(
            ConfigurationStore configurations,
            Resources resources,
            ExecutionLinks execution,
            AgentPublications publications) {
        this.configurations = configurations;
        this.resources = resources;
        this.execution = execution;
        this.publications = publications;
        this.projection =
                execution == null
                        ? null
                        : new LegacyExecutionProjection(resources.db, configurations, execution);
    }

    private void access(Accounts.Actor actor, String applicationId) throws Exception {
        RequestFields.uuid(applicationId);
        resources.db.read(
                c -> {
                    var context =
                            one(
                                    c,
                                    Accounts.CONTEXT + " AND u.id=? AND s.id=?",
                                    actor.userId(),
                                    actor.spaceId());
                    if (context == null || !text(context, "tenant_id").equals(actor.tenantId()))
                        throw fail(403, "WORKSPACE_FORBIDDEN");
                    return null;
                });
        configurations.get(actor.principal(), applicationId, null);
        if (execution == null || publications == null) throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
    }

    /** Current release pointer, without executing the Agent or resolving secrets. */
    JsonNode current(Accounts.Actor actor, String applicationId) throws Exception {
        access(actor, applicationId);
        return resources.db.read(
                c -> {
                    var pointer = publications.pointer(c, actor, applicationId, false);
                    if (pointer == null) throw fail(409, "AGENT_NOT_PUBLISHED");
                    var release = publications.release(c, actor, text(pointer, "release_id"));
                    if (!text(release, "agent_id").equals(applicationId))
                        throw fail(409, "PUBLICATION_POINTER_INVALID");
                    var result = ConfigurationStore.JSON.createObjectNode();
                    result.set("release", AgentPublications.releaseView(release));
                    result.set("deployment", AgentPublications.pointerView(pointer, release));
                    return result;
                });
    }

    private JsonNode ownedPublishedSession(
            Accounts.Actor actor, String applicationId, String sessionId) throws Exception {
        return ownedPublishedSession(actor, applicationId, sessionId, null);
    }

    private JsonNode ownedPublishedSession(
            Accounts.Actor actor, String applicationId, String sessionId, String plazaRelease) throws Exception {
        access(actor, applicationId);
        RequestFields.uuid(sessionId);
        var link = execution.session(actor.principal(), sessionId);
        if (!link.path("agentId").asText().equals(applicationId)
                || execution.debugSession(actor.principal(), sessionId)
                || !Objects.equals(plazaRelease, execution.plazaRelease(actor.principal(), sessionId)))
            throw fail(404, "SESSION_NOT_FOUND");
        var published =
                resources.db.read(
                        c ->
                                one(
                                        c,
                                        "SELECT configuration_hash FROM studio_agent_release_view"
                                            + " WHERE tenant_id=? AND space_id=? AND user_id=? AND"
                                            + " agent_id=? AND configuration_revision=?",
                                        actor.tenantId(),
                                        actor.spaceId(),
                                        actor.userId(),
                                        applicationId,
                                        link.path("configurationRevision").asLong()));
        if (published == null) throw fail(409, "SESSION_CONFIGURATION_NOT_PUBLISHED");
        var fixed =
                configurations.get(
                        actor.principal(),
                        applicationId,
                        link.path("configurationRevision").asLong());
        if (!fixed.path("contentSha256").asText().equals(text(published, "configuration_hash")))
            throw fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        if (!ExecutionLinks.matchesEngine(fixed.path("definition"), link.path("engine").asText()))
            throw fail(409, "SESSION_ENGINE_MISMATCH");
        return link;
    }

    JsonNode send(
            Accounts.Actor actor,
            String applicationId,
            String sessionId,
            String input,
            String idempotencyKey)
            throws Exception {
        return send(actor, applicationId, sessionId, input, idempotencyKey, false);
    }

    JsonNode send(Accounts.Actor actor, String applicationId, String sessionId,
            String input, String idempotencyKey, boolean external) throws Exception {
        return send(actor, applicationId, sessionId, input, idempotencyKey, external, null);
    }

    ArrayNode files(JsonNode input) throws Exception {
        return ChannelFiles.input(execution, input);
    }

    SessionFiles sessionFiles() {
        return execution == null ? null : execution.sessionFiles();
    }

    JsonNode send(Accounts.Actor actor, String applicationId, String sessionId,
            String input, String idempotencyKey, boolean external, ArrayNode files) throws Exception {
        return send(actor, applicationId, sessionId, input, idempotencyKey, external, files, null);
    }

    private JsonNode currentPlaza(Accounts.Actor actor, String applicationId, String deployment) throws Exception {
        var published = current(actor, applicationId);
        if (!deployment.equals(published.at("/deployment/id").asText()))
            throw fail(404, "AGENT_DEPLOYMENT_NOT_FOUND");
        return published;
    }

    SessionFiles plazaFiles(Accounts.Actor actor, String applicationId, String deployment) throws Exception {
        var published = currentPlaza(actor, applicationId, deployment);
        var fixed = configurations.get(actor.principal(), applicationId,
                published.at("/release/configurationRevision").asLong());
        if (!fixed.path("contentSha256").equals(published.at("/release/contentSha256")))
            throw fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        return execution.publishedSessionFiles(fixed);
    }

    JsonNode sendPlaza(Accounts.Actor actor, String applicationId, String sessionId,
            String input, String idempotencyKey, String deployment, ArrayNode files) throws Exception {
        var published = currentPlaza(actor, applicationId, deployment);
        return send(actor, applicationId, sessionId, input, idempotencyKey, false, files, published);
    }

    private JsonNode send(Accounts.Actor actor, String applicationId, String sessionId,
            String input, String idempotencyKey, boolean external, ArrayNode files, JsonNode plaza) throws Exception {
        String plazaRelease = plaza == null ? null : plaza.at("/release/id").asText();
        RequestFields.requestKey(idempotencyKey);
        if (input == null || input.isBlank() || input.length() > 32768)
            throw fail(400, "INVALID_MESSAGE");
        access(actor, applicationId);
        String sessionKey =
                ConfigurationStore.hash("published:" + applicationId + ":" + idempotencyKey);
        if (sessionId == null) {
            String deterministic =
                    UUID.nameUUIDFromBytes(
                                    (actor.tenantId()
                                                    + "/"
                                                    + actor.spaceId()
                                                    + "/"
                                                    + actor.userId()
                                                    + "/"
                                                    + sessionKey)
                                            .getBytes(StandardCharsets.UTF_8))
                            .toString();
            JsonNode existing = null;
            try {
                existing = execution.session(actor.principal(), deterministic);
            } catch (ConfigurationStore.Failure absent) {
                if (absent.status != 404) throw absent;
            }
            if (existing != null) {
                sessionId = deterministic;
                ownedPublishedSession(actor, applicationId, sessionId, plazaRelease);
            } else {
                var published = plaza == null ? current(actor, applicationId) : plaza;
                long revision = published.at("/release/configurationRevision").asLong();
                var fixed = configurations.get(actor.principal(), applicationId, revision);
                if (external && !ConfigurationStore.knowledgeBindings(fixed.path("definition")).isEmpty())
                    throw fail(403, "KNOWLEDGE_VERIFIED_MEMBER_REQUIRED");
                if (!fixed.path("contentSha256").equals(published.at("/release/contentSha256")))
                    throw fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
                execution.checkPublishedAttachments(fixed, files);
                var session = plaza == null
                        ? execution.createSession(actor.principal(), applicationId, revision, sessionKey)
                        : execution.createPlazaSession(actor.principal(), applicationId, revision, sessionKey, plazaRelease);
                sessionId = session.path("id").asText();
            }
        } else ownedPublishedSession(actor, applicationId, sessionId, plazaRelease);
        var link = execution.session(actor.principal(), sessionId);
        if (plaza != null && link.path("configurationRevision").asLong()
                != plaza.at("/release/configurationRevision").asLong()) throw fail(404, "SESSION_NOT_FOUND");
        var saved = configurations.get(actor.principal(), applicationId,
                link.path("configurationRevision").asLong());
        if (external && !ConfigurationStore.knowledgeBindings(saved.path("definition")).isEmpty())
            throw fail(403, "KNOWLEDGE_VERIFIED_MEMBER_REQUIRED");
        var receipt =
                execution.send(
                        actor.principal(),
                        sessionId,
                        ConfigurationStore.hash("published-turn:" + idempotencyKey),
                        input, files);
        ObjectNode result =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("accepted", true)
                        .put("sessionId", sessionId)
                        .put("applicationVersionId", saved.at("/definition/presentation/versionId")
                                .asText(saved.path("id").asText()))
                        .putNull("run");
        result.set("receipt", receipt);
        // Observation failure after a durable acknowledgement must not misreport dispatch failure.
        try {
            long after = receipt.path("studio").path("beforeSequence").asLong(-1);
            if (after >= 0)
                for (var run : projection.sessionRuns(actor, sessionId))
                    if (run.path("startSequence").asLong() > after && matchesReceipt(receipt, run)) {
                        result.set("run", run);
                        break;
                    }
        } catch (Exception unavailable) {
            result.put("observationStatus", "unavailable");
        }
        return result;
    }

    /** New isolated receipts identify their own turn even when a different request starts first. */
    static boolean matchesReceipt(JsonNode receipt, JsonNode run) {
        if (receipt.hasNonNull("runId") && !receipt.get("runId").equals(run.path("id"))) return false;
        for (String field : List.of("inputEventSeq", "inputEventId"))
            if (receipt.hasNonNull(field) && !receipt.get(field).asText().equals(run.path(field).asText()))
                return false;
        return true;
    }

    JsonNode session(Accounts.Actor actor, String applicationId, String sessionId)
            throws Exception {
        return ownedPublishedSession(actor, applicationId, sessionId);
    }

    List<JsonNode> runs(Accounts.Actor actor, String applicationId, String sessionId)
            throws Exception {
        ownedPublishedSession(actor, applicationId, sessionId);
        var result = new ArrayList<JsonNode>();
        projection.sessionRuns(actor, sessionId).forEach(result::add);
        return result;
    }

    JsonNode run(Accounts.Actor actor, String applicationId, String sessionId, String runId)
            throws Exception {
        ownedPublishedSession(actor, applicationId, sessionId);
        return projection.run(actor, sessionId, RequestFields.uuid(runId));
    }

    Object events(
            Accounts.Actor actor,
            String applicationId,
            String sessionId,
            String runId,
            String after)
            throws Exception {
        ownedPublishedSession(actor, applicationId, sessionId);
        return projection.events(
                actor, sessionId, RequestFields.uuid(runId), after == null ? "0" : after);
    }

    JsonNode cancel(Accounts.Actor actor, String applicationId, String sessionId, String runId)
            throws Exception {
        ownedPublishedSession(actor, applicationId, sessionId);
        projection.run(actor, sessionId, RequestFields.uuid(runId));
        return execution.cancel(actor.principal(), sessionId, runId);
    }

    /**
     * Consumption projection: never return officialEvent, system prompts or model/tool evidence.
     */
    JsonNode publicEvents(
            Accounts.Actor actor,
            String applicationId,
            String sessionId,
            String after,
            String requestedRun)
            throws Exception {
        if (after == null || !after.matches("[0-9]{1,18}")) throw fail(400, "INVALID_CURSOR");
        if (requestedRun != null) RequestFields.uuid(requestedRun);
        var link = ownedPublishedSession(actor, applicationId, sessionId);
        var raw = execution.runtimeEvents(actor.principal(), sessionId, "0");
        var configuration =
                configurations.get(
                        actor.principal(),
                        applicationId,
                        link.path("configurationRevision").asLong());
        var all = LegacyExecutionProjection.runs(link, configuration, raw);
        var known = new HashMap<String, JsonNode>();
        for (var run : all) known.put(run.path("id").asText(), run);
        if (requestedRun != null && !known.containsKey(requestedRun))
            throw fail(404, "RUN_NOT_FOUND");
        var result = ConfigurationStore.JSON.createObjectNode();
        var items = result.putArray("items");
        String runId = null;
        long cursor = Long.parseLong(after);
        for (var event : raw) {
            long sequence = event.path("seq").asLong();
            cursor = Math.max(cursor, sequence);
            String type = LegacyExecutionProjection.type(event);
            var payload = event.path("payload");
            if (type.equals("session.run_started")) runId = payload.path("run_id").asText();
            if (runId == null
                    || !known.containsKey(runId)
                    || requestedRun != null && !requestedRun.equals(runId)
                    || sequence <= Long.parseLong(after)) continue;
            String exposed =
                    switch (type) {
                        case "session.run_started" -> "run.started";
                        case "agent.message" -> "agent.output.completed";
                        case "session.error" -> "run.failed";
                        case "session.status_idle" ->
                                "run." + known.get(runId).path("status").asText();
                        case "session.status_terminated" ->
                                "run." + known.get(runId).path("status").asText();
                        case "session.interrupted" ->
                                switch (payload.path("status").asText()) {
                                    case "interrupt_requested" -> "run.cancel_requested";
                                    case "interrupted" -> "run.cancelled";
                                    default -> null;
                                };
                        default -> null;
                    };
            if (exposed == null) continue;
            var item =
                    items.addObject()
                            .put("schemaVersion", "agent-event/0.1.0")
                            .put("eventId", event.path("id").asText())
                            .put("eventType", exposed)
                            .put("runId", runId)
                            .put("eventSequence", Long.toString(sequence));
            String occurred = LegacyExecutionProjection.time(event);
            if (occurred != null) item.put("occurredAt", occurred);
            var safe = item.putObject("payload");
            if (type.equals("agent.message") && payload.path("text").isTextual())
                safe.put("output", payload.path("text").asText());
            if (type.equals("session.error"))
                safe.put("code", "OFFICIAL_EXECUTION_FAILED").put("message", "智能体执行失败，请稍后重试或联系管理员");
        }
        result.put("nextCursor", Long.toString(cursor));
        result.putNull("run");
        JsonNode selected =
                requestedRun == null
                        ? (all.isEmpty() ? null : all.get(all.size() - 1))
                        : known.get(requestedRun);
        if (selected != null) {
            var safe = result.putObject("run");
            for (String field :
                    List.of(
                            "id",
                            "sessionId",
                            "input",
                            "status",
                            "citations",
                            "result",
                            "createdAt",
                            "lastSequence"))
                if (selected.has(field)) safe.set(field, selected.get(field));
            ChannelFiles.project(selected, safe);
        }
        return result;
    }
}
