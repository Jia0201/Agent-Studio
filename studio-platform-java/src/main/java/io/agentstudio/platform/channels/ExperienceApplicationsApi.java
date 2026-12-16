package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.DelegatedResources;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.util.*;

public final class ExperienceApplicationsApi {
    final ExperienceApplications experiences;

    public ExperienceApplicationsApi(ExperienceApplications experiences) {
        this.experiences = experiences;
    }

    static int positive(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,5}"))
            throw fail(400, "INVALID_EXPERIENCE_PAGE");
        return Integer.parseInt(value);
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor actor) throws Exception {
        String path = x.getRequestURI().getPath(),
                method = x.getRequestMethod(),
                key = x.getRequestHeaders().getFirst("Idempotency-Key");
        var q = HttpApi.query(x.getRequestURI().getRawQuery());
        if (path.equals("/api/studio/experiences")) {
            if (method.equals("GET")) {
                if (!Set.of("search", "page", "pageSize").containsAll(q.keySet()))
                    throw fail(400, "INVALID_EXPERIENCE_QUERY");
                return HttpApi.ok(
                        experiences.list(
                                actor,
                                q.getOrDefault("search", ""),
                                positive(q.getOrDefault("page", "1")),
                                positive(q.getOrDefault("pageSize", "12"))));
            }
            if (method.equals("POST"))
                return new HttpApi.Result(201, experiences.create(actor, HttpApi.body(x), key));
            throw fail(405, "METHOD_NOT_ALLOWED");
        }
        if (!path.startsWith("/api/studio/experiences/")) return null;
        String[] p = path.split("/");
        if (p.length < 5) throw fail(404, "EXPERIENCE_NOT_FOUND");
        String id = RequestFields.uuid(p[4]);
        if (p.length == 5 && method.equals("GET") && q.equals(Map.of("view", "summary"))) {
            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            return HttpApi.ok(
                    DelegatedResources.EXPERIENCE.summary(experiences.resources.db, actor, id));
        }
        if (!q.isEmpty()) throw fail(400, "INVALID_EXPERIENCE_QUERY");
        if (p.length == 5 && method.equals("GET")) return HttpApi.ok(experiences.detail(actor, id));
        if (p.length == 6 && p[5].equals("draft") && method.equals("PATCH"))
            return HttpApi.ok(
                    experiences.saveDraft(
                            actor,
                            id,
                            RequestFields.revision(x.getRequestHeaders().getFirst("If-Match")),
                            HttpApi.body(x),
                            key));
        if (p.length == 6 && p[5].equals("publish") && method.equals("POST"))
            return HttpApi.ok(experiences.publish(actor, id, HttpApi.body(x), key));
        if (p.length == 6 && p[5].equals("unpublish") && method.equals("POST"))
            return HttpApi.ok(experiences.unpublish(actor, id, HttpApi.body(x), key));
        throw fail(405, "METHOD_NOT_ALLOWED");
    }
}
