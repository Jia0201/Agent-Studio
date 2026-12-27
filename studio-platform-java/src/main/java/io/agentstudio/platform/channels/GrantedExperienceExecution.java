package io.agentstudio.platform.channels;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.commons.logging.JdbcTiming.TurnPhase;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.execution.OfficialRunExport;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.ExperienceSessionDirectory.First;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.validation.RequestFields;

import java.util.*;

/**
 * Internal bridge for server-authorized, immutable experience grants. No resource-management
 * rights.
 */
public final class GrantedExperienceExecution {
    record Grant(
            WorkspacePrincipal owner,
            String applicationId,
            long revision,
            String contentSha256,
            String publicationId,
            String engine,
            WorkspacePrincipal previewConsumer) {
        Grant(WorkspacePrincipal owner, String applicationId, long revision, String contentSha256,
                String publicationId, String engine) {
            this(owner, applicationId, revision, contentSha256, publicationId, engine, null);
        }

        WorkspacePrincipal knowledgeMember(WorkspacePrincipal consumer) {
            return consumer.equals(previewConsumer) ? owner : null;
        }
    }

    private final ConfigurationStore configurations;
    private final ExecutionLinks execution;

    public GrantedExperienceExecution(ConfigurationStore configurations, ExecutionLinks execution) {
        this.configurations = configurations;
        this.execution = execution;
    }

    private void runtime() {
        if (execution == null || !execution.executionGateway())
            throw failure(503, "AGENT_RUNTIME_UNAVAILABLE");
    }

    private ConfigurationStore.Revision configuration(Grant grant, WorkspacePrincipal consumer) throws Exception {
        if (execution == null) throw failure(503, "AGENT_RUNTIME_UNAVAILABLE");
        if (grant == null
                || grant.owner() == null
                || consumer == null
                || !grant.owner().tenantId().equals(consumer.tenantId())
                || !grant.owner().workspaceId().equals(consumer.workspaceId())
                || grant.owner().userId().equals(consumer.userId()))
            throw failure(403, "GRANTED_RUNTIME_SCOPE_INVALID");
        RequestFields.uuid(consumer.userId());
        RequestFields.uuid(grant.applicationId());
        RequestFields.uuid(grant.publicationId());
        if (grant.revision() < 1
                || grant.contentSha256() == null
                || !grant.contentSha256().matches("[a-f0-9]{64}"))
            throw failure(409, "INVALID_PUBLICATION_GRANT");
        var revision = consumer.equals(grant.previewConsumer())
                ? configurations.byPreviewRevision(grant.owner(), grant.applicationId(), grant.revision())
                : configurations.byRevision(grant.owner(), grant.applicationId(), grant.revision());
        var saved = revision.saved();
        if (!ConfigurationStore.knowledgeBindings(saved.path("definition")).isEmpty()) {
            if (grant.knowledgeMember(consumer) == null)
                throw failure(403, "KNOWLEDGE_VERIFIED_MEMBER_REQUIRED");
            if (configurations.knowledge() == null) throw failure(503, "KNOWLEDGE_UNAVAILABLE");
        }
        if (!saved.path("contentSha256").asText().equals(grant.contentSha256()))
            throw failure(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        return revision;
    }

    private ExecutionLinks.GrantedSession existing(Grant grant, WorkspacePrincipal consumer, String id)
            throws Exception {
        return prepare(grant, consumer, RequestFields.experienceSession(id), null, null);
    }

    ExecutionLinks.GrantedSession prepare(Grant grant, WorkspacePrincipal consumer, String sessionId,
            String key, ArrayNode files) throws Exception {
        if (sessionId == null) runtime();
        var revision = configuration(grant, consumer);
        var fixed = revision.saved();
        String sessionKey = null;
        if (sessionId == null) {
            RequestFields.requestKey(key);
            PublishedExecution.requirePublishedEngine(execution, fixed, grant.engine());
            execution.checkPublishedAttachments(fixed, files);
            sessionKey = ConfigurationStore.hash("granted-session:" + grant.publicationId()
                    + ":" + grant.applicationId() + ":" + key);
        }
        var session = execution.grantedSession(revision, consumer, sessionId, sessionKey, null);
        PublishedExecution.requireSessionEngine(fixed.path("definition"), grant.engine(),
                session.link().path("engine").asText());
        return session;
    }

    ExecutionLinks.GrantedSession experience(Grant grant, WorkspacePrincipal consumer, String sessionId,
            First first, Map<String, Object> policy, ArrayNode files) throws Exception {
        runtime();
        if (!grant.contentSha256().equals(policy.get("fixed_digest")))
            throw failure(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        if (Jdbc.yes(policy, "member_only")
                && grant.knowledgeMember(consumer) == null)
            throw failure(403, "KNOWLEDGE_VERIFIED_MEMBER_REQUIRED");
        var revision = configurations.experienceRevision(grant.owner(), grant.applicationId(), grant.revision(),
                grant.contentSha256(), ExecutionLinks.experienceRuntime(grant.engine()), policy);
        execution.checkPublishedAttachments(revision.saved(), files);
        JdbcTiming.mark(TurnPhase.VALIDATE);
        var session = execution.grantedSession(revision, consumer, sessionId, null, first);
        JdbcTiming.mark(sessionId == null ? TurnPhase.CREATE : TurnPhase.RESUME);
        PublishedExecution.requireSessionEngine(revision.saved().path("definition"), grant.engine(),
                session.link().path("engine").asText());
        return session;
    }

    JsonNode createSession(Grant grant, WorkspacePrincipal consumer, String key) throws Exception {
        return createSession(grant, consumer, key, null);
    }

    JsonNode createSession(Grant grant, WorkspacePrincipal consumer, String key, ArrayNode files)
            throws Exception {
        return prepare(grant, consumer, null, key, files).link();
    }

    /**
     * Management-only caller must independently authorize access; never expose this from a consumer
     * route.
     */
    JsonNode evidence(Grant grant, WorkspacePrincipal consumer, String sessionId) throws Exception {
        var session = existing(grant, consumer, sessionId);
        var result = ConfigurationStore.JSON.createObjectNode();
        result.set("session", session.link());
        result.set("configuration", session.configuration());
        result.set("officialEvents", execution.events(consumer, sessionId, "0"));
        result.set("runtimeEvents", session.events("0"));
        return result;
    }

    JsonNode send(
            Grant grant, WorkspacePrincipal consumer, String sessionId, String input, String key)
            throws Exception {
        return send(grant, consumer, sessionId, input, key, null);
    }

    ArrayNode files(JsonNode input) throws Exception {
        runtime();
        return ChannelFiles.input(execution, input);
    }

    SessionFiles sessionFiles() {
        return execution == null ? null : execution.sessionFiles();
    }

    SessionFiles currentFiles(Grant grant, WorkspacePrincipal consumer) throws Exception {
        runtime();
        var fixed = configuration(grant, consumer).saved();
        PublishedExecution.requirePublishedEngine(execution, fixed, grant.engine());
        return execution.publishedSessionFiles(fixed);
    }

    JsonNode send(Grant grant, WorkspacePrincipal consumer, String sessionId,
            String input, String key, ArrayNode files) throws Exception {
        return send(grant, consumer, sessionId, input, key, files, false);
    }

    JsonNode send(Grant grant, WorkspacePrincipal consumer, String sessionId, String input, String key,
                  ArrayNode files, boolean authenticated) throws Exception {
        RequestFields.requestKey(key);
        if (input == null || input.isBlank() || input.length() > 32768)
            throw failure(400, "INVALID_MESSAGE");
        return send(prepare(grant, consumer, sessionId, key, files), input, key, files,
                grant.knowledgeMember(consumer), authenticated);
    }

    JsonNode send(ExecutionLinks.GrantedSession session, String input, String key, ArrayNode files,
            WorkspacePrincipal verifiedMember, boolean authenticated) throws Exception {
        runtime();
        var receipt = session.send(ConfigurationStore.hash("granted-turn:" + key), input, files,
                verifiedMember, authenticated);
        return ChannelReplyStream.accepted(session.id(), input, receipt);
    }

    JsonNode session(Grant grant, WorkspacePrincipal consumer, String sessionId) throws Exception {
        // Download authorization reads the pinned local binding without provisioning a session.
        var link = existing(grant, consumer, sessionId).link();
        return ConfigurationStore.JSON
                .createObjectNode()
                .put("id", sessionId)
                .put("sessionId", sessionId)
                .put("applicationId", grant.applicationId())
                .put("configurationRevision", Long.toString(grant.revision()))
                .put("createdAt", link.path("createdAt").asText());
    }

    private ArrayNode projectedRuns(Grant grant, WorkspacePrincipal consumer, String sessionId)
            throws Exception {
        var session = existing(grant, consumer, sessionId);
        return LegacyExecutionProjection.runs(
                session.link(), session.configuration(), rootEvents(session.events("0")));
    }

    List<JsonNode> runs(Grant grant, WorkspacePrincipal consumer, String sessionId)
            throws Exception {
        var result = new ArrayList<JsonNode>();
        for (var run : projectedRuns(grant, consumer, sessionId)) result.add(safeRun(run));
        return List.copyOf(result);
    }

    /**
     * Management preview route only, after authorizing the owner's preview identity and binding.
     */
    JsonNode managementRuns(Grant grant, WorkspacePrincipal consumer, String sessionId)
            throws Exception {
        var runs = projectedRuns(grant, consumer, sessionId);
        for (var run : runs) OfficialRunExport.attachTraceId(consumer, (ObjectNode) run);
        return runs;
    }

    JsonNode run(Grant grant, WorkspacePrincipal consumer, String sessionId, String runId)
            throws Exception {
        RequestFields.uuid(runId);
        for (var run : runs(grant, consumer, sessionId))
            if (run.path("id").asText().equals(runId)) return run;
        throw failure(404, "RUN_NOT_FOUND");
    }

    JsonNode approval(Grant grant, WorkspacePrincipal consumer, String id, String run, JsonNode body) throws Exception {
        existing(grant, consumer, id);
        return ScriptDecisions.handle(execution, consumer, id, run, body);
    }

    JsonNode cancel(Grant grant, WorkspacePrincipal consumer, String sessionId, String runId)
            throws Exception {
        run(grant, consumer, sessionId, runId);
        execution.cancel(consumer, sessionId, runId);
        return ConfigurationStore.JSON
                .createObjectNode()
                .put("accepted", true)
                .put("sessionId", sessionId)
                .put("runId", runId)
                .put("status", "cancel_requested");
    }

    JsonNode publicEvents(
            Grant grant,
            WorkspacePrincipal consumer,
            String sessionId,
            String after,
            String requestedRun)
            throws Exception {
        if (after == null || !after.matches("[0-9]{1,18}")) throw failure(400, "INVALID_CURSOR");
        if (requestedRun != null) RequestFields.uuid(requestedRun);
        var session = existing(grant, consumer, sessionId);
        var page = PublishedExecution.publicPage(session.link(), session.configuration(),
                rootEvents(session.events("0")), after, requestedRun);
        if (page.get("run") instanceof ObjectNode view) view.remove("citations");
        return page;
    }

    ChannelReplyStream stream(Grant grant, WorkspacePrincipal consumer, String sid,
            Map<String, Object> policy, String run, String cursor, ChannelReplyStream.Access access) throws Exception {
        long after = ChannelReplyStream.cursor(run, cursor);
        var session = experience(grant, consumer, sid, null, policy, null);
        var source = new PublishedExecution.PublishedStream(session.link(), session.configuration(),
                session.followTurn(run, after));
        return new ChannelReplyStream(source, run, after, access, session::replyDelta, () -> session.events("0"));
    }

    static boolean isRootOutput(JsonNode event) {
        return event.path("source").asText("").isBlank()
                && event.at("/payload/source").asText("").isBlank()
                && event.at("/payload/member_instance_id").asText("").isBlank();
    }

    private static ArrayNode rootEvents(JsonNode raw) {
        var result = ConfigurationStore.JSON.createArrayNode();
        for (var event : raw)
            if (!LegacyExecutionProjection.type(event).equals("agent.message")
                    || isRootOutput(event)) result.add(event);
        return result;
    }

    static ObjectNode safeRun(JsonNode source) {
        var result = ConfigurationStore.JSON.createObjectNode();
        for (String field :
                List.of(
                        "id",
                        "sessionId",
                        "input",
                        "status",
                        "result",
                        "createdAt",
                        "lastSequence"))
            if (source.has(field)) result.set(field, source.get(field));
        ExecutionFailureView.project(source, result);
        ScriptDecisions.project(source, result);
        ChannelFiles.project(source, result);
        return result;
    }

    private static ConfigurationStore.Failure failure(int status, String code) {
        return new ConfigurationStore.Failure(status, code);
    }
}
