package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

/** Public credentials have their own routing boundary before platform cookie authentication. */
public final class ExperienceConsumerApi {
    final ExperienceConsumers consumers;

    public ExperienceConsumerApi(ExperienceConsumers consumers) {
        this.consumers = consumers;
    }

    private static JsonNode body(HttpExchange x) throws Exception {
        try {
            return HttpApi.body(x, 8192);
        } catch (ConfigurationStore.Failure e) {
            if (e.status != 400) throw e;
            throw fail(400, "INVALID_JSON_OBJECT");
        }
    }

    private void browser(HttpExchange x) {
        consumers.audience(x.getRequestHeaders().getFirst("Origin"));
        if (!"1".equals(x.getRequestHeaders().getFirst("X-Studio-Request")))
            throw fail(403, "EXPERIENCE_BROWSER_REQUEST_REQUIRED");
    }

    private static void mutation(HttpExchange x) {
        if (!x.getRequestMethod().equals("POST")) throw fail(405, "METHOD_NOT_ALLOWED");
        if (x.getRequestURI().getRawQuery() != null) throw fail(400, "UNEXPECTED_QUERY");
        x.getResponseHeaders().set("Cache-Control", "no-store");
    }

    public HttpApi.Result handlePublic(HttpExchange x) throws Exception {
        String path = x.getRequestURI().getPath();
        if (!path.matches("/api/mobile/experiences/[^/]+/guest")) return null;
        mutation(x);
        browser(x);
        String publicId = RequestFields.uuid(path.split("/")[4]);
        consumers.rate(publicId, x.getRemoteAddress().getAddress().getHostAddress());
        fields(body(x));
        return new HttpApi.Result(201, consumers.guest(publicId, x.getRequestHeaders().getFirst("Origin")));
    }

    public HttpApi.Result handleManagement(HttpExchange x, Accounts.Actor actor) throws Exception {
        String path = x.getRequestURI().getPath();
        if (!path.matches("/api/studio/experiences/[^/]+/preview-access")) return null;
        mutation(x);
        return HttpApi.ok(consumers.previewAccess(actor, RequestFields.uuid(path.split("/")[4]),
                body(x), x.getRequestHeaders().getFirst("Idempotency-Key")));
    }
}
