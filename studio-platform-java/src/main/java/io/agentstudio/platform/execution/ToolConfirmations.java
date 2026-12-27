package io.agentstudio.platform.execution;

import static io.agentstudio.platform.execution.LegacyExecutionProjection.*;
import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** Personal AgentScope chat approvals. A managed task requires its own designated CP approver. */
final class ToolConfirmations {
    static final ContractValidator DECISION = new ContractValidator("tool-decision.v1.schema.json");
    private static final ContractValidator PREVIEW =
            new ContractValidator("agent-python-execution.v1.schema.json", "preview");
    private final Map<String, JsonNode> pending = new LinkedHashMap<>();
    private final Set<String> resolved = new HashSet<>();
    private final Set<String> ambiguous = new HashSet<>();
    private final String session;
    private final boolean personal;
    private final boolean isolated;
    private final String runId;
    private boolean closed;

    ToolConfirmations(JsonNode link, JsonNode start) {
        session = link.path("officialRuntimeSessionId").asText("");
        runId = start.at("/payload/run_id").asText("");
        String engine = link.path("engine").asText();
        isolated = io.agentstudio.platform.config.SessionMode.anyScopedId(session)
                && session.equals(link.path("officialSessionId").textValue())
                && Arrays.stream(ApplicationRuntime.values()).anyMatch(r -> r.engine.equals(engine));
        personal = ("agentscope-service-java-2.0.5".equals(engine) || isolated)
                && !start.path("payload").hasNonNull("agent_task_id")
                && session.matches("[a-zA-Z0-9_.:-]{1,160}");
    }

    static JsonNode details(JsonNode event) {
        var payload = event.path("payload");
        return type(event).equals("session.status_requires_action") && payload.has("stopReason")
                ? payload.path("stopReason") : payload;
    }

    static boolean isConfirmation(JsonNode event) {
        return "tool_confirmation".equals(details(event).path("kind").asText());
    }

    void observe(JsonNode event) {
        if (closed) return;
        // On a decision the official payload source identifies the approval channel.
        // Only that event type may carry personal_chat, never a child or a managed task.
        if ("user.tool_confirmation".equals(type(event))) {
            if (!personal || !personalDecision(event)) return;
        } else if (!root(event)) return;
        var data = details(event);
        String id = data.path("approvalId").asText("");
        switch (type(event)) {
            case "session.interrupted", "session.error", "session.status_idle",
                    "session.status_terminated" -> {
                closed = true;
                pending.clear();
            }
            case "session.requires_action", "session.status_requires_action" -> {
                if (!valid(data) || resolved.contains(id)) return;
                JsonNode prior = pending.putIfAbsent(id, data);
                if (prior != null && !prior.equals(data)) ambiguous.add(id);
                for (var other : pending.values()) {
                    if (!id.equals(other.path("approvalId").asText())
                            && other.path("toolUseId").equals(data.path("toolUseId"))) {
                        ambiguous.add(id);
                        ambiguous.add(other.path("approvalId").asText());
                    }
                }
            }
            case "user.tool_confirmation" -> {
                var ticket = pending.get(id);
                if (ticket != null && matches(ticket, data)) {
                    pending.remove(id);
                    resolved.add(id);
                }
            }
            default -> {}
        }
    }

    private boolean valid(JsonNode data) {
        boolean python = script(data.path("toolName").textValue());
        if (python != isolated || python && (runId.isBlank() || !runId.equals(data.path("run_id").textValue())
                || !data.path("inputSha256").asText("").matches("[a-f0-9]{64}"))) return false;
        return personal && "tool_confirmation".equals(data.path("kind").asText())
                && data.path("schemaVersion").isIntegralNumber() && data.path("schemaVersion").asLong() == 1
                && data.path("approvalId").asText("").matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                && session.equals(data.path("sessionId").asText())
                && data.path("toolUseId").isTextual()
                && data.path("toolUseId").asText().matches("[A-Za-z0-9_.:-]{1,256}")
                && data.path("toolName").asText("").matches("[A-Za-z0-9_.:-]{1,256}")
                && data.path("expiresAt").isIntegralNumber() && data.path("expiresAt").canConvertToLong()
                && !data.hasNonNull("agentTaskId") && !data.hasNonNull("attemptId")
                && !data.hasNonNull("dispatchGeneration") && !data.hasNonNull("turnId");
    }

    private static boolean personalDecision(JsonNode event) {
        var payload = event.path("payload");
        return event.path("source").asText("").isBlank()
                && payload.path("member_instance_id").asText("").isBlank()
                && "personal_chat".equals(payload.path("source").asText())
                && payload.path("allow").isBoolean()
                && (payload.path("allow").asBoolean() ? "approved" : "rejected")
                        .equals(payload.path("status").asText());
    }

    private static boolean matches(JsonNode ticket, JsonNode event) {
        if (script(ticket.path("toolName").textValue())) {
            for (String field : List.of("inputSha256", "run_id", "expiresAt"))
                if (!ticket.path(field).equals(event.path(field))) return false;
        }
        for (String field : List.of("approvalId", "sessionId", "toolUseId", "toolName", "kind"))
            if (!ticket.path(field).equals(event.path(field))) return false;
        return event.path("allow").isBoolean();
    }

    boolean ready(String id) {
        return pending.containsKey(id) && !ambiguous.contains(id)
                && pending.get(id).path("expiresAt").asLong() > System.currentTimeMillis();
    }

    void project(ObjectNode run, JsonNode configuration) {
        if (!"waiting_tool_confirmation".equals(run.path("status").asText())) return;
        if (pending.isEmpty()) {
            if (!resolved.isEmpty()) run.put("status", "running");
            return;
        }
        var views = run.putArray("toolConfirmations");
        pending.forEach((id, ticket) -> {
            var view = views.addObject().put("id", id)
                    .put("toolName", ticket.path("toolName").asText())
                    .put("expiresAt", Instant.ofEpochMilli(ticket.path("expiresAt").asLong()).toString())
                    .put("canDecide", ready(id));
            if ("agent_spawn".equals(ticket.path("toolName").asText())) {
                String key = ticket.at("/inputPreview/agent_id").asText("");
                for (var member : configuration.at("/definition/members")) {
                    if (!key.isBlank() && key.equals(member.path("key").asText())
                            && !member.path("name").asText("").isBlank())
                        view.put("targetMemberName", member.path("name").asText());
                }
            }
            String hash = ticket.path("inputSha256").asText("");
            if (hash.matches("[a-f0-9]{64}")) view.put("inputSha256", hash);
        });
    }

    static JsonNode current(JsonNode link, JsonNode raw, String run, String id) {
        var events = forRun(raw, run);
        if (events.isEmpty() || !root(events.get(0))) throw fail(404, "RUN_NOT_FOUND");
        var approvals = new ToolConfirmations(link, events.get(0));
        for (var event : events) approvals.observe(event);
        if (!approvals.ready(id)) throw fail(409, "TOOL_CONFIRMATION_STALE");
        // A subsequent run invalidates any lingering prior prompt, even without an idle event.
        var first = events.get(0);
        for (var event : raw)
            if (type(event).equals("session.run_started") && sequence(event) > sequence(first))
                throw fail(409, "TOOL_CONFIRMATION_STALE");
        return approvals.pending.get(id);
    }

    static boolean script(String tool) {
        return tool != null && Set.of("studio_python", "studio_node", "studio_java", "studio_shell").contains(tool);
    }

    static JsonNode checkedPreview(JsonNode ticket, JsonNode response) throws Exception {
        if (!script(ticket.path("toolName").textValue())
                || !PREVIEW.valid(response)
                || !ticket.path("run_id").equals(response.get("runId"))
                || !ticket.path("approvalId").equals(response.get("approvalId"))
                || !ticket.path("inputSha256").equals(response.get("inputSha256"))
                || ticket.path("expiresAt").asLong() <= System.currentTimeMillis())
            throw fail(409, "PYTHON_PREVIEW_UNAVAILABLE");
        String code = response.get("code").textValue();
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(code)
                || code.getBytes(StandardCharsets.UTF_8).length > 16_384
                || !ConfigurationStore.hash("studio_python".equals(ticket.path("toolName").asText()) ? code
                        : ticket.get("toolName").asText() + "\0" + code)
                        .equals(ticket.get("inputSha256").textValue()))
            throw fail(409, "PYTHON_PREVIEW_UNAVAILABLE");
        return response;
    }

    static JsonNode request(JsonNode ticket, boolean approve) {
        if (script(ticket.path("toolName").textValue())) {
            return JSON.valueToTree(Map.of("events", List.of(Map.of(
                    "type", "user.tool_confirmation", "payload", Map.of(
                            "tool_use_id", ticket.get("toolUseId").asText(), "allow", approve,
                            "approvalId", ticket.get("approvalId").asText(),
                            "run_id", ticket.get("run_id").asText())))));
        }
        return JSON.valueToTree(Map.of("events", List.of(Map.of(
                "type", "user.tool_confirmation",
                "payload", Map.of("tool_use_id", ticket.path("toolUseId").asText(), "allow", approve)))));
    }

    static JsonNode receipt(JsonNode response, JsonNode ticket, boolean approve) {
        if (response == null || !response.isArray() || response.size() != 1
                || !"user.tool_confirmation".equals(type(response.get(0)))
                || !matches(ticket, response.at("/0/payload"))
                || response.at("/0/payload/allow").booleanValue() != approve
                || !personalDecision(response.get(0)))
            throw fail(409, "TOOL_DECISION_RESULT_UNKNOWN");
        return JSON.createObjectNode().put("accepted", true)
                .put("confirmationId", ticket.path("approvalId").asText());
    }
}
