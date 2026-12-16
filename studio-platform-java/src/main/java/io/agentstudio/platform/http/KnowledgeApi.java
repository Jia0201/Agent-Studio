package io.agentstudio.platform.http;

import static io.agentstudio.platform.persistence.Jdbc.fail;
import static io.agentstudio.platform.transport.HttpApi.ok;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.knowledge.KnowledgeService;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.transport.HttpApi.Result;
import io.agentstudio.platform.validation.RequestFields;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Registered under the authenticated, CSRF-protected workbench API. */
public record KnowledgeApi(KnowledgeService service) {
    private static final String ROOT = "/api/knowledge-bases";

    private static String key(HttpExchange x) {
        var values = x.getRequestHeaders().getOrDefault("Idempotency-Key", List.of());
        if (values.size() != 1
                || !values.get(0).matches("[0-9a-f-]{36}")
                || !RequestFields.uuid(values.get(0)).equals(values.get(0)))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        return values.get(0);
    }

    public Result handle(HttpExchange x, Actor actor) throws Exception {
        String path = x.getRequestURI().getPath();
        if (!path.equals(ROOT) && !path.startsWith(ROOT + "/")) return null;
        x.getResponseHeaders().set("Cache-Control", "private, no-store");
        String method = x.getRequestMethod();
        var p = path.split("/", -1);
        boolean get = method.equals("GET"),
                post = method.equals("POST"),
                delete = method.equals("DELETE");
        if (p.length == 3) {
            if (get) return ok(service.directory(actor));
            if (post) return ok(service.create(actor, key(x), HttpApi.body(x)));
        } else {
            String base = RequestFields.uuid(p[3]);
            if (p.length == 4) {
                if (get) return ok(service.detail(actor, base));
                if (delete) return ok(service.delete(actor, base, null, key(x)));
            }
            if (p.length == 5 && post && p[4].equals("search"))
                return ok(service.test(actor, base, HttpApi.body(x)));
            if (p.length >= 5 && p[4].equals("documents")) {
                if (p.length == 5 && post)
                    return ok(service.upload(actor, base, key(x), () -> KnowledgeUpload.read(x)));
                if (p.length >= 6) {
                    String doc = RequestFields.uuid(p[5]);
                    if (p.length == 6 && get) return ok(service.document(actor, base, doc));
                    if (p.length == 6 && delete)
                        return ok(service.delete(actor, base, doc, key(x)));
                    if (p.length == 7 && post && p[6].equals("analyze"))
                        return ok(service.analyze(actor, base, doc, key(x), HttpApi.body(x)));
                    if (p.length == 7 && get && p[6].equals("original")) {
                        var resource = service.original(actor, base, doc);
                        String filename =
                                URLEncoder.encode(resource.name(), StandardCharsets.UTF_8)
                                        .replace("+", "%20");
                        x.getResponseHeaders()
                                .set(
                                        "Content-Disposition",
                                        "attachment; filename*=UTF-8''" + filename);
                        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
                        return ok(
                                new HttpApi.Binary(resource.content(), "application/octet-stream"));
                    }
                }
            }
        }
        throw fail(404, "KNOWLEDGE_ROUTE_NOT_FOUND");
    }
}
