package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.validation.RequestFields;

import java.time.Instant;
import java.util.*;

/**
 * Read-through projection only: identities, ordering and outcomes come from official Service
 * events.
 */
public final class LegacyExecutionProjection {
    final Jdbc db;
    final ConfigurationStore configurations;
    final ExecutionLinks execution;
    final DebugRunAssociations associations;

    public LegacyExecutionProjection(
            Jdbc db, ConfigurationStore configurations, ExecutionLinks execution) {
        this.db = db;
        this.configurations = configurations;
        this.execution = execution;
        this.associations = new DebugRunAssociations(db);
    }

    public ArrayNode list(Accounts.Actor a, String agentId, String selectedSession)
            throws Exception {
        var result = ConfigurationStore.JSON.createArrayNode();
        if (selectedSession != null) {
            var link = execution.session(a.principal(), RequestFields.uuid(selectedSession));
            if (!link.path("agentId").asText().equals(agentId))
                throw fail(404, "SESSION_NOT_FOUND");
            return sessionRuns(a, selectedSession);
        }
        var sessions =
                db.read(
                        c ->
                                rows(
                                        c,
                                        "SELECT session_id FROM studio_agent_session_view WHERE"
                                            + " tenant_id=? AND workspace_id=? AND user_id=? AND"
                                            + " agent_id=? AND official_session_id IS NOT NULL"
                                            + " ORDER BY created_at DESC LIMIT 10",
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId(),
                                        agentId));
        for (var session : sessions) result.addAll(sessionRuns(a, text(session, "session_id")));
        return result;
    }

    public ArrayNode sessionRuns(Accounts.Actor a, String sessionId) throws Exception {
        var link = execution.session(a.principal(), sessionId);
        var configuration =
                configurations.get(
                        a.principal(),
                        link.path("agentId").asText(),
                        link.path("configurationRevision").asLong());
        var raw = execution.runtimeEvents(a.principal(), sessionId, "0");
        associations.observe(a, link, raw);
        return runs(link, configuration, raw);
    }

    public JsonNode locate(Accounts.Actor actor, String sessionId, String runId, String attemptId)
            throws Exception {
        if (runId != null) RequestFields.uuid(runId);
        if (attemptId != null) RequestFields.uuid(attemptId);
        JsonNode indexed = null;
        if (sessionId == null) {
            indexed =
                    associations.lookup(
                            actor,
                            runId != null ? "run" : "attempt",
                            runId != null ? runId : attemptId);
            sessionId = indexed.path("sessionId").asText();
        }
        RequestFields.uuid(sessionId);
        var link = execution.session(actor.principal(), sessionId);
        var configuration =
                configurations.get(
                        actor.principal(),
                        link.path("agentId").asText(),
                        link.path("configurationRevision").asLong());
        var raw = execution.runtimeEvents(actor.principal(), sessionId, "0");
        if (indexed != null) DebugRunAssociations.corroborate(indexed, raw);
        JsonNode found = null;
        for (var run : runs(link, configuration, raw))
            if ((runId == null || run.path("id").asText().equals(runId))
                    && (attemptId == null || run.path("attemptId").asText().equals(attemptId))) {
                if (found != null) throw fail(409, "RUN_LOCATOR_AMBIGUOUS");
                found = run;
            }
        if (found == null) throw fail(404, "RUN_NOT_FOUND");
        associations.observe(actor, link, raw);
        return found;
    }

    public JsonNode run(Accounts.Actor a, String sessionId, String runId) throws Exception {
        for (var run : sessionRuns(a, sessionId))
            if (run.path("id").asText().equals(runId)) return run;
        throw fail(404, "RUN_NOT_FOUND");
    }

    public Object events(Accounts.Actor a, String sessionId, String runId, String after)
            throws Exception {
        if (!after.matches("[0-9]{1,18}")) throw fail(400, "INVALID_CURSOR");
        var link = execution.session(a.principal(), sessionId);
        var raw = execution.runtimeEvents(a.principal(), sessionId, "0");
        var selected = forRun(raw, runId);
        if (selected.isEmpty()) throw fail(404, "RUN_NOT_FOUND");
        var configuration =
                configurations.get(
                        a.principal(),
                        link.path("agentId").asText(),
                        link.path("configurationRevision").asLong());
        var output = ConfigurationStore.JSON.createArrayNode();
        for (var event : selected)
            if (event.path("seq").asLong() > Long.parseLong(after)) {
                var projected = event(link, runId, event, configuration.at("/definition/execution"));
                if (projected != null) output.add(projected);
            }
        var response = ConfigurationStore.JSON.createObjectNode();
        response.set("items", output);
        long cursor = 0;
        for (var item : raw) cursor = Math.max(cursor, sequence(item));
        if (Long.parseLong(after) > cursor) throw fail(400, "INVALID_CURSOR");
        response.put("nextCursor", Long.toString(cursor));
        associations.observe(a, link, raw);
        for (var view : runs(link, configuration, raw))
            if (view.path("id").asText().equals(runId)) {
                response.set("run", view);
                break;
            }
        return response;
    }

    private static boolean fileEvent(JsonNode link, JsonNode payload) {
        String isolation = payload.path("isolation").textValue();
        String control = link.path("officialSessionId").textValue();
        String runtime = link.path("officialRuntimeSessionId").textValue();
        for (var mode : SessionMode.values())
            if (mode.scoped() && mode.matchesIsolation(isolation) && mode.matches(control, runtime))
                return true;
        return false;
    }

    public static ArrayNode runs(JsonNode link, JsonNode configuration, JsonNode raw) {
        var out = ConfigurationStore.JSON.createArrayNode();
        var timeline = ordered(raw);
        for (var event : timeline) {
            if (!type(event).equals("session.run_started")) continue;
            String id = event.path("payload").path("run_id").asText();
            if (id.isBlank()) continue;
            var events = forRun(raw, id);
            String status = "running",
                    answer = null,
                    errorCode = null,
                    safeMessage = null,
                    endedAt = null;
            JsonNode generatedFiles = null;
            var confirmations = new ToolConfirmations(link, event);
            long last = event.path("seq").asLong();
            for (var item : events) {
                last = Math.max(last, item.path("seq").asLong());
                var payload = item.path("payload");
                confirmations.observe(item);
                if (!root(item)) continue;
                switch (type(item)) {
                    case "agent.message" -> {
                        if (payload.path("generatedFiles").isArray() && fileEvent(link, payload))
                            generatedFiles = payload.get("generatedFiles");
                        if (payload.path("text").isTextual())
                            answer = payload.path("text").asText();
                    }
                    case "session.error" -> {
                        status = "failed";
                        errorCode =
                                payload.path("error")
                                        .path("code")
                                        .asText("OFFICIAL_EXECUTION_FAILED");
                        safeMessage = payload.path("error").path("message").asText("官方执行服务返回错误");
                    }
                    case "session.status_idle" -> {
                        if (!Set.of("failed", "cancelled", "timed_out").contains(status))
                            status = "succeeded";
                    }
                    case "session.interrupted" -> {
                        if (payload.path("status").asText().equals("interrupted"))
                            status = "cancelled";
                        else if (payload.path("status").asText().equals("interrupt_requested")
                                && !Set.of("succeeded", "failed", "cancelled").contains(status))
                            status = "cancel_requested";
                    }
                    case "session.requires_action", "session.status_requires_action" ->
                    {
                        if (status.equals("running"))
                            status = ToolConfirmations.isConfirmation(item)
                                    ? "waiting_tool_confirmation" : "waiting_input";
                    }
                    case "session.status_terminated" -> {
                        if (!Set.of("failed", "cancelled", "timed_out").contains(status)) {
                            status = "unknown";
                            safeMessage = "官方会话已终止，尚未采集到本次执行的明确结果";
                        }
                    }
                    default -> {}
                }
                if (Set.of(
                                        "session.error",
                                        "session.status_idle",
                                        "session.interrupted",
                                        "session.status_terminated")
                                .contains(type(item))
                        && Set.of("succeeded", "failed", "cancelled", "unknown").contains(status))
                    endedAt = occurred(item);
            }
            var message = findInput(timeline, event);
            String input = message == null ? null : inputText(message.event());
            var run =
                    out.addObject()
                            .put("id", id)
                            .put("sessionId", link.path("id").asText())
                            .put(
                                    "applicationVersionId",
                                    configuration
                                            .at("/definition/presentation/versionId")
                                            .asText(configuration.path("id").asText()))
                            .put("status", status)
                            .put("input", input == null ? "" : input)
                            .put("lastSequence", Long.toString(last))
                            .put("startSequence", event.path("seq").asText())
                            .put("createdAt", Objects.toString(time(event), ""))
                            .put("engine", link.path("engine").asText());
            confirmations.project(run, configuration);
            if (message != null && message.identified()) {
                run.put("inputEventSeq", Long.toString(sequence(message.event())));
                copyText(message.event(), run, "inputEventId", "id");
                var inputPayload = message.event().path("payload");
                if (inputPayload.path("attachments").isArray() && fileEvent(link, inputPayload))
                    run.set("attachments", inputPayload.get("attachments"));
                if (generatedFiles != null) run.set("generatedFiles", generatedFiles);
                KnowledgeTurns.citations(message.event(), answer, run);
            }
            var admission = event.path("payload");
            copyText(admission, run, "attemptId", "attempt_id");
            copyText(admission, run, "turnId", "turn_id");
            copyText(admission, run, "agentTaskId", "agent_task_id");
            if (admission.path("dispatch_generation").isIntegralNumber())
                run.put("dispatchGeneration", admission.path("dispatch_generation").asText());
            var runCapture =
                    run.putObject("capture")
                            .put("attempt", run.has("attemptId") ? "captured" : "not_captured")
                            .put("input", input == null ? "not_captured" : "captured");
            String startedAt = occurred(event);
            runCapture
                    .put("startedAt", startedAt == null ? "not_captured" : "captured")
                    .put("endedAt", endedAt == null ? "not_captured" : "captured");
            if (startedAt != null) run.put("startedAt", startedAt);
            if (endedAt != null) run.put("endedAt", endedAt);
            if (startedAt != null && endedAt != null) {
                long duration =
                        java.time.Duration.between(Instant.parse(startedAt), Instant.parse(endedAt))
                                .toMillis();
                if (duration >= 0) run.put("durationMs", duration);
            }
            if (answer == null) run.putNull("result");
            else run.putObject("result").put("text", answer);
            run.put("errorCode", errorCode).put("safeMessage", safeMessage);
            var presentation =
                    run.putObject("presentation")
                            .put("name", configuration.at("/definition/name").asText());
            if (configuration.at("/definition/presentation").has("icon"))
                presentation.set("icon", configuration.at("/definition/presentation/icon"));
            var members = run.putArray("members");
            for (var m : configuration.at("/definition/members")) {
                var member =
                        members.addObject()
                                .put("key", m.path("key").asText())
                                .put("name", m.path("name").asText());
                var icon =
                        configuration
                                .at("/definition/presentation/members")
                                .path(m.path("key").asText())
                                .path("icon");
                if (!icon.isMissingNode()) member.set("icon", icon);
            }
        }
        return out;
    }

    public static ArrayNode forRun(JsonNode all, String id) {
        var result = ConfigurationStore.JSON.createArrayNode();
        boolean active = false;
        for (var e : ordered(all)) {
            if (type(e).equals("session.run_started")) {
                if (active) break;
                active = e.path("payload").path("run_id").asText().equals(id);
            }
            if (active) {
                String explicit = e.at("/payload/run_id").asText();
                if (explicit.isEmpty() || explicit.equals(id)) result.add(e);
            }
        }
        return result;
    }

    static List<JsonNode> ordered(JsonNode raw) {
        var events = new ArrayList<JsonNode>();
        if (raw.isArray()) raw.forEach(events::add);
        events.sort(Comparator.comparingLong(LegacyExecutionProjection::sequence));
        return events;
    }

    static long sequence(JsonNode event) {
        String s = event.path("seq").asText();
        if (!s.matches("[0-9]{1,18}")) return 0;
        return Long.parseLong(s);
    }

    private record Input(JsonNode event, boolean identified) {}

    /**
     * Return the persisted user event for receipt correlation. Older adjacency-only display
     * fallbacks do not prove which client submitted a turn.
     */
    public static JsonNode inputEvent(JsonNode raw, JsonNode started) {
        return inputEvent(ordered(raw), started);
    }

    static JsonNode inputEvent(List<JsonNode> timeline, JsonNode started) {
        var input = findInput(timeline, started);
        return input != null && input.identified() ? input.event() : null;
    }

    private static Input identified(List<JsonNode> events, JsonNode started, JsonNode message) {
        String id = message.path("id").asText("");
        if (differentSession(message, started)) return null;
        long seq = sequence(message);
        if (seq <= 0) return new Input(message, false);
        int matches = 0;
        for (var event : events) {
            if (sequence(event) == seq || !id.isBlank() && id.equals(event.path("id").asText()))
                matches++;
        }
        if (matches != 1) return null;
        return new Input(message, true);
    }

    private static boolean differentSession(JsonNode a, JsonNode b) {
        return a.hasNonNull("sessionId")
                && b.hasNonNull("sessionId")
                && !a.path("sessionId").equals(b.path("sessionId"));
    }

    private static Input findInput(List<JsonNode> events, JsonNode started) {
        String run = started.at("/payload/run_id").asText(),
                turn = started.at("/payload/turn_id").asText();
        if (run.isBlank() || !type(started).equals("session.run_started") || !root(started))
            return null;
        int index = events.indexOf(started);
        if (index < 0) return null;
        JsonNode explicit = null;
        int starts = 0, turns = 0;
        for (var e : events) {
            String eventRun = e.at("/payload/run_id").asText();
            String eventTurn = e.at("/payload/turn_id").asText();
            if (type(e).equals("session.run_started")) {
                if (run.equals(eventRun)) starts++;
                if (!turn.isEmpty() && turn.equals(eventTurn)) turns++;
            }
            if (!type(e).equals("user.message") || !root(e)) continue;
            if (!run.equals(eventRun) && (turn.isEmpty() || !turn.equals(eventTurn))) continue;
            if (explicit != null
                    || !eventRun.isEmpty() && !run.equals(eventRun)
                    || !turn.isEmpty() && !eventTurn.isEmpty() && !turn.equals(eventTurn))
                return null;
            explicit = e;
        }
        if (starts != 1) return null;
        if (explicit != null) {
            if (turns > 1 && explicit.at("/payload/run_id").asText().isEmpty()) return null;
            return identified(events, started, explicit);
        }

        // Managed AgentScope 2.0.5 persists onAdmitted(user.message), running, then run_started
        // under the turn lease. Require the entire sequence; never search back across a gap.
        if (index >= 2 && type(events.get(index - 1)).equals("session.status_running")) {
            var message = events.get(index - 2);
            var running = events.get(index - 1);
            long seq = sequence(message);
            if (seq <= 0
                    || sequence(running) != seq + 1
                    || sequence(started) != seq + 2
                    || index + 1 < events.size() && sequence(events.get(index + 1)) == seq + 2
                    || differentSession(running, started)
                    || differentSession(running, message)
                    || !root(running)
                    || !unassigned(running)
                    || !"running".equals(running.at("/payload/status").asText())
                    || !type(message).equals("user.message")
                    || !root(message)
                    || !unassigned(message)) return null;
            return identified(events, started, message);
        }
        // Retain legacy adjacent inputs for display only.
        if (index > 0
                && type(events.get(index - 1)).equals("user.message")
                && root(events.get(index - 1))
                && unassigned(events.get(index - 1))
                && (index < 2 || !type(events.get(index - 2)).equals("session.run_started")))
            return new Input(events.get(index - 1), false);
        if (index + 1 < events.size()
                && type(events.get(index + 1)).equals("user.message")
                && root(events.get(index + 1))
                && unassigned(events.get(index + 1))
                && (index + 2 >= events.size()
                        || !type(events.get(index + 2)).equals("session.status_running")))
            return new Input(events.get(index + 1), false);
        return null;
    }

    private static boolean unassigned(JsonNode e) {
        return e.at("/payload/run_id").asText().isEmpty()
                && e.at("/payload/turn_id").asText().isEmpty();
    }

    private static String inputText(JsonNode event) {
        var p = event.path("payload");
        if (p.path("text").isTextual()) return p.path("text").asText();
        return null;
    }

    static boolean uuid(String value) {
        return value != null
                && value.matches(
                        "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    static void copyText(JsonNode from, ObjectNode to, String target, String... sources) {
        for (String source : sources)
            if (from.path(source).isTextual() && !from.path(source).asText().isBlank()) {
                to.put(target, from.path(source).asText());
                return;
            }
    }

    public static String toolResultType(String state) {
        return switch (state) {
            case "SUCCESS" -> "tool.operation.succeeded";
            case "ERROR" -> "tool.operation.failed";
            default -> "tool.operation.completed";
        };
    }

    public static String type(JsonNode event) {
        return event.path("type").asText(event.path("eventType").asText());
    }

    static boolean root(JsonNode event) {
        return !type(event).equals("agent.child_message")
                && event.path("source").asText("").isBlank()
                && event.at("/payload/source").asText("").isBlank()
                && event.at("/payload/member_instance_id").asText("").isBlank();
    }

    static String timestamp(JsonNode value) {
        try {
            if (value.isIntegralNumber()) return Instant.ofEpochMilli(value.asLong()).toString();
            if (value.isTextual()) return Instant.parse(value.asText()).toString();
        } catch (java.time.DateTimeException ignored) {
        }
        return null;
    }

    static String occurred(JsonNode event) {
        String value = timestamp(event.at("/payload/occurred_at"));
        return value != null ? value : timestamp(event.path("occurred_at"));
    }

    public static String time(JsonNode event) {
        String actual = occurred(event);
        return actual != null ? actual : timestamp(event.path("createdAt"));
    }

    static JsonNode event(JsonNode link, String runId, JsonNode event) {
        return event(link, runId, event, null);
    }

    static JsonNode event(JsonNode link, String runId, JsonNode event, JsonNode policy) {
        String timestamp = time(event);
        if (timestamp == null) return null;
        String rawType = type(event),
                mapped =
                        switch (rawType) {
                            case "session.run_started" -> "run.started";
                            case "session.error" -> "run.failed";
                            case "agent.message", "agent.child_message" -> "agent.output.completed";
                            case "span.agent.start" -> "agent.instance.started";
                            case "span.agent.end" -> "agent.instance.completed";
                            case "agent.tool_use" -> "tool.operation.arguments_ready";
                            case "agent.tool_result" ->
                                    toolResultType(event.path("payload").path("state").asText());
                            case "span.model_request_start" -> "model.call.started";
                            case "span.model_request_end" -> "model.call.completed";
                            default -> rawType;
                        };
        var result =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("schemaVersion", "agent-event/0.1.0")
                        .put("eventId", event.path("id").asText())
                        .put("eventType", mapped)
                        .put("runId", runId)
                        .put("sourceId", link.path("engine").asText())
                        .put("sourceEventId", event.path("id").asText())
                        .put("sourceSeq", event.path("seq").asText())
                        .put("eventSequence", event.path("seq").asText())
                        .put("occurredAt", timestamp)
                        .put("completeness", "partial");
        var payload =
                event.path("payload").isObject()
                        ? (ObjectNode) event.path("payload").deepCopy()
                        : ConfigurationStore.JSON.createObjectNode();
        // No upstream payload can manufacture a workbench progress field.
        payload.remove("studioProgress");
        if (ToolConfirmations.isConfirmation(event)) {
            // Upstream previews may contain user-supplied data even when credentials are masked.
            var ticket = (ObjectNode) ToolConfirmations.details(event).deepCopy();
            ticket.retain("kind", "approvalId", "toolUseId", "toolName", "expiresAt", "requestedAt",
                    "inputSha256", "allow", "status", "decisionVersion");
            if (payload.has("stopReason")) {
                payload.retain("status");
                payload.set("stopReason", ticket);
            } else payload = ticket;
            ObjectNode safe = event.deepCopy();
            safe.set("payload", payload.deepCopy());
            event = safe;
        }
        var framework = payload.deepCopy();
        PlanProgress.project(policy, event, payload);
        copyText(framework, payload, "memberKey", "member_key", "memberKey");
        copyText(framework, payload, "memberInstanceId", "member_instance_id", "memberInstanceId");
        copyText(framework, payload, "attemptId", "attempt_id", "attemptId");
        copyText(framework, payload, "turnId", "turn_id", "turnId");
        copyText(
                framework,
                payload,
                "callId",
                "call_id",
                "callId",
                "toolCallId",
                "tool_call_id",
                "tool_use_id");
        copyText(framework, payload, "parentCallId", "parent_call_id", "parentCallId");
        copyText(framework, payload, "parentSessionId", "parent_session_id", "parentSessionId");
        copyText(framework, framework, "tool_call_id", "tool_call_id", "toolCallId", "tool_use_id");
        copyText(framework, framework, "tool_call_name", "tool_call_name", "toolName", "name");
        String instance = payload.path("memberInstanceId").asText();
        if (uuid(instance)) result.put("instanceId", instance);
        String span =
                framework
                        .path("span_id")
                        .asText(framework.path("spanId").asText(payload.path("callId").asText()));
        if (uuid(span)) result.put("spanId", span);
        String parent =
                framework
                        .path("parent_span_id")
                        .asText(
                                framework
                                        .path("parentSpanId")
                                        .asText(payload.path("parentCallId").asText()));
        if (uuid(parent)) result.put("parentSpanId", parent);
        var capture =
                payload.putObject("capture")
                        .put("member", payload.has("memberKey") ? "captured" : "not_captured")
                        .put("attempt", payload.has("attemptId") ? "captured" : "not_captured")
                        .put(
                                "call",
                                payload.has("callId") || result.has("spanId")
                                        ? "captured"
                                        : "not_captured")
                        .put(
                                "parent",
                                payload.has("parentCallId") || result.has("parentSpanId")
                                        ? "captured"
                                        : "not_captured");
        capture.put("timing", occurred(event) == null ? "recorded_only" : "captured");
        if (rawType.equals("agent.tool_use")) capture.put("executionStart", "not_captured");
        payload.set("frameworkEvent", framework);
        payload.set("officialEvent", event);
        payload.put("officialSessionId", link.path("officialSessionId").asText());
        if (Set.of("agent.message", "agent.child_message").contains(rawType)
                && payload.path("text").isTextual())
            payload.put("output", payload.path("text").asText());
        result.set("payload", payload);
        return result;
    }
}
