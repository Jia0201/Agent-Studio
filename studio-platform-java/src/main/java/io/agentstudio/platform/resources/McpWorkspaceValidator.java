package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.validation.RequestFields;

import java.io.ByteArrayInputStream;
import java.sql.Connection;
import java.util.*;

/** Validates MCP workspace configurations, JSON schemas, redaction and schema inference. */
final class McpWorkspaceValidator {
    private static final Set<String> SENSITIVE_KEYS =
            Set.of(
                    "authorization",
                    "cookie",
                    "setcookie",
                    "password",
                    "secret",
                    "apikey",
                    "accesstoken",
                    "refreshtoken",
                    "token",
                    "headers",
                    "credentials",
                    "ciphertext");

    private final Resources resources;
    private final ContractValidator configurationContract =
            new ContractValidator("mcp-workspace-configuration.schema.json");

    McpWorkspaceValidator(Resources resources) {
        this.resources = resources;
    }

    void authentication(Connection c, Accounts.Actor actor, JsonNode authentication) throws Exception {
        if (authentication.isMissingNode()) return;
        if (!authentication.isObject()) throw fail(400, "INVALID_MCP_AUTHENTICATION");
        String type = authentication.path("type").asText();
        if (type.equals("none")) {
            fields(authentication, "type");
            return;
        }
        if (!Set.of("bearer", "header").contains(type))
            throw fail(400, "INVALID_MCP_AUTHENTICATION");
        fields(authentication, "type", "headerName", "credentialRef");
        if (type.equals("header")
                && !authentication
                        .path("headerName")
                        .asText()
                        .matches("[A-Za-z][A-Za-z0-9-]{0,79}"))
            throw fail(400, "INVALID_MCP_AUTH_HEADER");
        var reference = authentication.path("credentialRef");
        fields(reference, "id", "revision");
        String credential = RequestFields.uuid(reference.path("id").asText());
        long revision = McpWorkspace.revision(node(Map.of("expectedRevision", reference.path("revision"))));
        var fixed = resources.get(c, actor, "mcp-credential", credential, revision, false);
        var current = resources.get(c, actor, "mcp-credential", credential, null, false);
        if (fixed.path("revoked").asBoolean()
                || current.path("revoked").asBoolean()
                || !fixed.path("enabled").asBoolean(true)
                || !current.path("enabled").asBoolean(true))
            throw fail(409, "MCP_CREDENTIAL_UNAVAILABLE");
    }

    static void pointer(JsonNode value) {
        if (!value.isTextual()
                || value.asText().length() > 512
                || !value.asText().matches("(?:/(?:[^~/]|~[01])*)*"))
            throw fail(400, "INVALID_MCP_JSON_POINTER");
    }

    static void schema(JsonNode value) {
        if (!value.isObject()) throw fail(400, "INVALID_MCP_SCHEMA");
        McpWorkspace.bounded(value, 65536, "MCP_SCHEMA_TOO_LARGE");
        noReferences(value, 0);
        try {
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(
                            new ByteArrayInputStream(
                                    ConfigurationStore.JSON.writeValueAsBytes(value)));
        } catch (Exception e) {
            throw fail(400, "INVALID_MCP_SCHEMA");
        }
    }

    static void noReferences(JsonNode value, int depth) {
        if (depth > 32) throw fail(400, "MCP_SCHEMA_TOO_DEEP");
        if (value.isObject()) {
            var fields = value.fields();
            while (fields.hasNext()) {
                var e = fields.next();
                if (Set.of("$ref", "$dynamicRef", "$recursiveRef", "$id").contains(e.getKey()))
                    throw fail(400, "MCP_SCHEMA_REFERENCE_UNSUPPORTED");
                noReferences(e.getValue(), depth + 1);
            }
        } else if (value.isArray()) {
            for (var item : value) noReferences(item, depth + 1);
        }
    }

    ObjectNode configuration(Connection c, Accounts.Actor actor, JsonNode input) throws Exception {
        if (!input.isObject()) throw fail(400, "INVALID_MCP_CONFIGURATION");
        fields(input, "name", "sourceType", "connection", "authentication", "tools");
        McpWorkspace.bounded(input, 262144, "MCP_CONFIGURATION_TOO_LARGE");
        String name = required(input, "name", 80), source = required(input, "sourceType", 20);
        if (!Set.of("remote_mcp", "http").contains(source)
                || !input.path("tools").isArray()
                || input.path("tools").size() > McpWorkspace.MAX_TOOLS)
            throw fail(400, "INVALID_MCP_CONFIGURATION");
        authentication(c, actor, input.path("authentication"));
        if (source.equals("http") && input.has("connection"))
            throw fail(400, "INVALID_HTTP_CONNECTION");
        if (input.has("connection")) {
            var connection = input.path("connection");
            fields(connection, "url", "transport");
            if (!connection.path("transport").asText().equals("streamable-http"))
                throw fail(400, "INVALID_MCP_TRANSPORT");
            resources.endpoint(required(connection, "url", 2048));
        }
        var names = new HashSet<String>();
        for (var tool : input.path("tools")) {
            String toolName = required(tool, "name", 80);
            if (!toolName.matches("[A-Za-z_][A-Za-z0-9_.-]{0,79}")
                    || !names.add(toolName)
                    || !tool.path("enabled").isBoolean()) throw fail(400, "INVALID_MCP_TOOL");
            if (source.equals("remote_mcp")) {
                fields(tool, "name", "enabled");
                continue;
            }
            validateHttpTool(c, actor, tool);
        }
        var out = (ObjectNode) input.deepCopy();
        out.put("name", name);
        if (!configurationContract.valid(out)) throw fail(400, "INVALID_MCP_CONFIGURATION");
        return out;
    }

    private void validateHttpTool(Connection c, Accounts.Actor actor, JsonNode tool) throws Exception {
        fields(
                tool,
                "name",
                "title",
                "description",
                "enabled",
                "inputSchema",
                "outputSchema",
                "request",
                "mappings",
                "response",
                "authentication");
        for (String field : List.of("title", "description"))
            if (tool.has(field)
                    && (!tool.path(field).isTextual() || tool.path(field).asText().length() > 4000))
                throw fail(400, "INVALID_MCP_TOOL_TEXT");
        if (tool.has("inputSchema")) schema(tool.path("inputSchema"));
        if (tool.hasNonNull("outputSchema")) schema(tool.path("outputSchema"));
        authentication(c, actor, tool.path("authentication"));
        if (tool.has("request")) {
            var request = tool.path("request");
            fields(request, "method", "url", "timeoutMs");
            if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")
                    .contains(request.path("method").asText()))
                throw fail(400, "INVALID_MCP_HTTP_METHOD");
            String url = required(request, "url", 2048);
            resources.endpoint(url.replaceAll("\\{[A-Za-z_][A-Za-z0-9_]*\\}", "placeholder"));
            if (request.has("timeoutMs")
                    && (!request.path("timeoutMs").isIntegralNumber()
                            || request.path("timeoutMs").asLong() < 100
                            || request.path("timeoutMs").asLong() > 30000))
                throw fail(400, "INVALID_MCP_TIMEOUT");
        }
        if (tool.has("mappings")) {
            if (!tool.path("mappings").isArray() || tool.path("mappings").size() > McpWorkspace.MAX_MAPPINGS)
                throw fail(400, "INVALID_MCP_MAPPINGS");
            for (var mapping : tool.path("mappings")) {
                fields(mapping, "from", "in", "target");
                pointer(mapping.path("from"));
                String target = mapping.path("target").asText();
                if (mapping.path("in").asText().equals("body")) pointer(mapping.path("target"));
                else if (!mapping.path("target").isTextual()
                        || !target.matches("[A-Za-z_][A-Za-z0-9_.-]{0,127}"))
                    throw fail(400, "INVALID_MCP_MAPPING_TARGET");
                if (!Set.of("path", "query", "header", "body").contains(mapping.path("in").asText()))
                    throw fail(400, "INVALID_MCP_MAPPING");
            }
        }
        if (tool.has("response")) {
            var response = tool.path("response");
            fields(response, "fields", "success");
            if (response.has("fields")) {
                if (!response.path("fields").isArray()
                        || response.path("fields").size() > McpWorkspace.MAX_MAPPINGS)
                    throw fail(400, "INVALID_MCP_RESPONSE_FIELDS");
                for (var field : response.path("fields")) {
                    fields(field, "name", "from");
                    required(field, "name", 80);
                    pointer(field.path("from"));
                }
            }
            var success = response.path("success");
            fields(success, "statusCodes", "assertions");
            if (!success.path("statusCodes").isArray()
                    || success.path("statusCodes").isEmpty()
                    || success.path("statusCodes").size() > 20
                    || !success.path("assertions").isArray()
                    || success.path("assertions").isEmpty()
                    || success.path("assertions").size() > 20)
                throw fail(400, "INVALID_MCP_SUCCESS");
            for (var code : success.path("statusCodes"))
                if (!code.isIntegralNumber()
                        || !code.canConvertToInt()
                        || code.asInt() < 200
                        || code.asInt() > 299) throw fail(400, "INVALID_MCP_STATUS_CODE");
            for (var assertion : success.path("assertions")) {
                fields(assertion, "from", "operator", "value");
                pointer(assertion.path("from"));
                if (!Set.of("exists", "equals").contains(assertion.path("operator").asText())
                        || assertion.path("operator").asText().equals("equals")
                                && !assertion.has("value"))
                    throw fail(400, "INVALID_MCP_ASSERTION");
            }
        }
    }

    static JsonNode redact(JsonNode value) {
        if (value.isObject()) {
            var out = McpWorkspace.object();
            value.fields()
                    .forEachRemaining(
                            e -> {
                                String k = e.getKey().toLowerCase(Locale.ROOT).replaceAll("[-_]", "");
                                if (!SENSITIVE_KEYS.contains(k)) out.set(e.getKey(), redact(e.getValue()));
                            });
            return out;
        }
        if (value.isArray()) {
            var out = ConfigurationStore.JSON.createArrayNode();
            for (var item : value) out.add(redact(item));
            return out;
        }
        if (value.isTextual()) {
            try {
                var parsed =
                        ConfigurationStore.JSON
                                .reader()
                                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                                .readTree(value.asText());
                if (parsed != null && (parsed.isObject() || parsed.isArray()))
                    return ConfigurationStore.JSON.getNodeFactory().textNode(json(redact(parsed)));
            } catch (Exception notJson) {
                /* Plain text is already credential-scrubbed by the gateway. */
            }
        }
        return value.deepCopy();
    }

    static JsonNode infer(JsonNode data, int depth) {
        if (depth > 20) throw fail(400, "MCP_SAMPLE_TOO_DEEP");
        var schema = McpWorkspace.object();
        if (data == null || data.isNull()) return schema;
        if (data.isObject()) {
            schema.put("type", "object");
            var properties = schema.putObject("properties");
            data.fields().forEachRemaining(e -> properties.set(e.getKey(), infer(e.getValue(), depth + 1)));
        } else if (data.isArray()) {
            schema.put("type", "array");
            if (!data.isEmpty()) {
                var possibilities = new LinkedHashMap<String, JsonNode>();
                for (var item : data) {
                    var candidate = infer(item, depth + 1);
                    possibilities.put(candidate.toString(), candidate);
                }
                schema.set(
                        "items",
                        possibilities.size() == 1
                                ? possibilities.values().iterator().next()
                                : McpWorkspace.object().set("anyOf", node(possibilities.values())));
            }
        } else if (data.isBoolean()) schema.put("type", "boolean");
        else if (data.isIntegralNumber()) schema.put("type", "integer");
        else if (data.isNumber()) schema.put("type", "number");
        else schema.put("type", "string");
        return schema;
    }

    static void exportAuthentication(ObjectNode parent, String path, ArrayNode bindings) {
        var auth = parent.path("authentication");
        if (auth.isObject() && !auth.path("type").asText().equals("none")) {
            var item = bindings.addObject().put("path", path).put("type", auth.path("type").asText());
            if (auth.has("headerName")) item.set("headerName", auth.path("headerName"));
            parent.remove("authentication");
        }
    }
}
