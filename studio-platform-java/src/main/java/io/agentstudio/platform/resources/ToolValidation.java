package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.agentstudio.platform.persistence.ConfigurationSecrets;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** A shared, bounded JSON Schema subset for the model, the editor and both dispatch paths. */
public final class ToolValidation {
    private ToolValidation() {}

    /** Explicit denials for Harness. The same names are reserved across all three engines. */
    public static final List<String> PLATFORM_TOOLS =
            List.of(
                    ("team listTasks listClaimableTasks createTask assignTask claimTask unclaimTask"
                         + " completeTask failTask sendMessage broadcastMessage listMessages"
                         + " listMembers spawnMember shutdownMember submitPlan approvePlan"
                         + " rejectPlan completeTeam agent_spawn agent_send agent_list"
                         + " agent_generate sessions_spawn sessions_send sessions_list"
                         + " sessions_history sessions_pending_completions task_output task_cancel"
                         + " task_list wait_async_results plan_enter plan_write plan_exit"
                         + " skill_manage propose_skill")
                            .split(" "));

    static final Set<String> KINDS = Set.of("http", "java", "python", "node");
    private static final Set<String> RESERVED = Set.of(
            "bash", "read", "write", "edit", "grep", "find", "ls", "powershell",
            "load_skill_through_path", "team_state_get", "team_state_put");
    static final List<String> CONFIG = List.of(
            "name", "kind", "functionName", "description", "inputSchema", "method", "url",
            "contentType", "fileField", "source");
    private static final Set<String> SCHEMA_FIELDS = Set.of(
            "type", "title", "description", "properties", "required", "additionalProperties", "items", "enum",
            "default", "minimum", "maximum", "minLength", "maxLength", "minItems", "maxItems");
    private static final Set<String> TYPES = Set.of(
            "object", "array", "string", "number", "integer", "boolean", "null");

    public static boolean validFunctionName(String fn) {
        return fn != null && fn.matches("[A-Za-z_][A-Za-z0-9_]{0,63}") && !RESERVED.contains(fn)
                && !PLATFORM_TOOLS.contains(fn) && !fn.startsWith("studio_") && !fn.startsWith("agent_");
    }

    static ObjectNode configuration(JsonNode input) {
        String kind = input.path("kind").asText("");
        if (!input.isObject() || !KINDS.contains(kind)) throw fail(400, "INVALID_TOOL_CONFIGURATION");
        var fields = new HashSet<>(List.of("name", "kind", "functionName", "description", "inputSchema"));
        if (kind.equals("http")) {
            fields.addAll(List.of("method", "url"));
            if (input.has("contentType")) fields.add("contentType");
            if (input.has("fileField")) fields.add("fileField");
        } else fields.add("source");
        if (fields.size() != input.size()) throw fail(400, "INVALID_TOOL_CONFIGURATION");
        for (String field : fields) {
            if (field.equals("inputSchema") || field.equals("fileField")) continue;
            if (!input.path(field).isTextual() || input.get(field).textValue().isBlank()
                    || input.get(field).textValue().indexOf(0) >= 0)
                throw fail(400, "INVALID_TOOL_CONFIGURATION");
        }
        var config = (ObjectNode) input.deepCopy();
        String fn = config.get("functionName").asText().strip();
        if (!validFunctionName(fn)) throw fail(400, "INVALID_TOOL_FUNCTION_NAME");
        config.put("functionName", fn)
                .put("name", config.get("name").asText().strip())
                .put("description", config.get("description").asText().strip());
        if (config.get("name").asText().length() > 80 || config.get("description").asText().length() > 1000)
            throw fail(400, "INVALID_TOOL_CONFIGURATION");
        if (config.path("source").asText("").getBytes(StandardCharsets.UTF_8).length > 16384)
            throw fail(413, "TOOL_SOURCE_TOO_LARGE");
        var schema = config.path("inputSchema");
        ConfigurationSecrets.check(schema);
        require("object".equals(schema.path("type").textValue()) && bytes(schema) <= 16384);
        schema(schema, 0);
        if (kind.equals("http")) {
            ToolConnections.validate(config);
            var parameters = parameters(config);
            if (parameters != schema) {
                ConfigurationSecrets.check(parameters);
                require(bytes(parameters) <= 16384);
                schema(parameters, 0);
            }
        } else CodeToolRunner.validate(config);
        return config;
    }

    /** Only scalar path arguments and current-turn attachment names enter the model schema. */
    static JsonNode parameters(JsonNode config) {
        return parameters(config, true);
    }

    private static JsonNode parameters(JsonNode config, boolean withFiles) {
        var schema = config.get("inputSchema");
        if (!config.has("url")) return schema;
        var path = ToolConnections.pathFields(config.get("url").asText());
        boolean upload = withFiles && config.has("fileField");
        if (!upload && path.isEmpty()) return schema;
        ObjectNode parameters = schema.deepCopy();
        var properties = parameters.withObject("/properties");
        var required = parameters.withArray("required");
        var requiredNames = new HashSet<String>();
        required.forEach(element -> requiredNames.add(element.textValue()));
        for (var key : path) {
            if (properties.has(key)) {
                require(Set.of("string","integer","number","boolean").contains(properties.get(key).path("type").asText()));
            } else {
                properties.putObject(key).put("type", "string").put("minLength", 1).put("description", "URL 路径参数");
            }
            if (requiredNames.add(key)) required.add(key);
        }
        if (!upload) return parameters;
        String field = config.get("fileField").textValue();
        if (properties.has(field)) throw fail(400, "INVALID_TOOL_FILE_FIELD");
        properties.putObject(field).put("type", "array").put("minItems", 1).put("maxItems", 8)
                .put("description", "本轮用户明确要求上传的附件文件名列表，按原名填写，不传路径或链接。")
                .putObject("items").put("type", "string");
        required.add(field);
        return parameters;
    }

    private static int bytes(JsonNode value) {
        return value.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    private static void require(boolean condition) {
        if (!condition) throw fail(400, "INVALID_TOOL_SCHEMA");
    }

    private static void schema(JsonNode value, int depth) {
        require(depth <= 12 && value.isObject() && TYPES.contains(value.path("type").asText("")));
        value.fieldNames().forEachRemaining(k -> require(SCHEMA_FIELDS.contains(k)));
        for (String k : List.of("description", "title"))
            if (value.has(k)) require(value.get(k).isTextual());
        for (String k : List.of("minimum", "maximum"))
            if (value.has(k)) require(value.get(k).isNumber());
        for (String k : List.of("minLength", "maxLength", "minItems", "maxItems"))
            if (value.has(k)) require(value.get(k).isIntegralNumber() && value.get(k).canConvertToInt()
                    && value.get(k).intValue() >= 0);
        if (value.has("enum")) require(value.get("enum").isArray() && !value.get("enum").isEmpty());
        if (value.has("additionalProperties")) require(value.get("additionalProperties").isBoolean());
        if (value.has("items")) schema(value.get("items"), depth + 1);
        var props = value.path("properties");
        if (!props.isMissingNode()) {
            require(props.isObject() && props.size() <= 100);
            props.fields().forEachRemaining(e -> {
                require(e.getKey().matches("[A-Za-z_][A-Za-z0-9_-]{0,63}"));
                schema(e.getValue(), depth + 1);
            });
        }
        if (value.has("required")) {
            require(value.get("required").isArray());
            var names = new HashSet<String>();
            for (var field : value.get("required"))
                require(field.isTextual() && props.has(field.textValue()) && names.add(field.textValue()));
        }
    }

    static void arguments(JsonNode config, JsonNode arguments) {
        validateArguments(parameters(config, false), arguments);
    }

    static void validateArguments(JsonNode schema, JsonNode arguments) {
        if (!arguments.isObject() || bytes(arguments) > 16384) throw fail(400, "INVALID_TOOL_ARGUMENTS");
        ConfigurationSecrets.check(arguments);
        boolean valid;
        try {
            valid = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(schema).validate(arguments).isEmpty();
        } catch (RuntimeException invalid) {
            throw fail(400, "INVALID_TOOL_SCHEMA");
        }
        if (!valid) throw fail(400, "INVALID_TOOL_ARGUMENTS");
    }

    static JsonNode result(JsonNode output) {
        if (output == null || output.isMissingNode()) throw fail(422, "TOOL_OUTPUT_INVALID");
        if (bytes(output) > 32768) throw fail(413, "TOOL_RESULT_TOO_LARGE");
        return McpWorkspaceValidator.redact(output);
    }
}
