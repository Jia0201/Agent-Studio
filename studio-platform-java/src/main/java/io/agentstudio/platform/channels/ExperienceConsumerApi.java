package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.util.*;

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
        boolean exchange = path.equals("/api/mobile/experience-channel/exchange"),
                entry = path.matches("/api/mobile/experiences/[^/]+/(guest|customer-tickets)");
        if (!exchange && !entry) return null;
        mutation(x);
        String origin = x.getRequestHeaders().getFirst("Origin"),
                ip = x.getRemoteAddress().getAddress().getHostAddress();
        if (exchange) {
            browser(x);
            consumers.rate("exchange", ip);
            var input = body(x);
            fields(input, "ticket", "nonce");
            return HttpApi.ok(
                    consumers.exchange(
                            required(input, "ticket", 64), required(input, "nonce", 128), origin));
        }
        String[] p = path.split("/");
        String publicId = RequestFields.uuid(p[4]);
        consumers.rate(publicId, ip);
        if (p[5].equals("guest")) {
            browser(x);
            fields(body(x));
            return new HttpApi.Result(201, consumers.guest(publicId, origin));
        }
        // Integration keys are provisioned to customer servers, never to iframe scripts.
        if (origin != null) throw fail(403, "EXPERIENCE_BACKEND_CREDENTIAL_REQUIRED");
        return HttpApi.ok(
                consumers.customerTicket(
                        publicId,
                        ExperienceConsumers.bearer(x.getRequestHeaders().getFirst("Authorization")),
                        body(x),
                        x.getRequestHeaders().getFirst("Idempotency-Key")));
    }

    public HttpApi.Result handleManagement(HttpExchange x, Accounts.Actor actor) throws Exception {
        String path = x.getRequestURI().getPath();
        if (!path.matches(
                "/api/studio/experiences/[^/]+/(integration-keys(/[^/]+/revoke)?|preview-tickets)"))
            return null;
        String[] p = path.split("/");
        String id = RequestFields.uuid(p[4]);
        String method = x.getRequestMethod();
        x.getResponseHeaders().set("Cache-Control", "no-store");
        if (x.getRequestURI().getRawQuery() != null) throw fail(400, "UNEXPECTED_QUERY");
        if (p[5].equals("integration-keys") && p.length == 6) {
            if (method.equals("GET")) return HttpApi.ok(consumers.integrationKeys(actor, id));
            mutation(x);
            return new HttpApi.Result(
                    201,
                    consumers.issueIntegrationKey(
                            actor, id, x.getRequestHeaders().getFirst("Idempotency-Key"), body(x)));
        }
        mutation(x);
        if (p.length == 8 && p[5].equals("integration-keys")) {
            fields(body(x));
            return HttpApi.ok(consumers.revokeIntegrationKey(actor, id, RequestFields.uuid(p[6])));
        }
        if (p.length == 6 && p[5].equals("preview-tickets"))
            return HttpApi.ok(
                    consumers.previewTicket(
                            actor, id, body(x), x.getRequestHeaders().getFirst("Idempotency-Key")));
        return null;
    }
}
