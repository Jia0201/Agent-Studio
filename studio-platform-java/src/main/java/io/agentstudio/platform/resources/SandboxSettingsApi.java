package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.SandboxStatus;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.transport.HttpApi;

/** Read-only projection of the live session boundary and this workspace's script policies. */
public record SandboxSettingsApi(SessionMode configured, ExecutionLinks execution, SkillScripts scripts) {
    public HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor) throws Exception {
        if (!"/api/settings/sandbox".equals(exchange.getRequestURI().getPath())) return null;
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        var owner = authorize(actor, exchange.getRequestMethod(), exchange.getRequestURI().getRawQuery());
        if (exchange.getRequestBody().read() != -1) throw fail(400, "INVALID_REQUEST");
        return HttpApi.ok(settings(owner, execution == null ? null : execution.sandboxStatus()));
    }

    static WorkspacePrincipal authorize(Accounts.Actor actor, String method, String query) {
        if (!actor.platformAdmin()) throw fail(403, "PLATFORM_ADMIN_REQUIRED");
        var owner = actor.memberPrincipal();
        if (!"GET".equals(method)) throw fail(405, "METHOD_NOT_ALLOWED");
        if (query != null) throw fail(400, "INVALID_REQUEST");
        return owner;
    }

    ObjectNode settings(WorkspacePrincipal owner, SandboxStatus status) {
        boolean live = status != null && status.available() && configured.setting.equals(status.mode());
        var result = JSON.createObjectNode().put("configuredMode", configured.setting)
                .put("gatewayMode", status == null || !configured.scoped() ? null : status.mode())
                .put("effectiveMode", live ? configured.setting : null)
                .put("scriptsEnabled", scripts != null);
        if (live) result.put("gatewayScripts", status.scripts());
        else result.putNull("gatewayScripts");
        var rules = result.putArray("policies");
        if (scripts != null) for (var policy : scripts.policies(owner)) {
            rules.addObject().put("name", policy.get("name").textValue())
                    .put("network", policy.at("/network/mode").textValue())
                    .put("timeoutSeconds", policy.get("timeoutSeconds").intValue())
                    .put("maxOutputBytes", policy.get("maxOutputBytes").intValue());
        }
        return result;
    }
}
