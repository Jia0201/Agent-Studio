package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.commons.logging.JdbcTiming.TurnPhase;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.validation.RequestFields;
import io.agentstudio.platform.validation.RuntimePolicy;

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

    boolean executionGateway() {
        return execution != null && execution.executionGateway();
    }

    private void access(Accounts.Actor actor, String applicationId) throws Exception {
        RequestFields.uuid(applicationId);
        resources.db.read(
                c -> {
                    // A published channel only needs ownership here, not the latest draft contents.
                    var context =
                            one(
                                    c,
                                    "SELECT member_scope.tenant_id,app.agent_id FROM ("
                                            + Accounts.CONTEXT + " AND u.id=? AND s.id=?) member_scope"
                                            + " LEFT JOIN studio_agent_app_view app"
                                            + " ON app.tenant_id=member_scope.tenant_id"
                                            + " AND app.workspace_id=member_scope.space_id"
                                            + " AND app.created_by=member_scope.user_id AND app.agent_id=?",
                                    actor.userId(),
                                    actor.spaceId(),
                                    applicationId);
                    if (context == null || !text(context, "tenant_id").equals(actor.tenantId()))
                        throw fail(403, "WORKSPACE_FORBIDDEN");
                    if (!applicationId.equals(text(context, "agent_id"))) throw fail(404, "AGENT_NOT_FOUND");
                    return null;
                });
        if (execution == null || publications == null) throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
    }

    /** Current release pointer, without executing the Agent or resolving secrets. */
    JsonNode current(Accounts.Actor actor, String applicationId) throws Exception {
        access(actor, applicationId);
        return currentAfterAccess(actor, applicationId);
    }

    private JsonNode currentAfterAccess(Accounts.Actor actor, String applicationId) throws Exception {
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
                    result.put("engine", releaseEngine(release));
                    return result;
                });
    }

    static String releaseEngine(Map<String, Object> release) throws Exception {
        var receipt = ConfigurationStore.JSON.readTree(text(release, "load_receipt_json"));
        return receipt == null ? null : receipt.path("engine").textValue();
    }

    // The same Pi runtime name can select different engines across deployment modes.
    // Preserve pre-existing AgentScope releases whose receipts have no engine field.
    static void requirePublishedEngine(ExecutionLinks execution, JsonNode fixed, String engine) {
        var definition = fixed.path("definition");
        if (RuntimePolicy.agentScope(definition) && !RuntimePolicy.gatewayRoles(definition)
                ? engine != null && !ExecutionLinks.isAgentScopeEngine(engine)
                : !execution.matchesCurrentEngine(definition, engine))
            throw fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
    }

    static void requireSessionEngine(JsonNode definition, String publishedEngine, String sessionEngine) {
        if (!ExecutionLinks.matchesEngine(definition, sessionEngine)
                || ((!RuntimePolicy.agentScope(definition) || RuntimePolicy.gatewayRoles(definition))
                        && !sessionEngine.equals(publishedEngine)))
            throw fail(409, "SESSION_ENGINE_MISMATCH");
    }

    private JsonNode ownedPublishedSession(
            Accounts.Actor actor, String applicationId, String sessionId) throws Exception {
        access(actor, applicationId);
        var owner = execution.turnSession(actor.principal(), RequestFields.uuid(sessionId));
        verifyPublishedSession(actor, applicationId, owner);
        return owner.link();
    }

    /** The binding query includes the origin. No separate debug or plaza reads. */
    private ConfigurationStore.Revision verifyPublishedSession(
            Accounts.Actor actor, String applicationId, ExecutionLinks.TurnSession owner) throws Exception {
        var link = owner.link();
        if (!owner.publishedChannel() || !link.path("agentId").asText().equals(applicationId))
            throw fail(404, "SESSION_NOT_FOUND");
        long revision = link.path("configurationRevision").asLong();
        // Read only the engine pin alongside the hash. Avoid expanding the entire registration per poll.
        var published = resources.db.read(c -> one(c, """
                SELECT p.configuration_hash, (SELECT v.value_text FROM studio_value_node v
                    WHERE v.root_id=p.load_receipt_json AND v.parent_id=v.root_id
                      AND v.field_name='engine' AND v.value_type='string') AS release_engine
                FROM studio_agent_release_view p
                WHERE p.tenant_id=? AND p.space_id=? AND p.user_id=? AND p.agent_id=? AND p.configuration_revision=?
                """,
                actor.tenantId(), actor.spaceId(), actor.userId(), applicationId, revision));
        if (published == null) throw fail(409, "SESSION_CONFIGURATION_NOT_PUBLISHED");
        String hash = text(published, "configuration_hash");
        var proof = configurations.byRevision(actor.principal(), applicationId, revision);
        var fixed = proof.saved();
        if (!fixed.path("contentSha256").asText().equals(hash))
            throw fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        requireSessionEngine(fixed.path("definition"), text(published, "release_engine"), link.path("engine").asText());
        return proof;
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

    private ConfigurationStore.Revision currentRevisionAfterAccess(Accounts.Actor actor, String applicationId)
            throws Exception {
        ConfigurationStore.Revision revision;
        try {
            revision = configurations.publishedRevision(actor.principal(), applicationId);
        } catch (ConfigurationStore.Failure missing) {
            if ("AGENT_NOT_PUBLISHED".equals(missing.getMessage())) access(actor, applicationId);
            throw missing;
        }
        var registration = revision.registration();
        requirePublishedEngine(execution, revision.saved(),
                registration == null ? null : registration.path("engine").textValue());
        return revision;
    }

    SessionFiles currentFiles(Accounts.Actor actor, String applicationId, boolean external) throws Exception {
        access(actor, applicationId);
        var fixed = currentRevisionAfterAccess(actor, applicationId).saved();
        if (external && !ConfigurationStore.knowledgeBindings(fixed.path("definition")).isEmpty())
            throw fail(403, "KNOWLEDGE_VERIFIED_MEMBER_REQUIRED");
        return execution.publishedSessionFiles(fixed);
    }

    JsonNode send(Accounts.Actor actor, String applicationId, String sessionId,
            String input, String idempotencyKey, boolean external, ArrayNode files) throws Exception {
        return sendPublished(actor, applicationId, sessionId, input, idempotencyKey, external, files).response();
    }

    private ConfigurationStore.PlazaDeployment currentPlaza(Accounts.Actor actor, String deployment, boolean opening)
            throws Exception {
        var published = configurations.byPlazaDeployment(actor.principal(), RequestFields.uuid(deployment), opening);
        if (execution == null || publications == null) throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
        if (opening) {
            var revision = published.revision();
            var registration = revision.registration();
            requirePublishedEngine(execution, revision.saved(),
                    registration == null ? null : registration.path("engine").textValue());
        }
        return published;
    }

    SessionFiles plazaFiles(Accounts.Actor actor, String deployment) throws Exception {
        var published = currentPlaza(actor, deployment, true);
        return execution.publishedSessionFiles(published.revision().saved());
    }

    JsonNode sendPlaza(Accounts.Actor actor, String sessionId, String input, String idempotencyKey,
            String deployment, ArrayNode files, boolean async) throws Exception {
        return sendPlaza(actor, sessionId, input, idempotencyKey, deployment, files, async, null);
    }

    JsonNode sendPlaza(Accounts.Actor actor, String sessionId, String input, String idempotencyKey,
            String deployment, ArrayNode files, boolean async, String clientKey) throws Exception {
        var published = currentPlaza(actor, deployment, sessionId == null);
        RequestFields.requestKey(idempotencyKey);
        if (input == null || input.isBlank() || input.length() > 32768)
            throw fail(400, "INVALID_MESSAGE");
        var revision = published.revision();
        var saved = revision.saved();
        String agent = saved.get("id").asText();
        execution.checkPublishedAttachments(saved, files);
        var scripts = execution.publishedTurn(actor.principal(), saved);
        JdbcTiming.mark(TurnPhase.VALIDATE);
        if (clientKey != null && execution.deferred(io.agentstudio.platform.execution.WorkbenchDispatch.PREFERENCE)) {
            return execution.startWorkbench(revision, sessionId, published.releaseId(),
                    ConfigurationStore.hash("published:" + agent + ":" + idempotencyKey),
                    ConfigurationStore.hash("published-turn:" + idempotencyKey), clientKey, input, files, scripts);
        }
        var submission = execution.submitWorkbench(revision, sessionId, published.releaseId(),
                ConfigurationStore.hash("published:" + agent + ":" + idempotencyKey),
                ConfigurationStore.hash("published-turn:" + idempotencyKey), input, files, scripts, async);
        JdbcTiming.mark(TurnPhase.ACK);
        return result(actor, submission.sessionId(), saved, submission.receipt(), async);
    }

    // Only a new turn may advance a channel session. An idempotent retry keeps its receipt,
    // and a saved but unpublished role configuration never supplies the active revision.
    private ConfigurationStore.Revision followPublished(Accounts.Actor actor, String app, String sessionId,
            ConfigurationStore.Revision previous,
            String turnKey, boolean external, ArrayNode files) throws Exception {
        var target = resources.db.read(c -> one(c, """
                SELECT r.configuration_revision,r.configuration_hash,r.load_receipt_json
                  FROM studio_agent_deployment_view p
                  JOIN studio_agent_release_view r ON r.tenant_id=p.tenant_id AND r.space_id=p.space_id
                   AND r.user_id=p.user_id AND r.agent_id=p.agent_id AND r.id=p.release_id
                 WHERE p.tenant_id=? AND p.space_id=? AND p.user_id=? AND p.agent_id=?
                   AND r.configuration_revision<>?
                   AND EXISTS (SELECT 1 FROM studio_agent_binding b WHERE b.tenant_id=p.tenant_id
                        AND b.space_id=p.space_id AND b.agent_id=p.agent_id
                        AND b.revision=r.configuration_revision AND b.binding_type IN ('execution_model','decision_model'))
                   AND NOT EXISTS (SELECT 1 FROM studio_agent_delivery_view d WHERE d.tenant_id=p.tenant_id
                        AND d.workspace_id=p.space_id AND d.user_id=p.user_id AND d.session_id=? AND d.request_key=?)
                """, actor.tenantId(), actor.spaceId(), actor.userId(), app, previous.saved().path("revision").asLong(),
                sessionId, turnKey));
        if (target == null) return previous;
        var proof = configurations.byRevision(actor.principal(), app, number(target, "configuration_revision"));
        var fixed = proof.saved();
        if (!RuntimePolicy.gatewayRoles(fixed.path("definition"))
                || !fixed.path("contentSha256").asText().equals(text(target, "configuration_hash")))
            throw fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        if (external && !ConfigurationStore.knowledgeBindings(fixed.path("definition")).isEmpty())
            throw fail(403, "KNOWLEDGE_VERIFIED_MEMBER_REQUIRED");
        String engine = releaseEngine(target);
        requirePublishedEngine(execution, fixed, engine);
        execution.checkPublishedAttachments(fixed, files);
        var link = execution.followPublished(actor.principal(), sessionId, fixed);
        if (!app.equals(link.path("agentId").asText()) || !sessionId.equals(link.path("id").asText())
                || fixed.path("revision").asLong() != link.path("configurationRevision").asLong())
            throw fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        requireSessionEngine(fixed.path("definition"), engine, link.path("engine").asText());
        return proof;
    }

    // Scoped to one request. Only response is serialized.
    record Delivery(JsonNode response, ExecutionLinks.TurnSession owner, JsonNode configuration) {
        PublishedStream open(String run, long after) throws Exception {
            return new PublishedStream(owner.link(), configuration, owner.followTurn(RequestFields.uuid(run), after), owner);
        }
    }

    Delivery sendPublished(Accounts.Actor actor, String applicationId, String sessionId,
            String input, String idempotencyKey, boolean external, ArrayNode files) throws Exception {
        RequestFields.requestKey(idempotencyKey);
        if (input == null || input.isBlank() || input.length() > 32768)
            throw fail(400, "INVALID_MESSAGE");
        RequestFields.uuid(applicationId);
        if (execution == null || publications == null) throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
        boolean continuing = sessionId != null;
        String sessionKey = ConfigurationStore.hash("published:" + applicationId + ":" + idempotencyKey);
        String turnKey = ConfigurationStore.hash("published-turn:" + idempotencyKey);
        var bound = continuing ? execution.turnSession(actor.principal(), RequestFields.uuid(sessionId))
                : execution.lookupPublished(actor.principal(), sessionKey);
        // The first-release query itself joins the active workspace and the application owner.
        if (bound != null) access(actor, applicationId);
        var proof = bound == null ? currentRevisionAfterAccess(actor, applicationId)
                : verifyPublishedSession(actor, applicationId, bound);
        var saved = proof.saved();
        if (external && !ConfigurationStore.knowledgeBindings(saved.path("definition")).isEmpty())
            throw fail(403, "KNOWLEDGE_VERIFIED_MEMBER_REQUIRED");
        if (bound == null) {
            execution.checkPublishedAttachments(saved, files);
            bound = execution.openPublished(proof, sessionKey);
        } else if (continuing) {
            var next = followPublished(actor, applicationId, sessionId, proof, turnKey, external, files);
            if (next != proof) {
                proof = next;
                saved = proof.saved();
                bound = execution.turnSession(actor.principal(), sessionId);
            }
        }
        sessionId = bound.link().path("id").asText();
        var receipt = bound.sendPublished(proof, turnKey, input, files);
        if (!external && executionGateway()) {
            var result = ChannelReplyStream.accepted(sessionId, input, receipt);
            result.put("applicationVersionId", saved.at("/definition/presentation/versionId")
                    .asText(saved.path("id").asText()));
            result.set("receipt", receipt);
            return new Delivery(result, bound, saved);
        }
        var response = result(actor, sessionId, saved, receipt, external && execution.pushesTurns());
        return new Delivery(response, bound, saved);
    }

    private JsonNode result(Accounts.Actor actor, String sessionId, JsonNode saved,
            JsonNode receipt, boolean async) {
        ObjectNode result =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("accepted", true)
                        .put("sessionId", sessionId)
                        .put("applicationVersionId", saved.at("/definition/presentation/versionId")
                                .asText(saved.path("id").asText()))
                        .putNull("run");
        result.set("receipt", receipt);
        if (async) return result;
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
        JdbcTiming.mark(TurnPhase.MATCH);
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

    JsonNode approval(Accounts.Actor actor, String applicationId, String session, String run, JsonNode body)
            throws Exception {
        ownedPublishedSession(actor, applicationId, session);
        return ScriptDecisions.handle(execution, actor.principal(), session, run, body);
    }

    JsonNode cancel(Accounts.Actor actor, String applicationId, String sessionId, String runId)
            throws Exception {
        ownedPublishedSession(actor, applicationId, sessionId);
        projection.run(actor, sessionId, RequestFields.uuid(runId));
        return execution.cancel(actor.principal(), sessionId, runId);
    }

    boolean pushesTurns() { return execution.pushesTurns(); }

    record PublishedStream(JsonNode link, JsonNode configuration, io.agentstudio.platform.execution.TurnStream feed,
            ExecutionLinks.TurnSession owner) implements AutoCloseable {
        PublishedStream(JsonNode link, JsonNode configuration, io.agentstudio.platform.execution.TurnStream feed) {
            this(link, configuration, feed, null);
        }
        @Override public void close() { feed.close(); }
    }

    PublishedStream open(Accounts.Actor actor, String applicationId, String session, String run, long after)
            throws Exception {
        access(actor, applicationId);
        var owner = execution.turnSession(actor.principal(), RequestFields.uuid(session));
        var link = owner.link();
        var configuration = verifyPublishedSession(actor, applicationId, owner).saved();
        return new PublishedStream(link, configuration, owner.followTurn(RequestFields.uuid(run), after), owner);
    }

    ChannelReplyStream mobileStream(Accounts.Actor actor, String application, String session, String run,
            String cursor, ChannelReplyStream.Access access) throws Exception {
        long after = ChannelReplyStream.cursor(run, cursor);
        return new ChannelReplyStream(open(actor, application, session, run, after), run, after, access, null,
                () -> execution.runtimeEvents(actor.principal(), session, "0"));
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
        access(actor, applicationId);
        var owner = execution.turnSession(actor.principal(), RequestFields.uuid(sessionId));
        var link = owner.link();
        var configuration = verifyPublishedSession(actor, applicationId, owner).saved();
        var raw = execution.runtimeEvents(actor.principal(), sessionId, "0");
        return publicPage(link, configuration, raw, after, requestedRun);
    }

    static JsonNode publicPage(JsonNode link, JsonNode configuration, JsonNode raw, String after, String requestedRun) {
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
            ExecutionFailureView.project(selected, safe);
            ScriptDecisions.project(selected, safe);
            ChannelFiles.project(selected, safe);
        }
        return result;
    }
}
