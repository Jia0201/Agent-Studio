package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.util.*;

public final class MobileExperienceApi {
    public final MobileHomes homes;
    private final PublishedExecution published;

    public MobileExperienceApi(Resources resources, PublishedExecution published) {
        homes = new MobileHomes(resources);
        this.published = published;
    }

    public HttpApi.Result directory(WorkspaceScope scope, Map<String, String> query) throws Exception {
        if (query.isEmpty() || query.equals(Map.of("kind", "mobile_home")))
            return HttpApi.ok(Map.of("items", homes.directory(scope, null)));
        return HttpApi.ok(homes.customPage(scope, ExperienceDirectoryQuery.customHomes(query)));
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor a) throws Exception {
        String path = x.getRequestURI().getPath().substring(4), method = x.getRequestMethod();
        String[] p = path.split("/");
        var q = HttpApi.query(x.getRequestURI().getRawQuery());
        String key = x.getRequestHeaders().getFirst("Idempotency-Key");
        if (path.equals("/studio/mobile-homes/initialize") && method.equals("POST"))
            return HttpApi.ok(homes.initialize(a));
        if (path.equals("/studio/design-documents")) {
            if (method.equals("GET") && q.getOrDefault("kind", "mobile_home").equals("mobile_home"))
                return directory(WorkspaceScope.member(a), q);
            if (method.equals("POST")) {
                var doc = HttpApi.body(x);
                if (doc.path("kind").asText().equals("mobile_home"))
                    return new HttpApi.Result(201, homes.save(a, null, null, key, doc));
            }
        }
        if (p.length >= 4 && p[1].equals("studio") && p[2].equals("design-documents")) {
            String id = RequestFields.uuid(p[3]);
            if (p.length == 4 && method.equals("GET")) return HttpApi.ok(homes.get(a, id));
            if (p.length == 4 && method.equals("PATCH"))
                return HttpApi.ok(
                        homes.save(
                                a,
                                id,
                                RequestFields.revision(x.getRequestHeaders().getFirst("If-Match")),
                                key,
                                HttpApi.body(x)));
            if (p.length == 4 && method.equals("DELETE")) return HttpApi.ok(homes.delete(a, id));
            if (p.length == 5 && p[4].equals("versions") && method.equals("GET"))
                return HttpApi.ok(homes.versions(a, id));
        }
        if (p.length >= 5 && p[1].equals("studio") && p[2].equals("mobile-homes")) {
            String home = RequestFields.uuid(p[3]);
            if (p.length == 5 && p[4].equals("publish") && method.equals("POST"))
                return HttpApi.ok(homes.publish(a, home, key, HttpApi.body(x)));
            if (p.length == 5 && p[4].equals("published") && method.equals("GET"))
                return HttpApi.ok(homes.presentation(a, home));
            if (p.length == 5 && p[4].equals("runs") && method.equals("POST"))
                return new HttpApi.Result(202, send(a, home, key, HttpApi.body(x, ChannelFiles.MAX_BODY)));
            if (p.length == 5 && p[4].equals("sessions") && method.equals("GET")) {
                homes.get(a, home);
                var out = new ArrayList<Object>();
                for (var b : homes.resources.list(a, MobileHomes.BINDING))
                    if (b.path("homeId").asText().equals(home) && b.hasNonNull("sessionId"))
                        out.add(
                                Map.of(
                                        "sessionId",
                                        b.path("sessionId").asText(),
                                        "homeVersionId",
                                        b.at("/presentation/versionId").asText(),
                                        "createdAt",
                                        b.path("createdAt").asText()));
                return HttpApi.ok(Map.of("items", out));
            }
            if (p.length == 6 && p[4].equals("sessions") && method.equals("GET")) {
                var b = binding(a, home, RequestFields.uuid(p[5]));
                return HttpApi.ok(
                        Map.of(
                                "presentation",
                                b.path("presentation"),
                                "runs",
                                runtime().runs(a, b.path("applicationId").asText(), p[5])));
            }
        }
        return null;
    }

    PublishedExecution runtime() {
        if (published == null || !published.executionGateway())
            throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
        return published;
    }

    SessionFiles sessionFiles() {
        return published == null ? null : published.sessionFiles();
    }

    SessionFiles currentFiles(Accounts.Actor actor, String app) throws Exception {
        return published != null && published.executionGateway()
                ? published.currentFiles(actor, app, false) : null;
    }

    // Historical downloads only need a local ownership check, independent of today's transport.
    void authorizeDownload(Accounts.Actor actor, String app, String session) throws Exception {
        if (published == null) throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
        published.session(actor, app, session);
    }

    JsonNode binding(Accounts.Actor a, String home, String session) throws Exception {
        homes.get(a, home);
        for (var b : homes.resources.list(a, MobileHomes.BINDING))
            if (b.path("homeId").asText().equals(home)
                    && b.path("sessionId").asText().equals(session)) return b;
        throw fail(404, "MOBILE_SESSION_NOT_FOUND");
    }

    JsonNode send(Accounts.Actor a, String home, String key, JsonNode input) throws Exception {
        return send(a, home, key, input, null);
    }

    JsonNode send(
            Accounts.Actor a,
            String home,
            String key,
            JsonNode input,
            JsonNode expectedPresentation)
            throws Exception {
        var execution = runtime();
        if (key == null || !key.matches("[A-Za-z0-9_-]{1,64}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        fields(input, "input", "sessionId", "applicationId", "fileAccess", "attachments");
        String text = required(input, "input", 32768);
        var files = execution.files(input);
        JsonNode b;
        if (input.hasNonNull("sessionId")) {
            if (input.hasNonNull("applicationId")) throw fail(400, "SESSION_APPLICATION_IMMUTABLE");
            b = binding(a, home, RequestFields.uuid(input.path("sessionId").asText()));
        } else {
            // Commit only the immutable home/application binding before contacting official
            // Service.
            // A failed delivery is reconciled with the same request key; it is never silently
            // replayed.
            b =
                    homes.mutations.once(
                            a,
                            "mobile-first:" + home,
                            key,
                            input,
                            c -> {
                                var p = homes.pointer(c, a, home);
                                homes.resources.get(c, a, MobileHomes.KIND, home, null, false);
                                if (p == null) throw fail(409, "HOME_NOT_PUBLISHED");
                                var h =
                                        homes.resources.get(
                                                c,
                                                a,
                                                MobileHomes.KIND,
                                                home,
                                                p.path("revisionPinned").asLong(),
                                                false);
                                // Check the displayed version under the same tenant lock used for publishing.
                                if (expectedPresentation != null
                                        && (!expectedPresentation
                                                        .path("homeId")
                                                        .asText()
                                                        .equals(home)
                                                || !expectedPresentation
                                                        .path("versionId")
                                                        .asText()
                                                        .equals(h.path("versionId").asText())))
                                    throw fail(409, "MOBILE_PRESENTATION_CHANGED");
                                String application =
                                        input.path("applicationId")
                                                .asText(h.at("/document/applicationId").asText(""));
                                if (application.isBlank()) throw fail(400, "APPLICATION_REQUIRED");
                                RequestFields.uuid(application);
                                if (one(
                                                c,
                                                "SELECT agent_id FROM studio_agent_app_view WHERE"
                                                        + " agent_id=? AND tenant_id=? AND"
                                                        + " workspace_id=? AND created_by=?",
                                                application,
                                                a.tenantId(),
                                                a.spaceId(),
                                                a.userId())
                                        == null) throw fail(404, "AGENT_NOT_FOUND");
                                var published =
                                        one(
                                                c,
                                                "SELECT id FROM studio_agent_deployment_view WHERE"
                                                    + " agent_id=? AND tenant_id=? AND space_id=?"
                                                    + " AND user_id=?",
                                                application,
                                                a.tenantId(),
                                                a.spaceId(),
                                                a.userId());
                                if (published == null) throw fail(409, "AGENT_NOT_PUBLISHED");
                                var presentation =
                                        ConfigurationStore.JSON
                                                .createObjectNode()
                                                .put("homeId", home)
                                                .put("versionId", h.path("versionId").asText())
                                                .put("revision", h.path("revision").asLong())
                                                .put("applicationId", application)
                                                .put("deploymentId", text(published, "id"));
                                presentation.set("document", h.path("document"));
                                presentation.putArray("cards");
                                var body =
                                        ConfigurationStore.JSON
                                                .createObjectNode()
                                                .put("homeId", home)
                                                .put("applicationId", application)
                                                .putNull("sessionId");
                                body.set("presentation", presentation);
                                return homes.resources.save(
                                        c, a, MobileHomes.BINDING, null, body, null);
                            });
            // The initial idempotency receipt contains the pre-delivery binding; read its current
            // mapping.
            b = homes.resources.get(a, MobileHomes.BINDING, b.path("id").asText());
        }
        var response =
                (ObjectNode)
                        execution.send(
                                a,
                                b.path("applicationId").asText(),
                                b.hasNonNull("sessionId") ? b.path("sessionId").asText() : null,
                                text,
                                ConfigurationStore.hash("mobile:" + home + ":" + key),
                                false, files);
        String session = response.path("sessionId").asText();
        if (session.isBlank()) throw fail(502, "OFFICIAL_SESSION_RECEIPT_INVALID");
        String bindingId = b.path("id").asText();
        if (!b.hasNonNull("sessionId"))
            homes.resources.db.tx(
                    c -> {
                        var current =
                                homes.resources.get(
                                        c, a, MobileHomes.BINDING, bindingId, null, true);
                        if (current.hasNonNull("sessionId")) {
                            if (!current.path("sessionId").asText().equals(session))
                                throw fail(409, "SESSION_BINDING_CONFLICT");
                            return null;
                        }
                        var body = ConfigurationStore.JSON.createObjectNode();
                        for (String f : List.of("homeId", "applicationId", "presentation"))
                            body.set(f, current.path(f));
                        body.put("sessionId", session);
                        homes.resources.save(
                                c,
                                a,
                                MobileHomes.BINDING,
                                bindingId,
                                body,
                                current.path("revision").asLong());
                        return null;
                    });
        response.set("presentation", b.path("presentation"));
        return response;
    }
}
