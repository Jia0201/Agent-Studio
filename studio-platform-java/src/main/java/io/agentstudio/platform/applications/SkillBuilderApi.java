package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.transport.HttpApi;

import java.util.List;

/** One gateway receipt for streaming, lookup and decisions. */
public final class SkillBuilderApi {
    private static final String ROOT = "/api/skill-builder/";
    private final SkillBuilderService service;

    public SkillBuilderApi(SkillBuilderService service) {
        this.service = service;
    }

    /** The shared base instruction, without session-specific context or file permissions. */
    public static String systemPrompt() {
        return SkillBuilderAgent.systemPrompt();
    }

    public HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor) throws Exception {
        String path = exchange.getRequestURI().getPath();
        if (!path.startsWith(ROOT)) return null;
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (exchange.getRequestURI().getRawQuery() != null) throw fail(400, "INVALID_QUERY");
        String route = path.substring(ROOT.length());
        if (route.equals("generate")) {
            if (!exchange.getRequestMethod().equals("POST")) throw fail(405, "METHOD_NOT_ALLOWED");
            var keys = exchange.getRequestHeaders().get("Idempotency-Key");
            if (keys == null || keys.size() != 1) throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
            String key = keys.get(0);
            var body = HttpApi.body(exchange, 4_300_000);
            if (HttpApi.acceptsEvents(exchange.getRequestHeaders()))
                return HttpApi.ok(BuilderEventStream.skill(actor.principal(),
                        (delta, progress, preview) -> service.generate(actor, key, body, delta, progress, preview)));
            return HttpApi.ok(service.generate(actor, key, body));
        }
        if (route.matches("requests/[^/]+/decision")) {
            if (!exchange.getRequestMethod().equals("POST")) throw fail(405, "METHOD_NOT_ALLOWED");
            String key = route.substring("requests/".length(), route.length() - "/decision".length());
            if (!List.of(key).equals(exchange.getRequestHeaders().get("Idempotency-Key")))
                throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
            return HttpApi.ok(service.decide(actor, key, HttpApi.body(exchange, 512)));
        }
        if (route.startsWith("requests/")) {
            if (!exchange.getRequestMethod().equals("GET")) throw fail(405, "METHOD_NOT_ALLOWED");
            return HttpApi.ok(service.result(actor, route.substring("requests/".length())));
        }
        throw fail(404, "SKILL_BUILDER_REQUEST_NOT_FOUND");
    }
}
