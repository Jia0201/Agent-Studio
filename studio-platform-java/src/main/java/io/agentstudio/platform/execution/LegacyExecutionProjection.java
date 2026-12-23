package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.validation.RequestFields;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Read-through projection only: identities, ordering and outcomes come from official Service
 * events.
 */
public final class LegacyExecutionProjection {
    final Jdbc db;
    final ConfigurationStore configurations;
    final ExecutionLinks execution;
    final DebugRunAssociations associations;
    // Only verification digests, never messages, previews, tool parameters or credentials.
    private final Map<String, LiveMarker> live = Collections.synchronizedMap(new LinkedHashMap<>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, LiveMarker> entry) {
            return size() > 512;
        }
    });
    private record LiveMarker(long cursor, String digest, long observedAt) {}

    public LegacyExecutionProjection(
            Jdbc db, ConfigurationStore configurations, ExecutionLinks execution) {
        this.db = db;
        this.configurations = configurations;
        this.execution = execution;
        this.associations = execution != null && execution.debugRuns != null
                ? execution.debugRuns : new DebugRunAssociations(db);
    }

    public ArrayNode list(Accounts.Actor a, String agentId, String selectedSession)
            throws Exception {
        var result = ConfigurationStore.JSON.createArrayNode();
        if (selectedSession != null) {
            var link = execution.session(a.principal(), RequestFields.uuid(selectedSession));
            if (!link.path("agentId").asText().equals(agentId))
                throw fail(404, "SESSION_NOT_FOUND");
            return sessionRuns(a, link);
        }
        // Legacy evidence pages open the latest session when there is no explicit selection.
        // Browsing other sessions belongs to /sessions, which never reads a transcript.
        var latest =
                db.read(
                        c ->
                                one(
                                        c,
                                        "SELECT session_id FROM studio_agent_session_view s WHERE"
                                            + " tenant_id=? AND workspace_id=? AND user_id=? AND"
                                            + " agent_id=? AND official_session_id IS NOT NULL"
                                            + " AND " + DebugSessionHistory.DEBUG
                                            + " AND " + DebugSessionHistory.VISIBLE
                                            + " ORDER BY created_at DESC, session_id DESC LIMIT 1",
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId(),
                                        agentId));
        return latest == null ? result : sessionRuns(a, text(latest, "session_id"));
    }

    public ArrayNode sessionRuns(Accounts.Actor a, String sessionId) throws Exception {
        return sessionRuns(a, execution.session(a.principal(), sessionId));
    }

    private ArrayNode sessionRuns(Accounts.Actor a, JsonNode link) throws Exception {
        var configuration =
                configurations.get(
                        a.principal(),
                        link.path("agentId").asText(),
                        link.path("configurationRevision").asLong());
        var raw = execution.projectionEvents(a.principal(), link);
        associations.observe(a, link, raw);
        return projectRuns(a, link, configuration, raw, start -> true);
    }

    private record Turn(JsonNode link, JsonNode configuration) {}

    private ArrayNode projectRuns(Accounts.Actor actor, JsonNode link, JsonNode current, JsonNode raw,
            Predicate<JsonNode> include) throws Exception {
        var timeline = ordered(raw);
        var versions = new HashMap<String, JsonNode>();
        var turns = new IdentityHashMap<JsonNode, Turn>();
        for (var start : timeline) {
            if ("session.run_started".equals(type(start)) && include.test(start))
                turns.put(start, turn(actor, link, current, start, versions));
        }
        return execution.decorateNative(actor.principal(), link, runs(timeline, null, turns::get));
    }

    // Only the execution gateway can rebind an idle chat. Never route a request using event metadata.
    private Turn turn(Accounts.Actor actor, JsonNode link, JsonNode current, JsonNode start,
            Map<String, JsonNode> versions) throws Exception {
        var original = new Turn(link, current);
        String session = link.path("officialRuntimeSessionId").textValue();
        var payload = start.path("payload");
        String run = payload.path("run_id").textValue();
        if (!SessionMode.EXECUTION.matches(link.path("officialSessionId").textValue(), session)
                || !SessionMode.EXECUTION.matchesIsolation(payload.path("isolation").textValue())
                || !root(start) || !unambiguousRoot(start) || !uuid(run)
                || !run.equals(start.path("runId").textValue()) || !run.equals(start.path("run_id").textValue())
                || start.has("sessionId") && !session.equals(start.get("sessionId").textValue()))
            return original;
        String engine = payload.path("engine").textValue();
        var runtime = Arrays.stream(ApplicationRuntime.values())
                .filter(r -> r.engine.equals(engine) && r.id.equals(payload.path("runtime").textValue()))
                .findFirst().orElse(null);
        if (runtime == null || runtime == ApplicationRuntime.PI) return original;

        boolean sameEngine = engine.equals(link.path("engine").textValue());
        JsonNode snapshot = sameEngine ? link : ((ObjectNode) link.deepCopy()).put("engine", engine);
        // Old single-version chats lack a version pin. A different engine disproves that fallback.
        if (!payload.has("application_version_id"))
            return sameEngine ? original : new Turn(snapshot, MissingNode.getInstance());

        String version = payload.get("application_version_id").textValue();
        if (!uuid(version)) throw fail(502, "OFFICIAL_EVIDENCE_UNAVAILABLE");
        JsonNode saved = version.equals(current.at("/definition/presentation/versionId").textValue())
                ? current : versions.get(version);
        if (saved == null) {
            try {
                saved = configurations.byVersion(actor.principal(), version).saved();
            } catch (ConfigurationStore.Failure unavailable) {
                if (unavailable.status != 404) throw unavailable;
                throw fail(502, "OFFICIAL_EVIDENCE_UNAVAILABLE");
            }
            versions.put(version, saved);
        }
        if (!link.path("agentId").equals(saved.path("id"))
                || runtime != ApplicationRuntime.from(saved.path("definition"), SessionMode.EXECUTION))
            throw fail(502, "OFFICIAL_EVIDENCE_UNAVAILABLE");
        return new Turn(snapshot, saved);
    }

    public JsonNode locate(Accounts.Actor actor, String sessionId, String runId, String attemptId)
            throws Exception {
        return locate(actor, sessionId, runId, attemptId, null);
    }

    public JsonNode locateTrace(Accounts.Actor actor, String sessionId, String traceId) throws Exception {
        if (!traceId.matches("[a-f0-9]{32}")) throw fail(400, "INVALID_TRACE_ID");
        return locate(actor, sessionId, null, null, traceId);
    }

    // An index entry only locates a session. Always corroborate against this request's
    // authorised runtime snapshot, including when a deep link is opened after a restart.
    private record Target(String sessionId, JsonNode indexed) {
        void verify(JsonNode raw) {
            if (indexed != null) DebugRunAssociations.corroborate(indexed, raw);
        }
    }

    private Target target(Accounts.Actor actor, String sessionId, String runId, String attemptId, String traceId)
            throws Exception {
        if (runId != null) RequestFields.uuid(runId);
        if (attemptId != null) RequestFields.uuid(attemptId);
        JsonNode indexed = null;
        if (sessionId == null) {
            indexed =
                    associations.lookup(
                            actor,
                            traceId != null ? "trace" : runId != null ? "run" : "attempt",
                            traceId != null ? traceId : runId != null ? runId : attemptId);
            sessionId = indexed.path("sessionId").asText();
        }
        return new Target(RequestFields.uuid(sessionId), indexed);
    }

    private JsonNode locate(Accounts.Actor actor, String sessionId, String runId, String attemptId, String traceId)
            throws Exception {
        var target = target(actor, sessionId, runId, attemptId, traceId);
        var link = execution.session(actor.principal(), target.sessionId());
        var configuration =
                configurations.get(
                        actor.principal(),
                        link.path("agentId").asText(),
                        link.path("configurationRevision").asLong());
        var raw = execution.projectionEvents(actor.principal(), link);
        target.verify(raw);
        JsonNode found = null;
        var candidates = projectRuns(actor, link, configuration, raw, start -> {
            String id = start.at("/payload/run_id").asText();
            return (runId == null || runId.equals(id))
                    && (attemptId == null || attemptId.equals(start.at("/payload/attempt_id").textValue()))
                    && (traceId == null || uuid(id) && traceId.equals(
                            OfficialRunExport.traceId(actor.principal(), target.sessionId(), id)));
        });
        for (var run : candidates)
            if ((runId == null || run.path("id").asText().equals(runId))
                    && (attemptId == null || run.path("attemptId").asText().equals(attemptId))
                    && (traceId == null || run.path("traceId").asText().equals(traceId))) {
                if (found != null) throw fail(409, "RUN_LOCATOR_AMBIGUOUS");
                found = run;
            }
        if (found == null) throw fail(404, "RUN_NOT_FOUND");
        associations.observe(actor, link, raw);
        return found;
    }

    public JsonNode run(Accounts.Actor a, String sessionId, String runId) throws Exception {
        return locate(a, sessionId, runId, null);
    }

    public Object events(Accounts.Actor a, String sessionId, String runId, String after)
            throws Exception {
        return events(a, new Target(sessionId, null), runId, null, after, false, false, false);
    }

    /** Only the authenticated workbench route may request a plaza reply preview. */
    public Object workbenchEvents(Accounts.Actor a, String sessionId, String runId, String after)
            throws Exception {
        return workbenchEvents(a, sessionId, runId, null, after);
    }

    public Object workbenchEvents(Accounts.Actor a, String sessionId, String runId, String attemptId, String after)
            throws Exception {
        return workbenchEvents(a, sessionId, runId, attemptId, after, false);
    }

    public Object workbenchEvents(Accounts.Actor a, String sessionId, String runId, String attemptId, String after,
            boolean minimal) throws Exception {
        return workbenchEvents(a, sessionId, runId, attemptId, after, minimal, false);
    }

    public Object workbenchEvents(Accounts.Actor a, String sessionId, String runId, String attemptId, String after,
            boolean minimal, boolean deltas) throws Exception {
        return events(a, target(a, sessionId, runId, attemptId, null), runId, attemptId, after, true, minimal, deltas);
    }

    public Object attemptEvents(Accounts.Actor a, String sessionId, String attemptId, String after)
            throws Exception {
        return events(a, target(a, sessionId, null, attemptId, null), null, attemptId, after, false, false, false);
    }

    private Object events(Accounts.Actor a, Target target, String runId, String attemptId,
            String after, boolean workbench, boolean minimal, boolean allowDeltas)
            throws Exception {
        if (!after.matches("[0-9]{1,18}")) throw fail(400, "INVALID_CURSOR");
        var session = execution.sessionSnapshot(a.principal(), target.sessionId());
        var link = session.link();
        long since = Long.parseLong(after);
        boolean scoped = SessionMode.anyScopedId(link.path("officialRuntimeSessionId").textValue());
        String identity = workbench && runId != null && target.indexed() == null && attemptId == null
                && (scoped || "managed".equals(link.path("runner").textValue()))
                ? ConfigurationStore.hash(ConfigurationStore.JSON.writeValueAsString(
                        List.of(a.principal(), link, Objects.toString(session.origin(), ""), runId))) : null;
        if (minimal && identity != null && since > 1) {
            var marker = live.get(identity);
            if (marker != null && marker.cursor() == since
                    && System.nanoTime() - marker.observedAt() < java.util.concurrent.TimeUnit.MINUTES.toNanos(2)) {
                var tail = execution.liveTail(a.principal(), session, since);
                var result = incremental(link, runId, marker, tail, scoped && allowDeltas);
                if (result != null) {
                    configurations.requireApplication(a.principal(), link.path("agentId").asText());
                    int count = result.path("items").size();
                    if (count > 0) {
                        JsonNode last = tail.events().get(count);
                        live.replace(identity, marker, marker(last));
                    }
                    String text = result.at("/replyPreview/text").asText("");
                    JdbcTiming.recordReplyCounts(text.codePointCount(0, text.length()), count);
                    return result;
                }
                // The log moved, was truncated, or the channel changed. Project fresh evidence.
                live.remove(identity, marker);
            }
        }
        var page = execution.projectionPage(a.principal(), session, workbench);
        var raw = page.events();
        target.verify(raw);
        var timeline = ordered(raw);
        if (runId == null) {
            for (var start : timeline) {
                if (!type(start).equals("session.run_started")
                        || !attemptId.equals(start.at("/payload/attempt_id").textValue())) continue;
                if (runId != null) throw fail(409, "RUN_LOCATOR_AMBIGUOUS");
                runId = start.at("/payload/run_id").asText();
            }
            if (runId == null || runId.isBlank()) throw fail(404, "RUN_NOT_FOUND");
        }
        var selected = forRun(timeline, runId);
        if (selected.isEmpty() || attemptId != null
                && !attemptId.equals(selected.get(0).at("/payload/attempt_id").textValue()))
            throw fail(404, "RUN_NOT_FOUND");
        long cursor = sequence(timeline.get(timeline.size() - 1));
        if (since > cursor) throw fail(400, "INVALID_CURSOR");
        var configuration =
                configurations.get(
                        a.principal(),
                        link.path("agentId").asText(),
                        link.path("configurationRevision").asLong());
        var turn = turn(a, link, configuration, selected.get(0), new HashMap<>());
        var views = runs(timeline, selected, ignored -> turn);
        if (views.size() != 1) throw fail(409, "RUN_LOCATOR_AMBIGUOUS");
        var view = execution.decorateNative(a.principal(), link, views).get(0);
        var output = ConfigurationStore.JSON.createArrayNode();
        int deltas = 0;
        for (var event : selected)
            if (sequence(event) > since) {
                var projected = event(turn.link(), runId, event, turn.configuration().at("/definition/execution"),
                        page.replyAllowed());
                if (projected != null) {
                    output.add(projected);
                    if ("agent.output.delta".equals(projected.path("eventType").textValue())) deltas++;
                }
            }
        var response = ConfigurationStore.JSON.createObjectNode();
        response.set("items", output);
        response.put("nextCursor", Long.toString(cursor));
        response.set("run", view);
        if (minimal && !page.replyAllowed()) response.put("replyAllowed", false);
        if (identity != null && page.replyAllowed() && "running".equals(view.path("status").textValue())) {
            var anchor = timeline.get(timeline.size() - 1);
            if (selected.get(selected.size() - 1).equals(anchor) && (scoped ||
                    "span.model_request_start".equals(type(anchor)) && rootModel(link, runId, anchor))) {
                live.put(identity, marker(anchor));
            }
        }
        if (page.replyAllowed() && "running".equals(view.path("status").textValue())) {
            var preview = replyPreview(link, runId, selected, page.preview());
            if (preview != null) response.set("replyPreview", preview);
        }
        associations.observe(a, link, raw);
        if (workbench && page.replyAllowed()) {
            String text = response.at("/replyPreview/text").asText("");
            JdbcTiming.recordReplyCounts(text.codePointCount(0, text.length()), deltas);
        }
        return response;
    }

    private static LiveMarker marker(JsonNode anchor) throws Exception {
        return new LiveMarker(sequence(anchor), ConfigurationStore.hash(anchor.toString()), System.nanoTime());
    }

    // A verified overlap proves the caller's cursor. Only an uninterrupted series of public
    // text events can advance it without projecting a fresh tool, confirmation or terminal state.
    private static ObjectNode incremental(JsonNode link, String runId, LiveMarker marker,
            ExecutionLinks.RuntimePage tail, boolean allowDeltas) throws Exception {
        if (tail == null || !tail.replyAllowed() || tail.events().isEmpty()) return null;
        var events = tail.events();
        long cursor = marker.cursor();
        var anchor = events.get(0);
        if (sequence(anchor) != cursor || !marker.digest().equals(ConfigurationStore.hash(anchor.toString())))
            return null;
        var result = ConfigurationStore.JSON.createObjectNode()
                .put("sessionId", link.path("id").asText()).put("runId", runId);
        var items = result.putArray("items");
        if (events.size() == 1) {
            var preview = replyPreview(link, runId, events, tail.preview());
            if (preview != null) result.set("replyPreview", preview);
            return result.put("unchanged", true).put("nextCursor", Long.toString(cursor));
        }
        if (!allowDeltas) return null;
        for (int i = 1; i < events.size(); i++) {
            var item = events.get(i);
            if (sequence(item) != ++cursor || !"agent.output.delta".equals(type(item))) return null;
            var projected = event(link, runId, item, null, true);
            if (projected == null) return null;
            items.add(projected);
        }
        return result.put("deltaOnly", true).put("nextCursor", Long.toString(cursor));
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
        var turn = new Turn(link, configuration);
        return runs(ordered(raw), null, ignored -> turn);
    }

    // Keep the full timeline for receipt validation, but don't rebuild the other turns on
    // every poll. Duplicate starts for the selected id must still fail as ambiguous.
    private static ArrayNode runs(List<JsonNode> timeline, ArrayNode selected,
            Function<JsonNode, Turn> turns) {
        var out = ConfigurationStore.JSON.createArrayNode();
        String filter = selected == null ? null : selected.get(0).at("/payload/run_id").asText();
        for (var event : timeline) {
            if (!type(event).equals("session.run_started")) continue;
            String id = event.path("payload").path("run_id").asText();
            if (id.isBlank() || filter != null && !filter.equals(id)) continue;
            var turn = turns.apply(event);
            if (turn == null) continue;
            var link = turn.link();
            var configuration = turn.configuration();
            var events = selected == null ? forRun(timeline, id) : selected;
            String status = "running",
                    answer = null,
                    errorCode = null,
                    safeMessage = null,
                    endedAt = null;
            JsonNode generatedFiles = null;
            boolean hasActions = false;
            var confirmations = new ToolConfirmations(link, event);
            long last = event.path("seq").asLong();
            for (var item : events) {
                last = Math.max(last, item.path("seq").asLong());
                var payload = item.path("payload");
                confirmations.observe(item);
                hasActions |= switch (type(item)) {
                    case "agent.tool_use", "agent.tool_result", "span.tool_execution_start",
                            "span.tool_execution_end", "tool.call", "tool.result", "tool.operation.started",
                            "tool.operation.arguments_ready", "tool.operation.completed", "tool.operation.succeeded",
                            "tool.operation.failed", "tool.operation.unknown", "skill.loaded", "user.tool_confirmation",
                            "session.requires_action", "session.status_requires_action" -> true;
                    default -> false;
                };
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
            run.put("hasActions", hasActions);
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
            if (configuration.isMissingNode()) runCapture.put("applicationVersionId", "not_captured");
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
        return forRun(ordered(all), id);
    }

    private static ArrayNode forRun(List<JsonNode> timeline, String id) {
        var result = ConfigurationStore.JSON.createArrayNode();
        boolean active = false;
        for (var e : timeline) {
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
        if (value != null) return value;
        // Gateway RuntimeEvent carries occurredAt. createdAt alone remains a recording time.
        return timestamp(event.has("occurred_at") ? event.get("occurred_at") : event.path("occurredAt"));
    }

    public static String time(JsonNode event) {
        String actual = occurred(event);
        return actual != null ? actual : timestamp(event.path("createdAt"));
    }

    static JsonNode event(JsonNode link, String runId, JsonNode event) {
        return event(link, runId, event, null);
    }

    static JsonNode event(JsonNode link, String runId, JsonNode event, JsonNode policy) {
        return event(link, runId, event, policy, false);
    }

    private static boolean rootModel(JsonNode link, String runId, JsonNode event) {
        var payload = event.path("payload");
        if (!"managed".equals(link.path("runner").textValue())
                || !ExecutionLinks.isAgentScopeEngine(link.path("engine").textValue())
                || !event.path("sessionId").isTextual() || event.get("sessionId").asText().isBlank()
                || !event.path("sessionId").equals(link.path("officialRuntimeSessionId"))
                || !runId.equals(payload.path("run_id").textValue())
                || !payload.path("reply_id").isTextual() || payload.get("reply_id").asText().isBlank())
            return false;
        return unambiguousRoot(event);
    }

    private static boolean unambiguousRoot(JsonNode event) {
        for (var node : List.of(event, event.path("payload"))) {
            if (node.has("truncated") && !BooleanNode.FALSE.equals(node.get("truncated"))) return false;
            for (String key : List.of("source", "member_key", "memberKey", "member_instance_id",
                    "memberInstanceId", "parent_session_id", "parentSessionId"))
                if (node.has(key)) return false;
        }
        return true;
    }

    // A preview is a snapshot, never a durable item or cursor. Require the matching open
    // model span even when the current poll has no new durable events.
    static JsonNode replyPreview(JsonNode link, String runId, JsonNode selected, JsonNode preview) {
        if (preview == null || !preview.isObject() || preview.size() != 5
                || !runId.equals(preview.path("runId").textValue())
                || !preview.path("sessionId").equals(link.path("officialRuntimeSessionId"))
                || !preview.path("eventId").asText("").matches("evt_[0-9a-f]{32}")
                || !preview.path("text").isTextual() || preview.get("text").asText().isBlank()
                || preview.get("text").asText().length() > 65_536) return null;
        JsonNode open = null;
        for (var item : selected) {
            if (!root(item)) continue;
            switch (type(item)) {
                case "span.model_request_start" -> open = item;
                case "span.model_request_end", "span.agent.end", "agent.message",
                        "agent.tool_use", "agent.tool_result", "session.status_idle",
                        "session.error", "session.interrupted", "session.status_terminated" -> open = null;
                default -> { }
            }
        }
        if (open == null || !rootModel(link, runId, open)
                || !preview.path("replyId").equals(open.at("/payload/reply_id"))) return null;
        return ConfigurationStore.JSON.createObjectNode().put("runId", runId)
                .put("replyId", preview.get("replyId").textValue())
                .put("eventId", preview.get("eventId").textValue())
                .put("text", preview.get("text").textValue());
    }

    // The SDK records text, reasoning and tool arguments together. Promote only the public
    // text preceding the first tool. Terminal text belongs to the durable agent.message.
    private static void projectToolReply(JsonNode link, String runId, JsonNode event, ObjectNode payload) {
        if (!"span.model_request_end".equals(event.path("type").textValue())
                || !rootModel(link, runId, event)) return;
        var response = payload.path("response");
        var blocks = response.path("blocks");
        if (!"sdk-response-deltas".equals(response.path("captureKind").textValue())
                || !BooleanNode.FALSE.equals(response.get("truncated"))
                || response.size() != 3 || !blocks.isArray()) return;
        var text = new StringBuilder();
        boolean tool = false;
        for (var block : blocks) {
            String delta = block.path("delta").textValue();
            if (delta == null || delta.length() > 65_536) return;
            switch (block.path("type").asText()) {
                case "text", "reasoning" -> {
                    if (block.size() != 3 || !block.path("block_id").isTextual()
                            || block.get("block_id").asText().isBlank()) return;
                    if (!tool && "text".equals(block.get("type").textValue())) {
                        if (text.length() + delta.length() > 65_536) return;
                        text.append(delta);
                    }
                }
                case "tool_call" -> {
                    if (block.size() != 4 || !block.path("tool_call_id").isTextual()
                            || block.get("tool_call_id").asText().isBlank()
                            || !block.path("name").isTextual() || block.get("name").asText().isBlank()) return;
                    tool = true;
                }
                default -> { return; }
            }
        }
        if (tool && !text.toString().isBlank()) payload.put("studioReply", text.toString());
    }

    static JsonNode event(JsonNode link, String runId, JsonNode event, JsonNode policy, boolean replyAllowed) {
        String timestamp = time(event);
        if (timestamp == null) return null;
        if ("agent.output.delta".equals(type(event))
                && SessionMode.anyScopedId(link.path("officialRuntimeSessionId").textValue())) {
            var body = event.path("payload");
            if (!replyAllowed || !unambiguousRoot(event) || !runId.equals(event.path("run_id").textValue())
                    || !runId.equals(event.path("runId").textValue())
                    || !runId.equals(body.path("run_id").textValue())
                    || !body.path("reply_id").isTextual() || body.path("reply_id").asText().isBlank()
                    || !body.path("reply_id").equals(event.path("reply_id"))
                    || !body.path("delta").isTextual()) return null;
            // The preview route is allowed to add public text, never arbitrary model evidence.
            ObjectNode safe = event.deepCopy();
            safe.retain("id", "seq", "type", "run_id", "runId", "reply_id", "createdAt", "occurredAt", "payload");
            ((ObjectNode) safe.get("payload")).retain("run_id", "reply_id", "delta");
            event = safe;
        }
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
        // No upstream payload can manufacture a workbench progress or reply field.
        payload.remove("studioProgress");
        if (payload.remove("studioReply") != null || event.has("studioReply")) {
            ObjectNode safe = event.deepCopy();
            safe.remove("studioReply");
            safe.set("payload", payload.deepCopy());
            event = safe;
        }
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
        if (replyAllowed) projectToolReply(link, runId, event, payload);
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
