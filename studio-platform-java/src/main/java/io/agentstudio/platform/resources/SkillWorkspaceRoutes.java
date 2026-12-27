package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.DelegatedResources;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.DirectoryPageSize;
import io.agentstudio.platform.validation.RequestFields;

import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/** HTTP route dispatcher for /api/skill-workspaces endpoints. */
final class SkillWorkspaceRoutes {
    private static final Pattern VERSION_PAIR =
            Pattern.compile("\"(0|[1-9][0-9]{0,17}):(0|[1-9][0-9]{0,17})\"");

    private final SkillWorkspaceApi api;

    SkillWorkspaceRoutes(SkillWorkspaceApi api) {
        this.api = api;
    }

    HttpApi.Result directory(HttpExchange x, WorkspaceScope scope) throws Exception {
        var query = HttpApi.query(x.getRequestURI().getRawQuery());
        x.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (!Set.of("page", "pageSize", "search", "type").containsAll(query.keySet()))
            throw fail(400, "INVALID_QUERY");
        try {
            return HttpApi.ok(
                    api.list(
                            scope,
                            Integer.parseInt(query.getOrDefault("page", "1")),
                            Integer.parseInt(query.getOrDefault("pageSize", DirectoryPageSize.DEFAULT_TEXT)),
                            query.getOrDefault("search", ""),
                            query.getOrDefault("type", "all")));
        } catch (NumberFormatException e) {
            throw fail(400, "INVALID_SKILL_LIST_QUERY");
        }
    }

    HttpApi.Result handle(HttpExchange x, Accounts.Actor a) throws Exception {
        String[] p = x.getRequestURI().getPath().split("/");
        if (p.length < 3 || !p[1].equals("api") || !p[2].equals("skill-workspaces")) return null;
        String method = x.getRequestMethod(),
                key = x.getRequestHeaders().getFirst("Idempotency-Key");
        var query = HttpApi.query(x.getRequestURI().getRawQuery());
        x.getResponseHeaders().set("Cache-Control", "private, no-store");

        if (p.length == 3 && method.equals("GET")) return directory(x, WorkspaceScope.member(a));
        if (p.length == 5 && p[3].equals("requests") && method.equals("GET"))
            return HttpApi.ok(api.requestResult(a, p[4], query));
        if (p.length == 5
                && p[4].equals("versions")
                && method.equals("GET")
                && query.equals(Map.of("view", "summary")))
            return HttpApi.ok(
                    DelegatedResources.SKILL.summary(api.resources.db, a, RequestFields.uuid(p[3])));
        if (!query.isEmpty()) throw fail(400, "INVALID_QUERY");
        if (p.length == 3 && method.equals("POST"))
            return new HttpApi.Result(201, api.save(a, null, HttpApi.body(x, 4300000), key));
        if (p.length < 4) throw fail(405, "METHOD_NOT_ALLOWED");
        if (p[3].equals("sandbox-preview")) {
            if (p.length == 5 && p[4].equals("validate") && method.equals("POST"))
                return HttpApi.ok(api.validatePreview(a, HttpApi.body(x, 4300000)));
            if (api.sandbox == null) throw fail(503, "SANDBOX_RUNTIME_NOT_AVAILABLE");
            if (p.length == 5 && method.equals("GET"))
                return HttpApi.ok(api.sandbox.preview.result(a, p[4]));
            if (p.length == 4 && method.equals("POST")) {
                if (x.getRequestHeaders().getOrDefault("Idempotency-Key", List.of()).size() != 1)
                    throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
                return HttpApi.ok(api.sandbox.preview.run(a, key, HttpApi.body(x, 4500000)));
            }
            throw fail(405, "METHOD_NOT_ALLOWED");
        }
        String id = RequestFields.uuid(p[3]);
        if (p.length == 4) {
            if (method.equals("GET")) return HttpApi.ok(api.detail(a, id));
            if (method.equals("PUT")) return HttpApi.ok(api.save(a, id, HttpApi.body(x, 4300000), key));
            if (method.equals("DELETE")) {
                var versions = x.getRequestHeaders().getOrDefault("If-Match", List.of());
                if (versions.isEmpty()) throw fail(428, "IF_MATCH_REQUIRED");
                var match = VERSION_PAIR.matcher(versions.get(0));
                if (versions.size() != 1 || !match.matches()
                        || ("0".equals(match.group(1)) && "0".equals(match.group(2))))
                    throw fail(400, "INVALID_EXPECTED_REVISION");
                if (x.getRequestHeaders().getOrDefault("Idempotency-Key", List.of()).size() != 1)
                    throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
                return HttpApi.ok(api.delete(a, id, Long.parseLong(match.group(1)),
                        Long.parseLong(match.group(2)), key));
            }
        }
        if (p.length == 5 && p[4].equals("export") && method.equals("GET"))
            return HttpApi.ok(api.export(a, id, null));
        if (p.length == 7
                && p[4].equals("versions")
                && p[6].equals("export")
                && method.equals("GET")) {
            if (!p[5].matches("[1-9][0-9]{0,17}")) throw fail(400, "INVALID_REVISION");
            return HttpApi.ok(api.export(a, id, Long.parseLong(p[5])));
        }
        if (p.length == 5 && p[4].equals("versions") && method.equals("GET"))
            return HttpApi.ok(api.history(a, id, null));
        if (p.length == 6 && p[4].equals("versions") && method.equals("GET")) {
            if (!p[5].matches("[1-9][0-9]{0,17}")) throw fail(400, "INVALID_REVISION");
            return HttpApi.ok(api.history(a, id, Long.parseLong(p[5])));
        }
        if (p.length >= 5 && p[4].equals("sandbox-run")) {
            if (api.sandbox == null) throw fail(503, "SANDBOX_RUNTIME_NOT_AVAILABLE");
            if (p.length == 6 && method.equals("GET"))
                return HttpApi.ok(api.sandbox.result(a, id, p[5]));
            if (p.length == 5 && method.equals("POST")) {
                if (x.getRequestHeaders().getOrDefault("Idempotency-Key", List.of()).size() != 1)
                    throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
                return HttpApi.ok(api.sandbox.run(a, id, key, HttpApi.body(x, 131072)));
            }
            throw fail(405, "METHOD_NOT_ALLOWED");
        }
        if (p.length == 5 && method.equals("POST")) {
            var body = HttpApi.body(x, 4500000);
            return switch (p[4]) {
                case "validate" -> HttpApi.ok(api.validate(a, id, body));
                case "format" -> HttpApi.ok(api.format(a, id, body));
                case "publish" -> HttpApi.ok(api.publish(a, id, body, key));
                case "import-preview" -> HttpApi.ok(api.importPreview(a, id, body));
                case "import-apply" -> HttpApi.ok(api.importApply(a, id, body, key));
                case "files" -> HttpApi.ok(api.upload(a, id, body, key));
                default -> throw fail(404, "SKILL_WORKSPACE_ROUTE_NOT_FOUND");
            };
        }
        throw fail(405, "METHOD_NOT_ALLOWED");
    }

    JsonNode list(WorkspaceScope scope, int page, int pageSize, String search, String type)
            throws Exception {
        if (page < 1
                || page > 100000
                || !Set.of(12, 24, 48, 10, 20, 50, DirectoryPageSize.MAX).contains(pageSize)
                || search.length() > 120
                || !Set.of("all", "instruction", "script").contains(type))
            throw fail(400, "INVALID_SKILL_LIST_QUERY");
        String pattern =
                "%"
                        + search.toLowerCase(Locale.ROOT)
                                .replace("!", "!!")
                                .replace("%", "!%")
                                .replace("_", "!_")
                        + "%";
        String filter = SkillWorkspaceApi.ELIGIBLE + " AND LOWER(sk.skill_name) LIKE ? ESCAPE '!'";
        var args = new ArrayList<Object>(List.of(pattern));
        return api.resources.db.read(
                c -> {
                    var result =
                            WorkspaceDirectory.read(
                                    c, scope, WorkspaceDirectory.Directory.SKILLS, filter, args,
                                    "skill_created_at DESC", page, pageSize);
                    return directoryPage(result, page, pageSize);
                });
    }

    JsonNode directoryPage(WorkspaceDirectory.Page result, int page, int pageSize)
            throws Exception {
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("page", page)
                        .put("pageSize", pageSize)
                        .put("total", result.total());
        var items = out.putArray("items");
        for (var row : result.items()) {
            boolean draft = text(row, "kind").equals(SkillWorkspaceApi.KIND);
            long published = draft
                    ? (row.get("skill_revision") == null ? 0 : number(row, "skill_revision"))
                    : number(row, "revision");
            items.addObject()
                    .put("id", text(row, draft ? "skill_id" : "id"))
                    .put("name", text(row, "skill_name"))
                    .put("description", text(row, "summary_text"))
                    .put("status", text(row, "skill_status"))
                    .put("createdAt", Instant.ofEpochMilli(number(row, "skill_created_at")).toString())
                    .put("draftRevision", Long.toString(draft ? number(row, "revision") : 0))
                    .put("publishedRevision", Long.toString(published))
                    .put("scope", "personal")
                    .put("canEdit", true);
        }
        out.set("limits", ConfigurationStore.JSON.valueToTree(SkillWorkspaceFiles.LIMITS));
        out.set("capabilities", api.checks.capabilities(api.sandbox != null));
        return out;
    }
}
