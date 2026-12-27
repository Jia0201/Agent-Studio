package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.config.EvaluationConfiguration;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.ConfigurationStore.Revision;

import java.util.Set;
import java.util.concurrent.TimeUnit;

/** A single turn against a verified release. Raw evidence stays inside the evaluation channel. */
record EvaluationTarget(JsonNode run, JsonNode events, long elapsedMillis) {
    @FunctionalInterface
    interface Admission {
        void record(String runId, long beforeSequence) throws Exception;
    }

    static void requireGateway(ExecutionLinks execution, boolean isolated) {
        if (execution == null || !execution.scopedGatewayConfigured() || !execution.pushesTurns()
                || isolated && !execution.isolatedSessions())
            throw fail(503, "EVALUATION_RUNTIME_UNAVAILABLE");
    }

    static EvaluationTarget execute(ExecutionLinks execution, Accounts.Actor actor, Revision revision,
            String input, String key, EvaluationConfiguration evaluation, Admission admission) throws Exception {
        return execute(execution, actor, revision, input, key, key, evaluation, admission);
    }

    static EvaluationTarget execute(ExecutionLinks execution, Accounts.Actor actor, Revision revision,
            String input, String sessionKey, String key, EvaluationConfiguration evaluation, Admission admission)
            throws Exception {
        requireGateway(execution, false);
        var principal = actor.memberPrincipal();
        if (revision == null || !principal.equals(revision.owner())) throw fail(404, "TEST_APPLICATION_VERSION_NOT_FOUND");
        var session = execution.lookupPublished(principal, sessionKey);
        if (session == null) session = execution.openPublished(revision, sessionKey);
        var link = session.link();
        long start = System.nanoTime();
        var receipt = session.sendPublished(revision, key, input, null);
        long deadline = start + TimeUnit.MILLISECONDS.toNanos(evaluation.targetTimeoutMs());
        String runId = receipt.path("runId").textValue();
        long after = receipt.at("/studio/beforeSequence").asLong(-1);
        if (runId == null || runId.isBlank() || after < 0 || receipt.path("inputEventSeq").asLong(-1) - 1 != after
                || !key.equals(receipt.at("/studio/requestKey").textValue()))
            throw fail(409, "EVALUATION_RESULT_UNKNOWN");

        // Follow the originally acknowledged turn. The gateway handles read-only resubscription.
        var events = JSON.createArrayNode();
        int remaining = evaluation.maxResponseBytes();
        try (var stream = session.followTurn(runId, after)) {
            admission.record(runId, after);
            var version = revision.saved();
            for (JsonNode event; (event = stream.next(deadline)) != null; ) {
                verifyEvent(link, version, receipt, event);
                remaining -= JSON.writeValueAsBytes(event).length;
                if (remaining < 0) throw fail(409, "EVALUATION_RESULT_UNKNOWN");
                var type = LegacyExecutionProjection.type(event);
                if ("agent.output.delta".equals(type)) {
                    stream.retainDelta(event);
                    continue;
                }
                events.add(event);
                if (!END_EVENTS.contains(type)) continue;
                var run = acknowledgedTarget(link, version, receipt, key, events);
                if ("running".equals(run.path("status").asText())
                        || "cancel_requested".equals(run.path("status").asText())) continue;
                if ("unknown".equals(run.path("status").asText())) break;
                if (!input.equals(run.path("input").textValue())) throw fail(409, "EVALUATION_RESULT_UNKNOWN");
                session.observe(events, stream);
                return new EvaluationTarget(run, events, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            }
        } catch (Failure failure) {
            if (!"STREAM_UNAVAILABLE".equals(failure.getMessage())) throw failure;
            var unknown = fail(409, "EVALUATION_RESULT_UNKNOWN");
            unknown.initCause(failure);
            throw unknown;
        }
        throw fail(409, "EVALUATION_RESULT_UNKNOWN");
    }

    private static final Set<String> END_EVENTS = Set.of("session.status_idle", "session.status_terminated",
            "session.error", "session.interrupted", "session.requires_action", "session.status_requires_action");

    static boolean isToolCall(JsonNode event) {
        String type = LegacyExecutionProjection.type(event);
        return "tool.call".equals(type) || "agent.tool_use".equals(type);
    }

    /** Return no evidence for ambiguous names. Neither evaluation path may copy the raw payload. */
    static String toolName(JsonNode event) {
        var payload = event.path("payload");
        var current = payload.get("toolName");
        var legacy = payload.get("name");
        if (current != null && legacy != null && !current.equals(legacy)) return null;
        var field = current != null ? current : legacy;
        if (field == null || !field.isTextual()) return null;
        String name = field.textValue();
        return name.isBlank() || name.codePointCount(0, name.length()) > 256 ? null : name;
    }

    // Verify the full stream, including deltas that are not used as the final answer.
    static void verifyEvent(JsonNode link, JsonNode version, JsonNode receipt, JsonNode event) {
        var runId = receipt.path("runId");
        if (conflicts(event, "sessionId", link.path("officialRuntimeSessionId"))
                || conflicts(event, "runId", runId) || conflicts(event, "run_id", runId)
                || conflicts(event.path("payload"), "run_id", runId)
                || conflicts(event.path("payload"), "application_version_id",
                        version.at("/definition/presentation/versionId")))
            throw fail(409, "EVALUATION_RESULT_UNKNOWN");
    }

    static JsonNode acknowledgedTarget(JsonNode link, JsonNode version, JsonNode receipt, String key, JsonNode events) {
        // Older releases have no presentation. Their release and hash were checked before admission.
        String projectedVersion = version.at("/definition/presentation/versionId").asText(version.path("id").asText());
        var runs = LegacyExecutionProjection.runs(link, version, events);
        var run = AgentApplicationsApi.acknowledgedRun(runs, receipt, key, link.path("id").asText(), projectedVersion);
        if (runs.size() != 1 || run == null || !run.path("id").equals(receipt.path("runId")))
            throw fail(409, "EVALUATION_RESULT_UNKNOWN");
        return run;
    }

    private static boolean conflicts(JsonNode event, String field, JsonNode expected) {
        return event.has(field) && !expected.equals(event.get(field));
    }
}
