package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.fail;
import static io.agentstudio.platform.transport.HttpApi.ok;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.transport.HttpApi.Result;
import io.agentstudio.platform.validation.RequestFields;

import java.util.Map;

/** Authenticated workbench routes. Session and CSRF checks run before dispatch. */
public final class ToolWorkspaceApi {
    private static final String BASE = "/api/studio/tools";
    private final ToolWorkspace tools;

    public ToolWorkspaceApi(Resources resources) {
        this.tools = new ToolWorkspace(resources);
    }

    public Result handle(HttpExchange x, Accounts.Actor actor, Map<String, String> query) throws Exception {
        x.getResponseHeaders().set("Cache-Control", "private, no-store");
        String path = x.getRequestURI().getRawPath();
        if (!path.equals(x.getRequestURI().getPath())) throw fail(400, "INVALID_TOOL_PATH");
        String method = x.getRequestMethod();
        if (BASE.equals(path) && "GET".equals(method)) return ok(tools.list(actor, query));
        if (!query.isEmpty()) throw fail(400, "INVALID_QUERY");
        String key = x.getRequestHeaders().getFirst("Idempotency-Key");
        if (!"GET".equals(method)) RequestFields.requestKey(key);
        if (BASE.equals(path)) {
            if ("POST".equals(method))
                return new Result(201, tools.save(actor, null, null, HttpApi.body(x, 131072), key));
            throw fail(405, "METHOD_NOT_ALLOWED");
        }
        String[] parts = path.substring(BASE.length() + 1).split("/", -1);
        String id = RequestFields.uuid(parts[0]);
        if (parts.length == 1) {
            if ("GET".equals(method)) return ok(tools.detail(actor, id));
            if ("PATCH".equals(method) || "DELETE".equals(method)) {
                String revision = x.getRequestHeaders().getFirst("If-Match");
                if (revision == null) throw fail(428, "IF_MATCH_REQUIRED");
                if (revision.matches("\"[1-9][0-9]{0,18}\""))
                    revision = revision.substring(1, revision.length() - 1);
                if (!revision.matches("[1-9][0-9]{0,18}")) throw fail(400, "INVALID_EXPECTED_REVISION");
                if ("DELETE".equals(method)) return ok(tools.delete(actor, id, RequestFields.revision(revision), key));
                return ok(tools.save(actor, id, RequestFields.revision(revision), HttpApi.body(x, 131072), key));
            }
        }
        if (parts.length == 2 && "POST".equals(method)) {
            return switch (parts[1]) {
                case "test" -> ok(tools.test(actor, id, HttpApi.body(x, SkillWorkspaceFiles.MAX_WIRE), key));
                case "publish" -> ok(tools.publish(actor, id, HttpApi.body(x, 1024), key));
                default -> throw fail(404, "RESOURCE_NOT_FOUND");
            };
        }
        if (parts.length == 3 && "versions".equals(parts[1]) && "GET".equals(method))
            return ok(tools.version(actor, id, RequestFields.uuid(parts[2])));
        throw fail(405, "METHOD_NOT_ALLOWED");
    }
}
