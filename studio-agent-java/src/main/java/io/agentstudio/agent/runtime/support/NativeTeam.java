package io.agentstudio.agent.runtime.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolDefinition;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Immutable SDK declarations for one frozen revision. No credentials or member tool grants. */
public record NativeTeam(List<Member> members, List<ToolDefinition> tools, boolean plan, int steps) {
    public record Member(String key, String name, String description) {}
    public static final NativeTeam NONE = new NativeTeam(List.of(), List.of(), false, 0);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static NativeTeam of(RuntimeKind kind, Map<String, RuntimeAgentSpec> targets, boolean plan, int steps) {
        if (targets.isEmpty() && !plan) return NONE;
        var members = new ArrayList<Member>();
        var tools = new ArrayList<ToolDefinition>();
        targets.forEach((key, spec) -> {
            // ADK requires an identifier. Keep the exact stable key on the internal binding.
            String name = kind == RuntimeKind.GOOGLE_ADK ? "member_" + members.size() : key;
            String role = spec.rawDefinition().path("role").asText("").strip();
            if (role.length() > 80) throw new IllegalArgumentException("Invalid member role");
            String description = spec.displayName() + " (" + key + ")" + (role.isEmpty() ? "" : " — " + role);
            members.add(new Member(key, name, description));
            if (kind == RuntimeKind.GOOGLE_ADK)
                tools.add(new ToolDefinition(name, description + ". Give this specialist a self-contained request.",
                        schema("request")));
        });
        if (!targets.isEmpty() && kind != RuntimeKind.GOOGLE_ADK) {
            var schema = schema("agent_id", "task");
            schema.withObject("/properties/agent_id").set("enum", JSON.valueToTree(targets.keySet()));
            tools.add(new ToolDefinition(kind == RuntimeKind.PI ? "subagent" : "agent_spawn",
                    "Delegate a self-contained task to one specialist. Include the relevant context. "
                            + String.join(", ", members.stream().map(Member::description).toList()), schema));
            if (kind == RuntimeKind.AGENTSCOPE) {
                tools.add(new ToolDefinition("agent_send",
                        "Continue a previous member task. Use the exact agent_key returned by agent_spawn, and a follow-up message.",
                        schema("agent_key", "message")));
            }
        }
        if (plan && kind != RuntimeKind.GOOGLE_ADK) {
            ObjectNode item = schema("content", "status");
            item.withObject("/properties/status").putArray("enum").add("pending").add("in_progress").add("completed");
            var schema = schema("todos");
            schema.withObject("/properties").putObject("todos").put("type", "array")
                    .put("minItems", 1).put("maxItems", steps).set("items", item);
            tools.add(new ToolDefinition(kind == RuntimeKind.PI ? "update_plan" : "todo_write",
                    "Maintain the complete task plan. At most one item may be in progress.", schema));
        }
        return new NativeTeam(List.copyOf(members), List.copyOf(tools), plan, steps);
    }

    private static ObjectNode schema(String... fields) {
        var schema = JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
        var properties = schema.putObject("properties");
        var required = schema.putArray("required");
        for (var field : fields) {
            properties.putObject(field).put("type", "string").put("minLength", 1);
            required.add(field);
        }
        return schema;
    }

    public boolean owns(String name) {
        return tools.stream().anyMatch(t -> t.name().equals(name));
    }

    /** Only SDK tools installed for this agent are allowed to open a member scope. */
    public Member target(String name, JsonNode args) {
        if (!owns(name) || !args.isObject()) throw new SecurityException();
        if (name.equals("agent_send")) {
            String key = args.path("agent_key").textValue();
            String message = args.path("message").textValue();
            if (args.size() != 2 || key == null || !key.matches("agent:[A-Za-z][A-Za-z0-9_-]{0,63}:[a-f0-9]{12}")
                    || message == null || message.isBlank() || message.length() > 131072) throw new SecurityException();
            // The Harness must resolve this exact handle from its private spawn registry before the
            // member callback can redeem the grant. A member ID alone is insufficient for a send.
            return members.stream().filter(m -> key.startsWith("agent:" + m.key() + ":"))
                    .findFirst().orElseThrow(SecurityException::new);
        }
        boolean named = name.startsWith("member_");
        if (!named && !name.equals("agent_spawn") && !name.equals("subagent")) {
            var tasks = args.path("todos");
            if (args.size() != 1 || !tasks.isArray() || tasks.isEmpty() || tasks.size() > steps)
                throw new SecurityException();
            int active = 0;
            for (var task : tasks) {
                if (task.size() != 2 || !task.path("content").isTextual() || task.get("content").asText().isBlank()
                        || !List.of("pending", "in_progress", "completed").contains(task.path("status").asText()))
                    throw new SecurityException();
                if ("in_progress".equals(task.path("status").asText()) && ++active > 1) throw new SecurityException();
            }
            return null;
        }
        var task = args.path(named ? "request" : "task");
        if (args.size() != (named ? 1 : 2) || !task.isTextual() || task.textValue().isBlank()
                || task.textValue().length() > 131072) throw new SecurityException();
        return members.stream().filter(m -> named ? name.equals(m.name()) : m.key().equals(args.path("agent_id").textValue()))
                .findFirst().orElseThrow(SecurityException::new);
    }
}
