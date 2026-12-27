package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ExperienceCredentials;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.AgentIconsApi;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Instant;
import java.util.*;

/**
 * Direct access for a published homepage preview. No management/Debug routes.
 */
public final class MobileChannelApi {
    static final String ACCESS = "mobile-access";
    final Resources resources;
    final MobileExperienceApi experience;
    final Set<String> parentOrigins, audienceOrigins;
    private final AgentIconsApi icons;

    public MobileChannelApi(
            Resources resources,
            MobileExperienceApi experience,
            Set<String> parentOrigins,
            Set<String> audienceOrigins) {
        this(resources, experience, parentOrigins, audienceOrigins, null);
    }

    public MobileChannelApi(
            Resources resources,
            MobileExperienceApi experience,
            Set<String> parentOrigins,
            Set<String> audienceOrigins,
            AgentIconsApi icons) {
        this.icons = icons;
        this.resources = resources;
        this.experience = experience;
        this.parentOrigins = origins(parentOrigins);
        this.audienceOrigins = origins(audienceOrigins);
    }

    private static Set<String> origins(Set<String> values) {
        for (String value : values) {
            var uri = URI.create(value);
            if (!Set.of("http", "https").contains(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || !Objects.toString(uri.getRawPath(), "").isEmpty()
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null)
                throw new IllegalArgumentException("Invalid mobile origin");
        }
        return Set.copyOf(values);
    }

    static String identifier(String kind, String hash) {
        return UUID.nameUUIDFromBytes((kind + ":" + hash).getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    private static boolean equal(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static void mutation(String origin, String requestHeader, Set<String> allowed) {
        if (!allowed.contains(Objects.toString(origin, "")) || !"1".equals(requestHeader))
            throw fail(403, "MOBILE_ORIGIN_DENIED");
    }

    private Accounts.Actor parent(Connection c, JsonNode claims) throws Exception {
        long now = System.currentTimeMillis();
        String hash = claims.path("parentSessionHash").asText();
        var context = one(c, Accounts.SESSION_CONTEXT + " AND u.id=? AND s.id=? AND t.id=?",
                hash, now, now - Accounts.SESSION_IDLE_MS, claims.path("userId").asText(),
                claims.path("spaceId").asText(), claims.path("tenantId").asText());
        if (context == null) {
            // Distinguish revoked login from removed membership only on the error path.
            if (one(c, """
                    SELECT 1 FROM studio_auth_session_view WHERE token_hash=? AND user_id=? AND space_id=?
                      AND revoked=FALSE AND expires_at>? AND last_seen>?
                    """, hash, claims.path("userId").asText(), claims.path("spaceId").asText(),
                    now, now - Accounts.SESSION_IDLE_MS) == null)
                throw fail(401, "MOBILE_PARENT_SESSION_EXPIRED");
            throw fail(403, "WORKSPACE_FORBIDDEN");
        }
        return Accounts.actor(context, hash);
    }

    JsonNode previewAccess(Accounts.Actor actor, String origin, String requestHeader, JsonNode body)
            throws Exception {
        mutation(origin, requestHeader, parentOrigins);
        fields(body, "homeId", "applicationId", "audienceOrigin");
        String audience = required(body, "audienceOrigin", 500);
        if (!audienceOrigins.contains(audience)) throw fail(403, "MOBILE_AUDIENCE_DENIED");
        String home = RequestFields.uuid(required(body, "homeId", 64));
        var presentation = (ObjectNode) experience.homes.presentation(actor, home).deepCopy();
        String fixed = presentation.path("applicationId").asText("");
        String app =
                body.hasNonNull("applicationId")
                        ? RequestFields.uuid(required(body, "applicationId", 64))
                        : fixed;
        if (app.isBlank()) throw fail(400, "APPLICATION_REQUIRED");
        if (!fixed.isBlank() && !fixed.equals(app)) throw fail(403, "MOBILE_APPLICATION_MISMATCH");
        String token = Passwords.token(), hash = Passwords.digest(token);
        long expires = System.currentTimeMillis() + 900_000;
        ObjectNode claims =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("tokenHash", hash)
                        .put("parentSessionHash", actor.sessionHash())
                        .put("tenantId", actor.tenantId())
                        .put("spaceId", actor.spaceId())
                        .put("userId", actor.userId())
                        .put("homeId", home)
                        .put("applicationId", app)
                        .put("audienceOrigin", audience)
                        .put("expiresAt", expires);
        resources.db.tx(c -> {
            var fresh = parent(c, claims);
            var pointer = one(c, """
                    SELECT d.id FROM studio_agent_app_view a
                      LEFT JOIN studio_agent_deployment_view d ON d.agent_id=a.agent_id
                       AND d.tenant_id=a.tenant_id AND d.space_id=a.workspace_id AND d.user_id=a.created_by
                     WHERE a.agent_id=? AND a.tenant_id=? AND a.workspace_id=? AND a.created_by=?
                    """, app, fresh.tenantId(), fresh.spaceId(), fresh.userId());
            if (pointer == null) throw fail(404, "AGENT_NOT_FOUND");
            if (pointer.get("id") == null) throw fail(409, "AGENT_NOT_PUBLISHED");
            presentation.put("applicationId", app).put("deploymentId", text(pointer, "id"));
            claims.set("presentation", presentation);
            insert(c, fresh, ACCESS, identifier(ACCESS, hash), claims);
            audit(c, fresh, "mobile.preview.opened", home);
            return null;
        });
        return ConfigurationStore.JSON.createObjectNode().put("accessToken", token)
                .put("expiresAt", Instant.ofEpochMilli(expires).toString())
                .set("presentation", presentation);
    }

    private void insert(Connection c, Accounts.Actor actor, String kind, String id, JsonNode body)
            throws Exception {
        // Resource IDs are deterministic hashes for indexed lookup; clear bearer values never
        // persist.
        long now = System.currentTimeMillis();
        String version = Jdbc.id();
        update(
                c,
                "INSERT INTO studio_res_item_view"
                    + " (id,tenant_id,space_id,owner_id,kind,revision,deleted,created_at) VALUES"
                    + " (?,?,?,?,?,1,FALSE,?)",
                id,
                actor.tenantId(),
                actor.spaceId(),
                actor.userId(),
                kind,
                now);
        resources.writeVersion(c, actor.userId(), kind, version, id, 1, json(body), now);
    }

    private JsonNode lookup(Connection c, String raw) throws Exception {
        if (raw == null || !raw.matches("[a-f0-9]{64}"))
            throw fail(401, "MOBILE_CREDENTIAL_INVALID");
        String hash = Passwords.digest(raw);
        var row = ExperienceCredentials.current(
                c, identifier(ACCESS, hash), ACCESS);
        if (row == null) throw fail(401, "MOBILE_CREDENTIAL_INVALID");
        var claims = ConfigurationStore.JSON.readTree(text(row, "body_json"));
        if (!equal(hash, claims.path("tokenHash").asText())
                || !text(row, "tenant_id").equals(claims.path("tenantId").asText())
                || !text(row, "space_id").equals(claims.path("spaceId").asText())
                || !text(row, "owner_id").equals(claims.path("userId").asText())
                || claims.path("expiresAt").asLong() <= System.currentTimeMillis())
            throw fail(401, "MOBILE_CREDENTIAL_EXPIRED");
        return claims;
    }

    record Consumer(Accounts.Actor actor, JsonNode claims) {}

    Consumer authenticate(String authorization, String origin, String method, String requestHeader)
            throws Exception {
        if (authorization == null || !authorization.startsWith("Bearer "))
            throw fail(401, "MOBILE_CREDENTIAL_REQUIRED");
        if (!Set.of("GET", "HEAD").contains(method))
            mutation(origin, requestHeader, audienceOrigins);
        return resources.db.read(
                c -> {
                    var claims = lookup(c, authorization.substring(7));
                    String audience = claims.path("audienceOrigin").asText();
                    if (!audienceOrigins.contains(audience)
                            || origin != null && !origin.equals(audience))
                        throw fail(403, "MOBILE_ORIGIN_DENIED");
                    return new Consumer(parent(c, claims), claims);
                });
    }

    public HttpApi.Result bootstrap(HttpExchange x, Accounts.Actor actor) throws Exception {
        if (!x.getRequestURI().getPath().equals("/api/mobile/preview-access")) return null;
        if (!x.getRequestMethod().equals("POST")) throw fail(405, "METHOD_NOT_ALLOWED");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        return HttpApi.ok(
                previewAccess(
                        actor,
                        x.getRequestHeaders().getFirst("Origin"),
                        x.getRequestHeaders().getFirst("X-Studio-Request"),
                        HttpApi.body(x)));
    }

    public static boolean owns(String path) {
        return path.startsWith("/api/mobile/channel/");
    }

    public HttpApi.Result handleChannel(HttpExchange x) throws Exception {
        String path = x.getRequestURI().getPath(), method = x.getRequestMethod();
        if (!owns(path)) return null;
        x.getResponseHeaders().set("Cache-Control", "no-store");
        String origin = x.getRequestHeaders().getFirst("Origin"),
                header = x.getRequestHeaders().getFirst("X-Studio-Request");
        var consumer =
                authenticate(
                        x.getRequestHeaders().getFirst("Authorization"), origin, method, header);
        var a = consumer.actor();
        var claims = consumer.claims();
        var icon =
                ChannelIcons.handle(
                        x,
                        "/api/mobile/channel",
                        icons,
                        a,
                        claims.path("presentation"),
                        session -> bound(consumer, RequestFields.uuid(session)).path("presentation"));
        if (icon != null) return icon;
        String home = claims.path("homeId").asText(), app = claims.path("applicationId").asText();
        var files = ChannelFiles.handle(
                x, "/api/mobile/channel",
                experience.sessionFiles(),
                () -> experience.currentFiles(a, app),
                a.principal(),
                session -> {
                    bound(consumer, session);
                    experience.authorizeDownload(a, app, session);
                });
        if (files != null) return files;
        if (path.equals("/api/mobile/channel/presentation") && method.equals("GET"))
            return HttpApi.ok(claims.path("presentation"));
        if (path.equals("/api/mobile/channel/sessions") && method.equals("GET")) {
            var items = new ArrayList<Object>();
            for (var b : resources.list(a, MobileHomes.BINDING))
                if (b.path("homeId").asText().equals(home)
                        && b.path("applicationId").asText().equals(app)
                        && b.hasNonNull("sessionId"))
                    items.add(
                            Map.of(
                                    "sessionId",
                                    b.path("sessionId").asText(),
                                    "createdAt",
                                    b.path("createdAt").asText()));
            return HttpApi.ok(Map.of("items", items));
        }
        if (path.equals("/api/mobile/channel/runs") && method.equals("POST")) {
            var input = HttpApi.body(x, ChannelFiles.MAX_BODY);
            fields(input, "input", "sessionId", "fileAccess", "attachments");
            var body = (ObjectNode) input;
            if (body.hasNonNull("sessionId"))
                bound(consumer, RequestFields.uuid(body.path("sessionId").asText()));
            else body.put("applicationId", app);
            var sent =
                    experience.send(
                            a,
                            home,
                            x.getRequestHeaders().getFirst("Idempotency-Key"),
                            body,
                            claims.path("presentation"));
            var response =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("accepted", sent.path("accepted").asBoolean())
                            .put("sessionId", sent.path("sessionId").asText())
                            .putNull("run");
            if (sent.hasNonNull("run")) response.set("run", GrantedExperienceExecution.safeRun(sent.path("run")));
            response.set("presentation", sent.path("presentation"));
            return new HttpApi.Result(202, response);
        }
        String[] p = path.split("/");
        if (p.length == 6 && p[4].equals("sessions") && method.equals("GET")) {
            String session = RequestFields.uuid(p[5]);
            var binding = bound(consumer, session);
            var runs = new ArrayList<JsonNode>();
            for (var run : experience.runtime().runs(a, app, session)) runs.add(GrantedExperienceExecution.safeRun(run));
            return HttpApi.ok(
                    Map.of(
                            "sessionId",
                            session,
                            "presentation",
                            binding.path("presentation"),
                            "runs",
                            runs));
        }
        if (p.length == 7 && p[4].equals("sessions")) {
            String session = RequestFields.uuid(p[5]);
            bound(consumer, session);
            var query = HttpApi.query(x.getRequestURI().getRawQuery());
            var execution = experience.runtime();
            if (p[6].equals("events") && method.equals("GET")) {
                if (!Set.of("runId", "after").containsAll(query.keySet())) throw fail(400, "INVALID_QUERY");
                String run = query.get("runId"), after = query.getOrDefault("after", "0");
                if (HttpApi.acceptsEvents(x.getRequestHeaders())) {
                    String authorization = x.getRequestHeaders().getFirst("Authorization");
                    return HttpApi.ok(execution.mobileStream(a, app, session, run, after, () -> {
                        var current = authenticate(authorization, origin, method, header);
                        if (!a.principal().equals(current.actor().principal()) || !claims.equals(current.claims()))
                            throw fail(403, "MOBILE_ORIGIN_DENIED");
                        bound(current, session);
                    }));
                }
                return HttpApi.ok(execution.publicEvents(a, app, session, after, run));
            }
            if (p[6].equals("approval") && method.equals("POST")) {
                x.getResponseHeaders().set("Cache-Control","no-store");
                return HttpApi.ok(execution.approval(a, app, session,
                        RequestFields.uuid(query.getOrDefault("runId", "")), HttpApi.body(x)));
            }
            if (p[6].equals("cancel") && method.equals("POST")) {
                if (!query.containsKey("runId")) throw fail(400, "RUN_ID_REQUIRED");
                return HttpApi.ok(
                        execution.cancel(
                                a, app, session, RequestFields.uuid(query.get("runId"))));
            }
        }
        throw fail(404, "MOBILE_ROUTE_NOT_FOUND");
    }

    private JsonNode bound(Consumer consumer, String session) throws Exception {
        var b =
                experience.binding(
                        consumer.actor(), consumer.claims().path("homeId").asText(), session);
        if (!b.path("applicationId")
                .asText()
                .equals(consumer.claims().path("applicationId").asText()))
            throw fail(404, "MOBILE_SESSION_NOT_FOUND");
        return b;
    }
}
