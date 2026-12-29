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
            if (post && p.length == 4 && (p[3].equals("tasks") || p[3].equals("recalls")))
                return ok(service.activity(actor, p[3], HttpApi.body(x, 16384)));
            String base = RequestFields.uuid(p[3]);
            if (p.length == 4) {
                if (get) return ok(service.detail(actor, base));
                if (delete) return ok(service.delete(actor, base, null, key(x)));
            }
            if (p.length == 5 && get && p[4].equals("bindings"))
                return ok(service.bindings(actor, base));
            if (p.length == 5 && post && p[4].equals("preview"))
                return ok(service.preview(actor, base, () -> KnowledgeUpload.read(x)));
            if (p.length == 5 && post && p[4].equals("edit"))
                return ok(service.edit(actor, base, key(x), HttpApi.body(x)));
            if (p.length == 5 && post && p[4].equals("search"))
                return ok(service.test(actor, base, HttpApi.body(x, 1_410_000)));
            if (p.length == 5 && post && p[4].equals("retrieval"))
                return ok(service.saveRetrieval(actor, base, key(x), HttpApi.body(x, 16384)));
            if (p.length == 5 && post && p[4].equals("processing"))
                return ok(service.configure(actor, base, key(x), HttpApi.body(x)));
            if (p.length >= 5 && p[4].equals("documents")) {
                if (p.length == 5 && post)
                    return ok(service.upload(actor, base, key(x), () -> KnowledgeUpload.read(x)));
                if (p.length >= 6) {
                    String doc = RequestFields.uuid(p[5]);
                    if (p.length == 6 && get) return ok(service.document(actor, base, doc));
                    if (p.length == 7 && get && p[6].equals("graph")) return ok(service.graph(actor, base, doc));
                    if (p.length == 6 && delete)
                        return ok(service.delete(actor, base, doc, key(x)));
                    if (p.length == 8 && get && p[6].equals("images") && p[7].matches("[0-9]{1,3}")) {
                        var image = service.picture(actor, base, doc, Integer.parseInt(p[7]));
                        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
                        return ok(new HttpApi.Binary(image, "image/jpeg"));
                    }
                    if (p.length == 9 && post && p[6].equals("chunks") && p[7].matches("[0-9]{1,4}")
                            && p[8].equals("edit"))
                        return ok(service.editChunk(actor, base, doc, key(x), Integer.parseInt(p[7]), HttpApi.body(x)));
                    if (p.length == 7 && post && p[6].equals("resume"))
                        return ok(service.resume(actor, base, doc, key(x), HttpApi.body(x)));
                    if (p.length == 7 && post && p[6].equals("reindex"))
                        return ok(service.reindex(actor, base, doc, key(x), HttpApi.body(x)));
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
