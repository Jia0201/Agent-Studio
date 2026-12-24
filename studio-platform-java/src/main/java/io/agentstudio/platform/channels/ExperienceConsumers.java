package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Instant;
import java.util.*;

/** External consumption identities are not platform accounts or publisher login sessions. */
public final class ExperienceConsumers {
    static final String KEY = "experience-integration-key",
            TICKET = "experience-consumer-ticket",
            ACCESS = "experience-consumer-access",
            IDENTITY = "experience-consumer-identity";
    final Resources resources;
    final Accounts accounts;
    final ExperienceApplications experiences;
    final Set<String> audiences;

    public ExperienceConsumers(
            Resources resources,
            Accounts accounts,
            ExperienceApplications experiences,
            Set<String> allowedH5Origins) {
        this.resources = resources;
        this.accounts = accounts;
        this.experiences = experiences;
        for (String value : allowedH5Origins) {
            var u = URI.create(value);
            if (!Set.of("http", "https").contains(u.getScheme())
                    || u.getHost() == null
                    || u.getUserInfo() != null
                    || !Objects.toString(u.getRawPath(), "").isEmpty()
                    || u.getQuery() != null
                    || u.getFragment() != null)
                throw new IllegalArgumentException("Invalid H5 audience");
        }
        audiences = Set.copyOf(allowedH5Origins);
    }

    record Consumer(
            String id,
            String identityKind,
            ExperienceApplications.Snapshot snapshot,
            String audienceOrigin,
            long expiresAt,
            String previewSessionHash,
            String integrationKeyId) {
        WorkspacePrincipal runtimePrincipal() {
            return new WorkspacePrincipal(
                    snapshot.owner().tenantId(), snapshot.owner().spaceId(), id);
        }

        // valid() has rechecked the original login and workspace. Never infer membership
        // from the publication owner or from an access mode supplied by the client.
        WorkspacePrincipal verifiedPreviewConsumer() {
            if (!"preview".equals(identityKind)) return null;
            var actor = snapshot.owner();
            if (previewSessionHash == null || previewSessionHash.isBlank()
                    || !previewSessionHash.equals(actor.sessionHash())
                    || !previewConsumerId(actor, snapshot.experienceId()).equals(id))
                throw fail(401, "EXPERIENCE_PREVIEW_LOGIN_EXPIRED");
            return runtimePrincipal();
        }
    }

    static String identifier(String kind, String hash) {
        return UUID.nameUUIDFromBytes((kind + ":" + hash).getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    static boolean equal(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    void audience(String origin) {
        if (!audiences.contains(Objects.toString(origin, "")))
            throw fail(403, "EXPERIENCE_AUDIENCE_DENIED");
    }

    void rate(String context, String ip) throws Exception {
        accounts.rate("experience-issue:" + context + ":" + Objects.toString(ip, "unknown"), 30);
    }

    static void nonce(String nonce) {
        if (nonce == null || !nonce.matches("[A-Za-z0-9_-]{16,128}"))
            throw fail(400, "INVALID_EXPERIENCE_NONCE");
    }

    static String bearer(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer "))
            throw fail(401, "EXPERIENCE_CREDENTIAL_REQUIRED");
        String raw = authorization.substring(7);
        if (!raw.matches("[a-f0-9]{64}")) throw fail(401, "EXPERIENCE_CREDENTIAL_INVALID");
        return raw;
    }

    ObjectNode claim(
            ExperienceApplications.Snapshot snapshot, String consumer, String kind, String origin) {
        var a = snapshot.owner();
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("tenantId", a.tenantId())
                        .put("spaceId", a.spaceId())
                        .put("ownerId", a.userId())
                        .put("experienceId", snapshot.experienceId())
                        .put("publicId", snapshot.publicId())
                        .put("consumerId", consumer)
                        .put("identityKind", kind)
                        .put("audienceOrigin", origin)
                        .put("revoked", false);
        out.set("publication", snapshot.publication().deepCopy());
        return out;
    }

    void insert(Connection c, Accounts.Actor owner, String kind, String id, JsonNode body)
            throws Exception {
        long now = System.currentTimeMillis();
        update(
                c,
                "INSERT INTO studio_res_item_view"
                    + " (id,tenant_id,space_id,owner_id,kind,revision,deleted,created_at) VALUES"
                    + " (?,?,?,?,?,1,FALSE,?)",
                id,
                owner.tenantId(),
                owner.spaceId(),
                owner.userId(),
                kind,
                now);
        String encoded = json(body);
        resources.writeVersion(c, null, kind, Jdbc.id(), id, 1, encoded, now);
    }

    JsonNode lookup(Connection c, String kind, String raw, boolean lock) throws Exception {
        if (raw == null || !raw.matches("[a-f0-9]{64}"))
            throw fail(401, "EXPERIENCE_CREDENTIAL_INVALID");
        String hash = Passwords.digest(raw), id = identifier(kind, hash);
        var row =
                one(
                        c,
                        "SELECT tenant_id,space_id,owner_id,revision FROM studio_res_item_view WHERE"
                                + " id=? AND kind=? AND deleted=FALSE"
                                + (lock ? " FOR UPDATE" : ""),
                        id,
                        kind);
        if (row == null) throw fail(401, "EXPERIENCE_CREDENTIAL_INVALID");
        var version =
                one(
                        c,
                        "SELECT body_json FROM studio_res_version_view WHERE resource_id=? AND"
                                + " revision=?"
                                + (lock ? " FOR UPDATE" : ""),
                        id,
                        number(row, "revision"));
        if (version == null) throw fail(401, "EXPERIENCE_CREDENTIAL_INVALID");
        var claims = (ObjectNode) ConfigurationStore.JSON.readTree(text(version, "body_json"));
        if (!equal(hash, claims.path("tokenHash").asText())
                || !text(row, "tenant_id").equals(claims.path("tenantId").asText())
                || !text(row, "space_id").equals(claims.path("spaceId").asText())
                || !text(row, "owner_id").equals(claims.path("ownerId").asText()))
            throw fail(401, "EXPERIENCE_CREDENTIAL_INVALID");
        if (claims.path("revoked").asBoolean()
                || claims.has("expiresAt")
                        && claims.path("expiresAt").asLong() <= System.currentTimeMillis())
            throw fail(401, "EXPERIENCE_CREDENTIAL_EXPIRED");
        claims.put("resourceId", id).put("revision", number(row, "revision"));
        return claims;
    }

    Accounts.Actor owner(Connection c, JsonNode claims) throws Exception {
        var ctx =
                one(
                        c,
                        Accounts.CONTEXT + " AND u.id=? AND s.id=?",
                        claims.path("ownerId").asText(),
                        claims.path("spaceId").asText());
        if (ctx == null || !text(ctx, "tenant_id").equals(claims.path("tenantId").asText()))
            throw fail(403, "EXPERIENCE_OWNER_UNAVAILABLE");
        return Accounts.actor(ctx, "");
    }

    Accounts.Actor previewOwner(Connection c, JsonNode claims) throws Exception {
        long now = System.currentTimeMillis();
        String session = claims.path("previewSessionHash").asText();
        var row =
                one(
                        c,
                        "SELECT user_id,space_id FROM studio_auth_session_view WHERE token_hash=?"
                                + " AND revoked=FALSE AND expires_at>? AND last_seen>?",
                        session,
                        now,
                        now - 1800000);
        if (row == null
                || !text(row, "user_id").equals(claims.path("ownerId").asText())
                || !text(row, "space_id").equals(claims.path("spaceId").asText()))
            throw fail(401, "EXPERIENCE_PREVIEW_LOGIN_EXPIRED");
        var actor = owner(c, claims);
        return new Accounts.Actor(
                actor.userId(),
                actor.spaceId(),
                actor.tenantId(),
                actor.role(),
                actor.tenantRole(),
                actor.platformAdmin(),
                session,
                actor.displayName(),
                actor.phone(),
                actor.workspaceName());
    }

    static ObjectNode strip(JsonNode value) {
        var body = (ObjectNode) value.deepCopy();
        body.remove(List.of("resourceId", "revision"));
        return body;
    }

    ObjectNode access(Connection c, Accounts.Actor owner, JsonNode source) throws Exception {
        String token = Passwords.token();
        long expires = System.currentTimeMillis() + 900000;
        var claims = strip(source);
        claims.remove(List.of("nonce", "consumed"));
        claims.put("tokenHash", Passwords.digest(token)).put("expiresAt", expires);
        insert(c, owner, ACCESS, identifier(ACCESS, Passwords.digest(token)), claims);
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("accessToken", token)
                        .put("expiresAt", Instant.ofEpochMilli(expires).toString())
                        .put("consumerId", claims.path("consumerId").asText())
                        .put("identityKind", claims.path("identityKind").asText())
                        .put("experienceId", claims.path("experienceId").asText());
        out.set("presentation", claims.at("/publication/presentation"));
        return out;
    }

    static String previewConsumerId(Accounts.Actor actor, String experienceId) {
        return identifier(
                IDENTITY,
                Passwords.digest(
                        "preview:" + actor.tenantId() + ":" + experienceId + ":" + actor.userId()));
    }

    void checkPublication(
            Connection c,
            Accounts.Actor owner,
            String experienceId,
            String kind,
            JsonNode expected,
            boolean requireSame)
            throws Exception {
        var current =
                resources.get(c, owner, ExperienceApplications.KIND, experienceId, null, true);
        if (kind.equals("preview")) {
            if (!Long.toString(current.path("revision").asLong())
                    .equals(expected.path("draftRevision").asText()))
                throw fail(409, "EXPERIENCE_DRAFT_CHANGED");
            return;
        }
        if (!current.path("enabled").asBoolean() || !current.path("publication").isObject())
            throw fail(404, "EXPERIENCE_UNPUBLISHED");
        String mode = current.at("/publication/accessMode").asText();
        if (!(kind.equals("guest") && mode.equals("public")
                || kind.equals("customer") && mode.equals("customer")))
            throw fail(403, "EXPERIENCE_ACCESS_MODE_CHANGED");
        if (requireSame && !current.path("publication").equals(expected))
            throw fail(409, "EXPERIENCE_PUBLICATION_CHANGED");
    }

    JsonNode guest(String publicId, String origin) throws Exception {
        audience(origin);
        var snapshot = experiences.published(publicId);
        if (!snapshot.publication().path("accessMode").asText().equals("public"))
            throw fail(403, "EXPERIENCE_CUSTOMER_IDENTITY_REQUIRED");
        var claims = claim(snapshot, Jdbc.id(), "guest", origin);
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, snapshot.owner());
                    checkPublication(
                            c,
                            snapshot.owner(),
                            snapshot.experienceId(),
                            "guest",
                            snapshot.publication(),
                            true);
                    return access(c, snapshot.owner(), claims);
                });
    }

    interface SignedAction {
        JsonNode run(Connection c) throws Exception;
    }

    JsonNode once(
            Connection c,
            Accounts.Actor actor,
            String purpose,
            String key,
            JsonNode input,
            SignedAction action)
            throws Exception {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,120}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        String scope = Passwords.digest(actor.tenantId() + ":" + actor.spaceId() + ":" + purpose),
                digest = Passwords.digest(json(input)),
                aad =
                        actor.tenantId()
                                + ":"
                                + actor.spaceId()
                                + ":"
                                + actor.userId()
                                + ":"
                                + scope
                                + ":"
                                + key;
        resources.writeContext(c, actor);
        var old =
                one(
                        c,
                        "SELECT digest,response_json FROM studio_biz_request_view WHERE"
                                + " actor_id=? AND scope_id=? AND request_key=?",
                        actor.userId(),
                        scope,
                        key);
        if (old != null) {
            if (!text(old, "digest").equals(digest)) throw fail(409, "IDEMPOTENCY_CONFLICT");
            var value =
                    ConfigurationStore.JSON.readTree(
                            resources.decrypt(
                                    ConfigurationStore.JSON
                                            .readTree(text(old, "response_json"))
                                            .path("ciphertext")
                                            .asText(),
                                    aad));
            if (value.has("expiresAt")
                    && Instant.parse(value.path("expiresAt").asText()).toEpochMilli()
                            <= System.currentTimeMillis())
                throw fail(409, "EXPERIENCE_ISSUANCE_EXPIRED");
            return value;
        }
        var value = action.run(c);
        update(
                c,
                "INSERT INTO studio_biz_request_view"
                    + " (actor_id,scope_id,request_key,digest,response_json) VALUES (?,?,?,?,?)",
                actor.userId(),
                scope,
                key,
                digest,
                io.agentstudio.platform.persistence.Jdbc.document(c,json(Map.of("ciphertext", resources.encrypt(json(value), aad)))));
        return value;
    }

    JsonNode issueIntegrationKey(
            Accounts.Actor actor, String experienceId, String key, JsonNode input)
            throws Exception {
        fields(input, "name");
        String name = required(input, "name", 80);
        experiences.owned(actor, experienceId);
        return resources.db.tx(
                c ->
                        once(
                                c,
                                actor,
                                "experience-key:" + experienceId,
                                key,
                                input,
                                tx -> {
                                    String raw = Passwords.token(),
                                            hash = Passwords.digest(raw),
                                            id = identifier(KEY, hash);
                                    var body =
                                            ConfigurationStore.JSON
                                                    .createObjectNode()
                                                    .put("tenantId", actor.tenantId())
                                                    .put("spaceId", actor.spaceId())
                                                    .put("ownerId", actor.userId())
                                                    .put("experienceId", experienceId)
                                                    .put("name", name)
                                                    .put("tokenHash", hash)
                                                    .put(
                                                            "mask",
                                                            "•••• "
                                                                    + raw.substring(
                                                                            raw.length() - 4))
                                                    .put("revoked", false);
                                    insert(tx, actor, KEY, id, body);
                                    audit(tx, actor, "experience.integration-key.issued", id);
                                    return ConfigurationStore.JSON
                                            .createObjectNode()
                                            .put("id", id)
                                            .put("name", name)
                                            .put("integrationKey", raw)
                                            .put("mask", body.path("mask").asText());
                                }));
    }

    JsonNode integrationKeys(Accounts.Actor actor, String experienceId) throws Exception {
        experiences.owned(actor, experienceId);
        return resources.db.read(
                c -> {
                    var out = ConfigurationStore.JSON.createObjectNode();
                    var items = out.putArray("items");
                    for (var r :
                            rows(
                                    c,
                                    "SELECT r.id,r.created_at,v.body_json FROM studio_res_item_view r"
                                        + " JOIN studio_res_version_view v ON v.resource_id=r.id"
                                        + " AND v.revision=r.revision WHERE r.kind=? AND"
                                        + " r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND"
                                        + " r.deleted=FALSE AND"
                                        + " JSON_VALUE(v.body_json,'$.experienceId')=? ORDER BY"
                                        + " r.created_at DESC LIMIT 101",
                                    KEY,
                                    actor.tenantId(),
                                    actor.spaceId(),
                                    actor.userId(),
                                    experienceId)) {
                        if (items.size() == 100) break;
                        var b = ConfigurationStore.JSON.readTree(text(r, "body_json"));
                        items.add(
                                ConfigurationStore.JSON
                                        .createObjectNode()
                                        .put("id", text(r, "id"))
                                        .put("name", b.path("name").asText())
                                        .put("mask", b.path("mask").asText())
                                        .put("revoked", b.path("revoked").asBoolean())
                                        .put(
                                                "createdAt",
                                                Instant.ofEpochMilli(number(r, "created_at"))
                                                        .toString()));
                    }
                    return out;
                });
    }

    Object revokeIntegrationKey(Accounts.Actor actor, String experienceId, String id)
            throws Exception {
        experiences.owned(actor, experienceId);
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, actor);
                    var stored = resources.get(c, actor, KEY, id, null, true);
                    if (!stored.path("experienceId").asText().equals(experienceId))
                        throw fail(404, "EXPERIENCE_KEY_NOT_FOUND");
                    if (!stored.path("revoked").asBoolean()) {
                        var changed = (ObjectNode) stored.deepCopy();
                        Resources.strip(changed);
                        changed.put("revoked", true);
                        resources.save(
                                c, actor, KEY, id, changed, stored.path("revision").asLong());
                    }
                    return Map.of("revoked", true);
                });
    }

    JsonNode customerTicket(String publicId, String rawKey, JsonNode input, String key)
            throws Exception {
        fields(input, "externalUserId", "nonce", "audienceOrigin");
        String external = required(input, "externalUserId", 200),
                nonce = required(input, "nonce", 128),
                origin = required(input, "audienceOrigin", 500);
        nonce(nonce);
        audience(origin);
        var snapshot = experiences.published(publicId);
        if (!snapshot.publication().path("accessMode").asText().equals("customer"))
            throw fail(403, "EXPERIENCE_ACCESS_MODE_MISMATCH");
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, snapshot.owner());
                    var integration = lookup(c, KEY, rawKey, true);
                    if (!integration.path("experienceId").asText().equals(snapshot.experienceId())
                            || !integration
                                    .path("ownerId")
                                    .asText()
                                    .equals(snapshot.owner().userId())
                            || !integration
                                    .path("tenantId")
                                    .asText()
                                    .equals(snapshot.owner().tenantId())
                            || !integration
                                    .path("spaceId")
                                    .asText()
                                    .equals(snapshot.owner().spaceId()))
                        throw fail(403, "EXPERIENCE_INTEGRATION_SCOPE_DENIED");
                    String integrationId = integration.path("resourceId").asText();
                    var fingerprint = input.deepCopy();
                    return once(
                            c,
                            snapshot.owner(),
                            "customer-ticket:" + integrationId,
                            key,
                            fingerprint,
                            tx -> {
                                checkPublication(
                                        tx,
                                        snapshot.owner(),
                                        snapshot.experienceId(),
                                        "customer",
                                        snapshot.publication(),
                                        true);
                                String identity =
                                        identifier(
                                                IDENTITY,
                                                Passwords.digest(
                                                        snapshot.owner().tenantId()
                                                                + ":"
                                                                + snapshot.experienceId()
                                                                + ":"
                                                                + integrationId
                                                                + ":"
                                                                + external));
                                var claims = claim(snapshot, identity, "customer", origin);
                                claims.put("integrationKeyId", integrationId);
                                return ticket(tx, snapshot.owner(), claims, nonce);
                            });
                });
    }

    JsonNode previewTicket(Accounts.Actor actor, String experienceId, JsonNode input, String key)
            throws Exception {
        fields(input, "nonce", "audienceOrigin", "expectedRevision");
        if (!input.path("expectedRevision").isTextual()
                || !input.path("expectedRevision").asText().matches("[1-9][0-9]{0,18}"))
            throw fail(400, "EXPECTED_REVISION_REQUIRED");
        String origin = required(input, "audienceOrigin", 500),
                nonce = required(input, "nonce", 128);
        audience(origin);
        nonce(nonce);
        var snapshot = experiences.preview(actor, experienceId);
        if (!input.path("expectedRevision")
                .asText()
                .equals(snapshot.publication().path("draftRevision").asText()))
            throw fail(409, "EXPERIENCE_DRAFT_CHANGED");
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, actor);
                    checkPublication(
                            c, actor, experienceId, "preview", snapshot.publication(), true);
                    var claims =
                            claim(
                                    snapshot,
                                    previewConsumerId(actor, experienceId),
                                    "preview",
                                    origin);
                    claims.put("previewSessionHash", actor.sessionHash());
                    previewOwner(c, claims);
                    return once(
                            c,
                            actor,
                            "preview-ticket:" + experienceId,
                            key,
                            input,
                            tx -> ticket(tx, actor, claims, nonce));
                });
    }

    JsonNode ticket(Connection c, Accounts.Actor owner, ObjectNode claims, String nonce)
            throws Exception {
        String raw = Passwords.token();
        long expires = System.currentTimeMillis() + 60000;
        claims.put("tokenHash", Passwords.digest(raw))
                .put("expiresAt", expires)
                .put("nonce", nonce)
                .put("consumed", false);
        insert(c, owner, TICKET, identifier(TICKET, Passwords.digest(raw)), claims);
        return ConfigurationStore.JSON
                .createObjectNode()
                .put("ticket", raw)
                .put("nonce", nonce)
                .put("audienceOrigin", claims.path("audienceOrigin").asText())
                .put("expiresAt", Instant.ofEpochMilli(expires).toString());
    }

    ExperienceApplications.Snapshot valid(JsonNode claims) throws Exception {
        Accounts.Actor owner;
        JsonNode publication = claims.path("publication");
        String kind = claims.path("identityKind").asText(),
                experienceId = claims.path("experienceId").asText();
        if (kind.equals("preview")) {
            owner = resources.db.read(c -> previewOwner(c, claims));
            experiences.owned(owner, experienceId);
        } else {
            var current = experiences.published(claims.path("publicId").asText());
            owner = current.owner();
            publication = current.publication();
            String mode = current.publication().path("accessMode").asText();
            if (!(kind.equals("guest") && mode.equals("public")
                    || kind.equals("customer") && mode.equals("customer")))
                throw fail(403, "EXPERIENCE_ACCESS_MODE_CHANGED");
            if (kind.equals("customer"))
                resources.db.read(
                        c -> {
                            var key =
                                    resources.get(
                                            c,
                                            owner,
                                            KEY,
                                            claims.path("integrationKeyId").asText(),
                                            null,
                                            false);
                            if (key.path("revoked").asBoolean()
                                    || !key.path("experienceId").asText().equals(experienceId))
                                throw fail(401, "EXPERIENCE_INTEGRATION_REVOKED");
                            return null;
                        });
        }
        if (!owner.userId().equals(claims.path("ownerId").asText())
                || !owner.tenantId().equals(claims.path("tenantId").asText())
                || !owner.spaceId().equals(claims.path("spaceId").asText()))
            throw fail(403, "EXPERIENCE_SCOPE_CHANGED");
        return new ExperienceApplications.Snapshot(
                owner, experienceId, claims.path("publicId").asText(), publication);
    }

    JsonNode exchange(String raw, String nonce, String origin) throws Exception {
        audience(origin);
        nonce(nonce);
        var pre = resources.db.read(c -> lookup(c, TICKET, raw, false));
        valid(pre);
        return resources.db.tx(
                c -> {
                    var preOwner = owner(c, pre);
                    resources.writeContext(c, preOwner);
                    var claims = (ObjectNode) lookup(c, TICKET, raw, true);
                    if (!equal(claims.path("nonce").asText(), nonce)
                            || !claims.path("audienceOrigin").asText().equals(origin))
                        throw fail(403, "EXPERIENCE_TICKET_BINDING_MISMATCH");
                    if (claims.path("consumed").asBoolean())
                        throw fail(409, "EXPERIENCE_TICKET_CONSUMED");
                    var owner = owner(c, claims);
                    resources.writeContext(c, owner);
                    String kind = claims.path("identityKind").asText();
                    if (kind.equals("preview")) previewOwner(c, claims);
                    checkPublication(
                            c,
                            owner,
                            claims.path("experienceId").asText(),
                            kind,
                            claims.path("publication"),
                            false);
                    if (kind.equals("customer")) {
                        var key =
                                resources.get(
                                        c,
                                        owner,
                                        KEY,
                                        claims.path("integrationKeyId").asText(),
                                        null,
                                        true);
                        if (key.path("revoked").asBoolean()
                                || !key.path("experienceId")
                                        .asText()
                                        .equals(claims.path("experienceId").asText()))
                            throw fail(401, "EXPERIENCE_INTEGRATION_REVOKED");
                    }
                    String id = claims.path("resourceId").asText();
                    var consumed = strip(claims);
                    consumed.put("consumed", true);
                    resources.save(
                            c, owner, TICKET, id, consumed, claims.path("revision").asLong());
                    return access(c, owner, claims);
                });
    }

    Consumer authenticate(String authorization, String origin) throws Exception {
        var claims = resources.db.read(c -> lookup(c, ACCESS, bearer(authorization), false));
        String effectiveOrigin = origin == null ? claims.path("audienceOrigin").asText() : origin;
        audience(effectiveOrigin);
        if (!claims.path("audienceOrigin").asText().equals(effectiveOrigin))
            throw fail(403, "EXPERIENCE_AUDIENCE_DENIED");
        var snapshot = valid(claims);
        return new Consumer(
                claims.path("consumerId").asText(),
                claims.path("identityKind").asText(),
                snapshot,
                effectiveOrigin,
                claims.path("expiresAt").asLong(),
                claims.path("previewSessionHash").asText(),
                claims.path("integrationKeyId").asText());
    }
}
