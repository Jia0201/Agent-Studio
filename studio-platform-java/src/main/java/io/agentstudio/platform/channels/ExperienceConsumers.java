package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ExperienceCredentials;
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
    static final String ACCESS = "experience-consumer-access",
            IDENTITY = "experience-consumer-identity";
    final Resources resources;
    final Accounts accounts;
    final ExperienceApplications experiences;
    final Set<String> audiences;
    private final ExperiencePreviewAccess previews;

    public ExperienceConsumers(
            Resources resources,
            Accounts accounts,
            ExperienceApplications experiences,
            Set<String> allowedH5Origins) {
        this.resources = resources;
        this.accounts = accounts;
        this.experiences = experiences;
        this.previews = new ExperiencePreviewAccess(experiences);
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
            String previewSessionHash) {
        WorkspacePrincipal runtimePrincipal() {
            return new WorkspacePrincipal(
                    snapshot.owner().tenantId(), snapshot.owner().spaceId(), id);
        }

        // Preview authentication rechecked the original login and workspace. Never infer membership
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

    static String bearer(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer "))
            throw fail(401, "EXPERIENCE_CREDENTIAL_REQUIRED");
        String raw = authorization.substring(7);
        if (!raw.matches("[a-f0-9]{64}")) throw fail(401, "EXPERIENCE_CREDENTIAL_INVALID");
        return raw;
    }

    ObjectNode claim(
            ExperienceApplications.Snapshot snapshot, String consumer, String origin) {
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
                        .put("identityKind", "guest")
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
        resources.writeChannelVersion(c, owner.principal(), null, kind, id, 1, body, now);
    }

    private JsonNode guestClaims(Connection c, String raw) throws Exception {
        if (raw == null || !raw.matches("[a-f0-9]{64}"))
            throw fail(401, "EXPERIENCE_CREDENTIAL_INVALID");
        String hash = Passwords.digest(raw), id = identifier(ACCESS, hash);
        var row = ExperienceCredentials.current(c, id, ACCESS);
        if (row == null) throw fail(401, "EXPERIENCE_CREDENTIAL_INVALID");
        String encoded = text(row, "body_json");
        if (!equal(Passwords.digest(encoded), text(row, "content_hash")))
            throw fail(401, "EXPERIENCE_CREDENTIAL_INVALID");
        var claims = (ObjectNode) ConfigurationStore.JSON.readTree(encoded);
        if (!equal(hash, claims.path("tokenHash").asText())
                || !text(row, "tenant_id").equals(claims.path("tenantId").asText())
                || !text(row, "space_id").equals(claims.path("spaceId").asText())
                || !text(row, "owner_id").equals(claims.path("ownerId").asText()))
            throw fail(401, "EXPERIENCE_CREDENTIAL_INVALID");
        if (claims.path("revoked").asBoolean()
                || claims.has("expiresAt")
                        && claims.path("expiresAt").asLong() <= System.currentTimeMillis())
            throw fail(401, "EXPERIENCE_CREDENTIAL_EXPIRED");
        return claims;
    }

    private ObjectNode access(Connection c, Accounts.Actor owner, ObjectNode claims) throws Exception {
        String token = Passwords.token();
        long expires = System.currentTimeMillis() + 900_000;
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

    JsonNode guest(String publicId, String origin) throws Exception {
        audience(origin);
        var snapshot = experiences.published(publicId);
        var claims = claim(snapshot, Jdbc.id(), origin);
        return resources.db.tx(c -> {
            resources.writeContext(c, snapshot.owner());
            var current = resources.get(c, snapshot.owner(), ExperienceApplications.KIND,
                    snapshot.experienceId(), null, true);
            if (!current.path("enabled").asBoolean()
                    || !"public".equals(current.at("/publication/accessMode").asText()))
                throw fail(404, "EXPERIENCE_UNPUBLISHED");
            if (!current.path("publication").equals(snapshot.publication()))
                throw fail(409, "EXPERIENCE_PUBLICATION_CHANGED");
            return access(c, snapshot.owner(), claims);
        });
    }

    JsonNode previewAccess(Accounts.Actor actor, String experienceId, JsonNode input, String key)
            throws Exception {
        fields(input, "audienceOrigin", "expectedRevision");
        if (!input.path("expectedRevision").isTextual()
                || !input.path("expectedRevision").asText().matches("[1-9][0-9]{0,18}"))
            throw fail(400, "EXPECTED_REVISION_REQUIRED");
        audience(required(input, "audienceOrigin", 500));
        if (actor.sessionHash() == null || actor.sessionHash().isBlank())
            throw fail(401, "EXPERIENCE_PREVIEW_LOGIN_EXPIRED");
        return previews.open(actor, experienceId, input, key);
    }

    private ExperienceApplications.Snapshot guestSnapshot(JsonNode claims) throws Exception {
        if (!"guest".equals(claims.path("identityKind").asText()))
            throw fail(401, "EXPERIENCE_CREDENTIAL_INVALID");
        var current = experiences.published(claims.path("publicId").asText());
        var owner = current.owner();
        if (!current.experienceId().equals(claims.path("experienceId").asText()))
            throw fail(403, "EXPERIENCE_SCOPE_CHANGED");
        if (!owner.userId().equals(claims.path("ownerId").asText())
                || !owner.tenantId().equals(claims.path("tenantId").asText())
                || !owner.spaceId().equals(claims.path("spaceId").asText()))
            throw fail(403, "EXPERIENCE_SCOPE_CHANGED");
        return current;
    }

    Consumer authenticate(String authorization, String origin) throws Exception {
        String raw = bearer(authorization);
        var preview = previews.authenticate(raw, origin);
        if (preview != null) {
            audience(preview.audienceOrigin());
            return preview;
        }
        var claims = resources.db.read(c -> guestClaims(c, raw));
        String effectiveOrigin = origin == null ? claims.path("audienceOrigin").asText() : origin;
        audience(effectiveOrigin);
        if (!claims.path("audienceOrigin").asText().equals(effectiveOrigin))
            throw fail(403, "EXPERIENCE_AUDIENCE_DENIED");
        var snapshot = guestSnapshot(claims);
        return new Consumer(
                claims.path("consumerId").asText(),
                claims.path("identityKind").asText(),
                snapshot,
                effectiveOrigin,
                claims.path("expiresAt").asLong(),
                "");
    }
}
