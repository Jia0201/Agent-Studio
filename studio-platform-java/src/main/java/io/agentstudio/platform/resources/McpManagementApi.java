package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.util.*;

/** Owner-scoped MCP management; fixed resource revisions are the only endpoint authority. */
public final class McpManagementApi {
    private final Resources resources;
    private final PlatformMcpManagement management;

    public McpManagementApi(Resources resources, PlatformMcpManagement management) {
        this.resources = resources;
        this.management = management;
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor actor) throws Exception {
        String path = x.getRequestURI().getPath().substring(4);
        if (!path.matches(
                "/agent-resources/[^/]+/revisions/[^/]+/mcp/(discover|test-calls)(/[^/]+)?"))
            return null;
        String[] p = path.split("/");
        String id = RequestFields.uuid(p[2]);
        long revision;
        try {
            if (!p[4].matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
            revision = Long.parseLong(p[4]);
        } catch (Exception e) {
            throw fail(400, "INVALID_RESOURCE_REVISION");
        }
        var resource =
                resources.db.read(
                        c -> resources.get(c, actor, "agent-resource", id, revision, false));
        if (!resource.path("type").asText().equals("mcp"))
            throw fail(404, "MCP_RESOURCE_NOT_FOUND");
        if (management == null) throw fail(503, "MCP_GATEWAY_NOT_CONFIGURED");
        String method = x.getRequestMethod();
        if (!method.equals("GET") && x.getRequestURI().getRawQuery() != null)
            throw fail(400, "INVALID_QUERY");
        if (p.length == 7 && p[6].equals("discover") && method.equals("POST")) {
            fields(HttpApi.body(x));
            return HttpApi.ok(
                    project(
                            management.discover(actor, resource),
                            "catalogHash",
                            "tools",
                            "approvedReadOnlyTools",
                            "policyApproved"));
        }
        if (p.length == 7 && p[6].equals("test-calls") && method.equals("POST")) {
            var input = HttpApi.body(x);
            fields(input, "tool", "arguments", "catalogHash");
            if (!input.path("tool").isTextual()
                    || !input.path("tool").asText().matches("[a-zA-Z_][a-zA-Z0-9_.-]{0,79}")
                    || !input.path("arguments").isObject()
                    || !input.path("catalogHash").isTextual()
                    || !input.path("catalogHash").asText().matches("[a-f0-9]{64}"))
                throw fail(400, "INVALID_MCP_TEST_CALL");
            if (ConfigurationStore.JSON.writeValueAsBytes(input.path("arguments")).length > 32768)
                throw fail(400, "MCP_TEST_ARGUMENTS_TOO_LARGE");
            if (!resource.at("/manifest/allowedTools").isArray()
                    || java.util.stream.StreamSupport.stream(
                                    resource.at("/manifest/allowedTools").spliterator(), false)
                            .noneMatch(t -> t.asText().equals(input.path("tool").asText())))
                throw fail(403, "TOOL_NOT_AUTHORIZED");
            String key = x.getRequestHeaders().getFirst("Idempotency-Key");
            if (key == null || !key.matches("[A-Za-z0-9._:-]{1,120}"))
                throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
            String operation =
                    Passwords.digest(
                            actor.tenantId()
                                    + ":"
                                    + actor.spaceId()
                                    + ":"
                                    + actor.userId()
                                    + ":"
                                    + id
                                    + ":"
                                    + revision
                                    + ":"
                                    + key);
            try {
                return HttpApi.ok(receipt(management.call(actor, resource, operation, input)));
            } catch (ConfigurationStore.Failure failure) {
                if (failure.getMessage().equals("TOOL_RESULT_UNKNOWN"))
                    return new HttpApi.Result(
                            409,
                            Map.of(
                                    "error",
                                    failure.getMessage(),
                                    "operationId",
                                    operation,
                                    "state",
                                    "unknown"));
                throw failure;
            }
        }
        if (p[6].equals("test-calls") && method.equals("GET")) {
            var query = HttpApi.query(x.getRequestURI().getRawQuery());
            if (!Set.of("cursor", "limit").containsAll(query.keySet()))
                throw fail(400, "INVALID_QUERY");
            if (p.length == 8) {
                if (!query.isEmpty() || !p[7].matches("[a-f0-9]{64}"))
                    throw fail(400, "INVALID_OPERATION_ID");
                return HttpApi.ok(receipt(management.audit(actor, resource, p[7], "0", 20)));
            }
            int limit;
            String cursor = query.getOrDefault("cursor", "0");
            try {
                limit = Integer.parseInt(query.getOrDefault("limit", "20"));
                if (limit < 1 || limit > 50 || !cursor.matches("[0-9]{1,15}"))
                    throw new IllegalArgumentException();
            } catch (Exception e) {
                throw fail(400, "INVALID_PAGINATION");
            }
            var response = management.audit(actor, resource, null, cursor, limit);
            var out = ConfigurationStore.JSON.createObjectNode();
            var items = out.putArray("items");
            for (var item : response.path("items")) items.add(receipt(item));
            out.put("nextCursor", response.path("nextCursor").asText());
            return HttpApi.ok(out);
        }
        return new HttpApi.Result(405, Map.of("error", "METHOD_NOT_ALLOWED"));
    }

    private static ObjectNode receipt(JsonNode value) {
        return project(
                value,
                "operationId",
                "tool",
                "catalogHash",
                "state",
                "purpose",
                "startedAt",
                "completedAt",
                "arguments",
                "result");
    }

    private static ObjectNode project(JsonNode value, String... fields) {
        var out = ConfigurationStore.JSON.createObjectNode();
        for (String field : fields) if (value.has(field)) out.set(field, value.get(field));
        return out;
    }
}
