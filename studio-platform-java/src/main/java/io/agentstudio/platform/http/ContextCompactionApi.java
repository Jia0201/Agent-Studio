package io.agentstudio.platform.http;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.transport.HttpApi;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

/** Workspace settings, behind WorkbenchApi's session and CSRF checks. */
public record ContextCompactionApi(ExecutionLinks execution, Jdbc db) {
    private static final String SCHEMA = "context-compaction-hook.v1.schema.json";
    private static final ContractValidator UPDATE = new ContractValidator(SCHEMA, "update");
    private static final ContractValidator RESULT = new ContractValidator(SCHEMA, "result");

    public HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor) throws Exception {
        if (!"/api/settings/hooks/context-compaction".equals(exchange.getRequestURI().getPath()))
            return null;
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (!actor.platformAdmin()) throw fail(403, "PLATFORM_ADMIN_REQUIRED");
        var owner = actor.memberPrincipal();
        if (exchange.getRequestURI().getRawQuery() != null) throw fail(400, "HOOK_CONFIG_INVALID");
        JsonNode update = switch (exchange.getRequestMethod()) {
            case "GET" -> {
                if (exchange.getRequestBody().read() != -1) throw fail(400, "HOOK_CONFIG_INVALID");
                yield null;
            }
            case "PUT" -> readUpdate(exchange);
            default -> throw fail(405, "METHOD_NOT_ALLOWED");
        };
        if (execution == null) throw fail(503, "HOOK_RUNTIME_UNAVAILABLE");
        JsonNode result = execution.contextCompaction(owner, update);
        if (!validResult(result, update)) throw fail(503, "HOOK_RUNTIME_UNAVAILABLE");
        if (update != null) {
            // The gateway has already committed. Never replay an uncertain write to repair audit.
            try {
                db.tx(c -> {
                    String state = result.get("enabled").booleanValue() ? "enabled" : "disabled";
                    Jdbc.audit(c, actor, "hook.context_compaction." + state, result.get("revision").asText());
                    return null;
                });
            } catch (Exception unavailable) {
                throw fail(503, "HOOK_STORAGE_UNAVAILABLE");
            }
        }
        return HttpApi.ok(result);
    }

    private static JsonNode readUpdate(HttpExchange exchange) throws Exception {
        JsonNode body;
        try {
            body = HttpApi.body(exchange, 1024);
        } catch (Failure invalid) {
            if (invalid.status != 400) throw invalid;
            throw fail(400, "HOOK_CONFIG_INVALID");
        }
        if (!body.path("revision").isIntegralNumber() || !UPDATE.valid(body))
            throw fail(400, "HOOK_CONFIG_INVALID");
        return body;
    }

    private static boolean validResult(JsonNode result, JsonNode update) {
        // The contract rejects extra fields, including any prompts or summaries, at every level.
        if (!RESULT.valid(result) || !result.get("revision").isIntegralNumber()) return false;
        if (update != null && (!result.get("enabled").equals(update.get("enabled"))
                || result.get("revision").longValue() != update.get("revision").longValue() + 1))
            return false;
        try {
            for (var record : result.get("records")) {
                OffsetDateTime.parse(record.get("triggeredAt").textValue());
                if (!record.get("finishedAt").isNull())
                    OffsetDateTime.parse(record.get("finishedAt").textValue());
            }
            return true;
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }
}
