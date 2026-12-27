package io.agentstudio.platform.http;

import static io.agentstudio.platform.persistence.Jdbc.fail;
import static io.agentstudio.platform.transport.HttpApi.ok;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.applications.AgentApiKeys;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.models.CredentialProbe;
import io.agentstudio.platform.models.ProviderCatalog;
import io.agentstudio.platform.resources.PromptListing;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.ToolWorkspaceApi;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.transport.HttpApi.Result;

import java.util.List;
import java.util.Map;

public record ResourceRoutes(Accounts accounts, Resources resources) {
    public Result handle(
            HttpExchange x, Accounts.Actor a, String path, String[] p, Map<String, String> query)
            throws Exception {
        String method = x.getRequestMethod();
        if (path.equals("/studio/tools") || path.startsWith("/studio/tools/"))
            return new ToolWorkspaceApi(resources).handle(x, a, query);
        if (p.length >= 2 && p[1].equals("agent-api-keys"))
            return apiKeys(x, a, path, p, query);
        if (path.equals("/provider-catalog") && method.equals("GET"))
            return ok(new ProviderCatalog(resources).cards());
        if (p.length == 4 && p[1].equals("provider-catalog") && method.equals("POST")) {
            var catalog = new ProviderCatalog(resources);
            if (p[3].equals("models")) {
                x.getResponseHeaders().set("Cache-Control", "no-store");
                if (!query.isEmpty()) throw fail(400, "INVALID_MODEL_DIRECTORY_REQUEST");
                accounts.rate("provider-models:" + a.userId(), 60);
                return ok(catalog.discover(p[2], HttpApi.body(x, 16384)));
            }
            if (p[3].equals("preview")) return ok(catalog.preview(p[2], HttpApi.body(x)));
            if (p[3].equals("import")) {
                var input = HttpApi.body(x);
                if (input.has("source")) accounts.rate("provider-import:" + a.userId(), 30);
                return new Result(201, catalog.importConnection(a, p[2], input));
            }
        }
        if (path.equals("/deployments")) {
            if (method.equals("POST"))
                return new Result(201, resources.createModel(a, HttpApi.body(x)));
        }
        if (p.length == 3 && p[1].equals("deployments")) {
            if (method.equals("PUT")) return ok(resources.updateModel(a, p[2], HttpApi.body(x)));
            if (method.equals("DELETE")) return ok(resources.deleteModel(a, p[2]));
        }
        if (p.length == 4
                && p[1].equals("deployments")
                && p[3].equals("test")
                && method.equals("POST")) {
            accounts.rate("model-test:" + a.userId(), 10);
            return ok(CredentialProbe.testDeployment(resources, a, p[2]));
        }
        if (p.length == 4
                && p[1].equals("deployments")
                && p[3].equals("parameter-settings")
                && method.equals("GET"))
            return ok(resources.parameterSettings(a, p[2], query.getOrDefault("operation", "chat"),
                    query.get("parameterBase")));
        if (p.length == 4
                && p[1].equals("deployments")
                && p[3].equals("parameter-defaults")
                && method.equals("PUT"))
            return ok(resources.parameterDefaults(a, p[2], HttpApi.body(x)));
        if (path.equals("/agent-resources")) {
            if (method.equals("POST"))
                return new Result(201, resources.agentResource(a, HttpApi.body(x)));
        }
        if (path.equals("/prompt-templates")) {
            if (method.equals("POST"))
                return new Result(201, resources.prompt(a, null, HttpApi.body(x)));
            if (method.equals("GET")) return ok(PromptListing.list(resources, a, query));
        }
        if (p.length >= 3 && p[1].equals("prompt-templates")) {
            if (p.length == 4 && p[3].equals("versions") && method.equals("GET"))
                return ok(resources.versions(a, "prompt", p[2]));
            if (p.length == 3) {
                if (method.equals("GET")) return ok(resources.get(a, "prompt", p[2]));
                if (method.equals("PATCH")) return ok(resources.prompt(a, p[2], HttpApi.body(x)));
                if (method.equals("DELETE")) return ok(resources.delete(a, "prompt", p[2]));
            }
        }

        return null;
    }

    private Result apiKeys(HttpExchange x, Accounts.Actor actor, String path, String[] parts,
            Map<String, String> query) throws Exception {
        x.getResponseHeaders().set("Cache-Control", "private, no-store");
        var keys = new AgentApiKeys(resources);
        String method = x.getRequestMethod();
        if ("GET".equals(method)) {
            if (path.equals("/agent-api-keys")) return ok(keys.list(actor, query));
            if (path.equals("/agent-api-keys/options")) return ok(keys.options(actor, query));
            if (parts.length == 4 && parts[2].equals("requests"))
                return ok(keys.receipt(actor, parts[3], query));
            if (!query.isEmpty()) throw fail(400, "INVALID_QUERY");
            if (parts.length == 3) return ok(keys.get(actor, parts[2]));
            return null;
        }
        if (!query.isEmpty()) throw fail(400, "INVALID_QUERY");
        if ("POST".equals(method) && path.equals("/agent-api-keys")) {
            var response = keys.create(actor, requestKey(x), HttpApi.body(x, 16384));
            return new Result(response.has("secret") ? 201 : 200, response);
        }
        if ("PUT".equals(method) && parts.length == 3)
            return ok(keys.update(actor, parts[2], requestKey(x), HttpApi.body(x, 16384)));
        if ("PUT".equals(method) && parts.length == 4 && parts[3].equals("rate-limit"))
            return ok(keys.updateRate(actor, parts[2], requestKey(x), HttpApi.body(x, 1024)));
        if ("DELETE".equals(method) && parts.length == 4 && parts[3].equals("record"))
            return ok(keys.delete(actor, parts[2]));
        if ("DELETE".equals(method) && parts.length == 3) return ok(keys.revoke(actor, parts[2]));
        return null;
    }

    private static String requestKey(HttpExchange x) {
        var values = x.getRequestHeaders().getOrDefault("Idempotency-Key", List.of());
        if (values.size() != 1) throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        return values.get(0);
    }
}
