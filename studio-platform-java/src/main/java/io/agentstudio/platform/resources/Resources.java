package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.contracts.model.ModelGateway;
import io.agentstudio.platform.persistence.ModelGatewayStore;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.AgentKeyStore;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ResourceHeads;
import io.agentstudio.platform.persistence.Jdbc;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.*;

import javax.crypto.Cipher;
import javax.crypto.spec.*;

/** Platform resource authority. Credentials are encrypted per immutable resource version. */
public final class Resources {
    public static final int DEFAULT_API_KEY_REQUESTS_PER_SECOND = 30;
    static final List<String> MODEL_URL_SUFFIXES = ModelResourceService.MODEL_URL_SUFFIXES;

    public final Jdbc db;
    public final ModelGatewayStore gatewayStore;
    public final ModelGateway gatewayTraffic;
    private final byte[] key;
    final CredentialProtection protection = new CredentialProtection(this);
    private final ModelResourceService modelResources = new ModelResourceService(this);
    private final PromptAndAgentResources promptAndAgentResources = new PromptAndAgentResources(this);
    public final Set<String> testEndpoints;
    public final JsonNode catalog;
    private final Map<String, ContractValidator> validators = new HashMap<>();
    private final Set<String> modelOrigins;
    public final SessionMode sessionMode;
    // Installed alongside the authorized script runner. Absence must never enable a local fallback.
    volatile CodeToolRunner codeTools;

    public Resources(Jdbc db, byte[] key, Set<String> testEndpoints) throws Exception {
        this(db, key, testEndpoints, Set.of());
    }

    public Resources(Jdbc db, byte[] key, Set<String> testEndpoints, Set<String> modelOrigins)
            throws Exception {
        this(db, key, testEndpoints, modelOrigins, SessionMode.OFF);
    }

    public Resources(
            Jdbc db, byte[] key, Set<String> testEndpoints, Set<String> modelOrigins, SessionMode sessionMode)
            throws Exception {
        this.sessionMode = Objects.requireNonNull(sessionMode);
        this.modelOrigins = Set.copyOf(modelOrigins);
        this.db = db;
        gatewayStore = new ModelGatewayStore(db);
        gatewayTraffic = io.agentstudio.contracts.model.ModelGatewayFactory.installed().create(gatewayStore);
        this.key = key.clone();
        if (key.length != 32)
            throw new IllegalArgumentException("Resource encryption key must be 32 bytes");
        this.testEndpoints = Set.copyOf(testEndpoints);
        for (String name :
                List.of("provider", "credential", "deployment", "prompt", "parameter-settings"))
            validators.put(name, new ContractValidator("legacy-" + name + ".schema.json"));
        try (var s = getClass().getResourceAsStream("/provider-catalog.json")) {
            catalog = ConfigurationStore.JSON.readTree(s);
        }
    }

    public void encryptMedia(
            String scope, java.nio.file.Path input, java.nio.file.Path output, long limit)
            throws Exception {
        io.agentstudio.platform.storage.MediaSpool.encrypt(key, scope, input, output, limit);
    }

    public void decryptMedia(
            String scope, java.nio.file.Path input, java.nio.file.Path output, long limit)
            throws Exception {
        io.agentstudio.platform.storage.MediaSpool.decrypt(key, scope, input, output, limit);
    }

    public void validate(String kind, JsonNode input) {
        if (Set.of("deployment", "parameter-settings", "provider").contains(kind))
            io.agentstudio.platform.persistence.ConfigurationSecrets.check(input);
        if (!validators.get(kind).valid(input))
            throw fail(400, "INVALID_" + kind.toUpperCase(Locale.ROOT));
    }

    public String encrypt(String secret, String scope) throws Exception {
        byte[] iv = Passwords.random(12);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        c.updateAAD(scope.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(iv)
                + "."
                + Base64.getEncoder().encodeToString(c.doFinal(secret.getBytes(StandardCharsets.UTF_8)));
    }

    public String decrypt(String cipher, String scope) throws Exception {
        var parts = cipher.split("\\.", -1);
        if (parts.length != 2 || parts[0].length() != 16 || parts[1].isEmpty())
            throw new IllegalArgumentException("Invalid encrypted value");
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(
                Cipher.DECRYPT_MODE,
                new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, Base64.getDecoder().decode(parts[0])));
        c.updateAAD(scope.getBytes(StandardCharsets.UTF_8));
        return new String(c.doFinal(Base64.getDecoder().decode(parts[1])), StandardCharsets.UTF_8);
    }

    public void modelEndpoint(String value) {
        endpoint(value);
        if (!modelOrigins.isEmpty()) {
            var uri = URI.create(value);
            String origin = uri.getScheme() + "://" + uri.getHost().toLowerCase(Locale.ROOT)
                    + (uri.getPort() == -1 || uri.getPort() == 443 ? "" : ":" + uri.getPort());
            if (!modelOrigins.contains(origin))
                throw fail(403, "MODEL_ORIGIN_NOT_ALLOWED");
        }
    }

    public void endpoint(String value) {
        try {
            URI u = URI.create(value);
            if (u.getHost() == null
                    || u.getUserInfo() != null
                    || u.getQuery() != null
                    || u.getFragment() != null) throw new IllegalArgumentException();
            if (testEndpoints.contains(value)) return;
            String host = u.getHost().toLowerCase(Locale.ROOT);
            if (!u.getScheme().equals("https")
                    || host.equals("localhost")
                    || host.endsWith(".local")
                    || host.contains(":")
                    || host.matches("[0-9.]+")) throw new IllegalArgumentException();
        } catch (Exception e) {
            throw fail(400, "INVALID_RESOURCE_ENDPOINT");
        }
    }

    private static boolean shared(String kind) {
        return kind.equals("prompt");
    }

    public JsonNode get(
            Connection c, Accounts.Actor a, String kind, String id, Long revision, boolean lock)
            throws Exception {
        var resource = resourceBody(resourceRow(c, a, kind, id, revision, lock)).put("id", id);
        if (revision != null) resource.put("revision", revision.longValue());
        return resource;
    }

    private Map<String, Object> resourceRow(
            Connection c, Accounts.Actor a, String kind, String id, Long revision, boolean lock)
            throws Exception {
        var row = ResourceHeads.version(c, a, kind, id, revision, shared(kind), lock);
        if (row == null) throw fail(404, "RESOURCE_NOT_FOUND");
        return row;
    }

    private static ObjectNode resourceBody(Map<String, Object> row) throws Exception {
        return listBody(row).put("contentHash", text(row, "content_hash"));
    }

    record ResourceKey(String kind, String id) {}

    record ModelVersions(Map<ResourceKey, JsonNode> fixed, Map<ResourceKey, JsonNode> current) {}

    /** Fetch each distinct revision once. Offline verification only needs the frozen chain. */
    ModelVersions modelVersions(Connection c, Accounts.Actor owner, JsonNode source, boolean includeCurrent)
            throws Exception {
        String dependency = includeCurrent ? "v.revision IN (?,r.revision)" : "v.revision=?";
        String sql = """
                SELECT r.id,r.kind,r.owner_id,r.created_at,r.revision AS current_revision,
                       v.revision,v.id AS version_id,v.body_json,v.created_at AS version_time,v.content_hash
                FROM studio_res_item_view r JOIN studio_res_version_view v ON v.resource_id=r.id
                WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.deleted=FALSE
                  AND ((r.kind='deployment' AND r.id=? AND v.revision=?)
                    OR (r.kind='provider' AND r.id=? AND %s)
                    OR (r.kind='credential' AND r.id=? AND %s))
                """.formatted(dependency, dependency);
        var versions = rows(c, sql, owner.tenantId(), owner.spaceId(), owner.userId(),
                source.path("deploymentId").asText(), source.path("deploymentRevision").asLong(),
                source.path("providerId").asText(), source.path("providerRevision").asLong(),
                source.path("credentialId").asText(), source.path("credentialRevision").asLong());
        var fixed = new HashMap<ResourceKey, JsonNode>();
        var current = new HashMap<ResourceKey, JsonNode>();
        for (var row : versions) {
            var key = new ResourceKey(text(row, "kind"), text(row, "id"));
            var resource = resourceBody(row);
            long revision = number(row, "revision");
            if (revision == source.path(key.kind() + "Revision").asLong()) fixed.put(key, resource);
            if (includeCurrent && revision == number(row, "current_revision")) current.put(key, resource);
        }
        return new ModelVersions(fixed, current);
    }

    Map<ResourceKey, JsonNode> currentOwned(
            Connection c, Accounts.Actor owner, Set<ResourceKey> keys) throws Exception {
        var out = new HashMap<ResourceKey, JsonNode>();
        if (keys.isEmpty()) return out;
        var args = new ArrayList<Object>();
        Collections.addAll(args, owner.tenantId(), owner.spaceId(), owner.userId());
        for (var key : keys) Collections.addAll(args, key.kind(), key.id());
        for (var row : ResourceHeads.owned(c, keys.size(), args))
            out.put(new ResourceKey(text(row, "kind"), text(row, "id")), resourceBody(row));
        return out;
    }

    public JsonNode get(Accounts.Actor a, String kind, String id) throws Exception {
        return db.read(c -> {
            var item = get(c, a, kind, id, null, false);
            if (kind.equals("prompt") && item instanceof ObjectNode prompt) {
                prompt.put("canEdit", a.role().equals("admin")
                        || a.userId().equals(item.path("createdByUserId").asText())
                        || io.agentstudio.platform.identity.RoleAccess.canEditPrompt(c, a, id));
            }
            return publicView(kind, item);
        });
    }

    public List<JsonNode> list(Accounts.Actor a, String kind) throws Exception {
        return db.read(
                c -> {
                    var args = new ArrayList<Object>(List.of(kind, a.tenantId(), a.spaceId()));
                    if (!shared(kind)) args.add(a.userId());
                    var rows = ResourceHeads.list(c, args, shared(kind));
                    var out = new ArrayList<JsonNode>();
                    for (var row : rows) out.add(resourceView(kind, listBody(row), true));
                    return out;
                });
    }

    static JsonNode listItem(String kind, Map<String, Object> row) throws Exception {
        return publicView(kind, listBody(row));
    }

    private static ObjectNode listBody(Map<String, Object> row) throws Exception {
        ObjectNode body = (ObjectNode) ConfigurationStore.JSON.readTree(text(row, "body_json"));
        if ("api-key".equals(row.get("kind"))) body.put("requestsPerSecond", apiKeyRate(row));
        body.put("id", text(row, "id"))
                .put("versionId", text(row, "version_id"))
                .put("revision", number(row, "revision"))
                .put("createdByUserId", text(row, "owner_id"))
                .put("createdAt", java.time.Instant.ofEpochMilli(number(row, "created_at")).toString())
                .put("updatedAt", java.time.Instant.ofEpochMilli(number(row, "version_time")).toString());
        return body;
    }

    public static int apiKeyRate(Map<String, Object> row) {
        if (row.get("api_key_requests_per_second") == null) return DEFAULT_API_KEY_REQUESTS_PER_SECOND;
        long rate = number(row, "api_key_requests_per_second");
        if (rate < 1 || rate > Integer.MAX_VALUE) throw fail(503, "INVALID_KEY_RATE_LIMIT");
        return (int) rate;
    }

    public Map<String, List<JsonNode>> privateLists(WorkspaceScope scope, String... kinds) throws Exception {
        return db.read(c -> privateLists(c, scope, kinds));
    }

    Map<String, List<JsonNode>> privateLists(Connection c, WorkspaceScope scope, String... kinds)
            throws Exception {
        var lists = new LinkedHashMap<String, List<JsonNode>>();
        for (String kind : kinds) {
            if (shared(kind))
                throw new IllegalArgumentException("Shared resource requires its own visibility predicate");
            lists.put(kind, new ArrayList<>());
        }
        long now = System.currentTimeMillis();
        var args = new ArrayList<Object>();
        String authority = scope.authority(args, now);
        Collections.addAll(args, kinds);
        var records = ResourceHeads.privateLists(c, authority, args, kinds.length);
        scope.verify(c, records, now);
        for (var row : records)
            if (row.get("id") != null) {
                String kind = text(row, "kind");
                lists.get(kind).add(listItem(kind, row));
            }
        return lists;
    }

    public static JsonNode publicView(String kind, JsonNode original) {
        return resourceView(kind, original, false);
    }

    private static JsonNode resourceView(String kind, JsonNode original, boolean runtime) {
        if ("api-key".equals(kind)) {
            var safe = ConfigurationStore.JSON.createObjectNode().put("mask", CredentialProtection.MASK);
            for (String field : List.of("id", "versionId", "revision", "createdByUserId", "createdAt",
                    "updatedAt", "name", "requestsPerSecond", "expiresAt", "revokedAt", "lastUsedAt"))
                if (original.has(field) && original.get(field).isValueNode())
                    safe.set(field, original.get(field));
            var applications = safe.putArray("applicationIds");
            for (var application : original.path("applicationIds")) {
                if (!application.isTextual() || !application.textValue().matches("[A-Za-z0-9_-]{1,64}"))
                    throw fail(503, "INVALID_KEY_GRANT");
                applications.add(application.textValue());
            }
            return safe;
        }
        if (CredentialProtection.protects(kind)) {
            var safe = ConfigurationStore.JSON.createObjectNode().put("mask", CredentialProtection.MASK);
            for (String field : List.of("id", "versionId", "revision", "createdByUserId", "createdAt",
                    "updatedAt", "providerId", "name", "alias", "enabled", "revoked"))
                if (original.has(field) && original.path(field).isValueNode())
                    safe.set(field, original.get(field));
            return safe;
        }
        ObjectNode v = original.deepCopy();
        v.remove(List.of("ciphertext", "secretHash"));
        if (kind.equals("deployment")) v.put("version", v.path("revision").asLong());
        if (kind.equals("prompt")) {
            v.put("currentVersion", v.path("revision").asLong());
            v.remove("usageCount");
        }
        if (kind.equals("agent-resource")) {
            v.put("currentRevision", v.path("revision").asLong());
            if ("skill".equals(v.path("type").textValue()) && !runtime) {
                v.remove(PromptAndAgentResources.SKILL_LABELS);
                if (v.path("manifest") instanceof ObjectNode manifest)
                    manifest.remove(PromptAndAgentResources.SKILL_LABELS);
            }
        }
        return v;
    }

    public static void lockTenant(Connection c, String tenantId) throws Exception {
        ResourceHeads.lockTenant(c, tenantId);
    }

    private static final Object WRITE_CONTEXT_TX_KEY = new Object();

    @SuppressWarnings("unchecked")
    public Map<String, Object> writeContext(Connection c, Accounts.Actor a) throws Exception {
        String actorKey =
                a.tenantId() + "|" + a.spaceId() + "|" + a.userId() + "|"
                        + (a.sessionHash() == null ? "" : a.sessionHash());
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            var cached = (Map<String, Map<String, Object>>)
                    TransactionSynchronizationManager.getResource(WRITE_CONTEXT_TX_KEY);
            if (cached != null && cached.containsKey(actorKey)) {
                return cached.get(actorKey);
            }
        }
        lockTenant(c, a.tenantId());
        Map<String, Object> current;
        if (a.sessionHash() != null && !a.sessionHash().isBlank()) {
            current = WorkspaceScope.lockSession(c, a);
        } else {
            current = ResourceHeads.member(c, a);
            if (current == null) throw fail(403, "WORKSPACE_FORBIDDEN");
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            var cached = (Map<String, Map<String, Object>>)
                    TransactionSynchronizationManager.getResource(WRITE_CONTEXT_TX_KEY);
            if (cached == null) {
                cached = new HashMap<>();
                TransactionSynchronizationManager.bindResource(WRITE_CONTEXT_TX_KEY, cached);
                TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override
                            public void afterCompletion(int status) {
                                TransactionSynchronizationManager.unbindResourceIfPossible(
                                        WRITE_CONTEXT_TX_KEY);
                            }
                        });
            }
            cached.put(actorKey, current);
        }
        return current;
    }

    /** All resource writers, including channel tickets, share this version and link transaction. */
    public void writeVersion(
            Connection c, String actor, String kind, String version, String resource, long revision, String encoded, long now)
            throws Exception {
        var scope = one(c, "SELECT tenant_id,space_id FROM studio_res_item_view WHERE id=? AND kind=?", resource, kind);
        if (scope == null) throw fail(409, "RESOURCE_SCOPE_MISSING");
        writeScopedVersion(c, text(scope, "tenant_id"), text(scope, "space_id"), actor, kind, version,
                resource, revision, ConfigurationStore.JSON.readTree(encoded), encoded, now);
    }

    /** The caller inserted or conditionally updated the scoped resource in this transaction. */
    public void writeChannelVersion(Connection c, WorkspacePrincipal owner, String actor, String kind,
            String resource, long revision, JsonNode body, long now) throws Exception {
        writeScopedVersion(c, owner.tenantId(), owner.workspaceId(), actor, kind, id(), resource,
                revision, body, json(body), now);
    }

    private String writeScopedVersion(
            Connection c, String tenant, String space, String actor, String kind, String version,
            String resource, long revision, JsonNode body, String encoded, long now)
            throws Exception {
        String contentHash = Passwords.digest(encoded);
        ResourceHeads.insertVersion(c, version, resource, revision, encoded, contentHash, now);
        io.agentstudio.platform.persistence.BusinessLinks.resource(
                c, db.schema, tenant, space, actor, version, resource,
                revision, kind, body, false);
        return contentHash;
    }

    public JsonNode save(
            Connection c, Accounts.Actor a, String kind, String id, JsonNode body, Long expected)
            throws Exception {
        if ("credential".equals(kind)) throw fail(400, "CREDENTIAL_WRITE_REQUIRED");
        return saveVersion(c, a, kind, id, body, expected, null);
    }

    /** Reuse the locked key on revocation without exposing credential material. */
    public JsonNode revokeApiKey(Connection c, Accounts.Actor owner, String id) throws Exception {
        writeContext(c, owner);
        var locked = (ObjectNode) get(c, owner, "api-key", id, null, true);
        if (!locked.path("revokedAt").isNull()) return publicView("api-key", locked);
        var body = locked.deepCopy();
        body.put("revokedAt", java.time.Instant.now().toString());
        strip(body);
        return publicView("api-key", saveVersion(c, owner, "api-key", id, body, null, null, locked));
    }

    public record ApiKeyEdit(String name, Set<String> applications, Integer expiresInDays) {}

    public static String apiKeyExpiry(int days) {
        return days == 0 ? null : java.time.Instant.now().plusSeconds(days * 86400L).toString();
    }

    public JsonNode updateApiKeyRate(Connection c, Accounts.Actor owner, String id, long expected, int limit)
            throws Exception {
        return updateApiKey(c, owner, id, expected, limit, null);
    }

    /** Only update the locked owner's grant, never accept credential material from the caller. */
    public JsonNode updateApiKey(Connection c, Accounts.Actor owner, String id, long expected,
            int limit, ApiKeyEdit edit) throws Exception {
        if (limit < 1 || expected < 1 || expected >= 9007199254740991L)
            throw fail(400, "INVALID_KEY_RATE_LIMIT");
        writeContext(c, owner);
        var row = resourceRow(c, owner, "api-key", id, null, true);
        var saved = resourceBody(row);
        boolean revoked = !saved.path("revokedAt").isNull();
        if (revoked && edit == null) throw fail(409, "API_KEY_INACTIVE");
        var expiry = saved.path("expiresAt");
        boolean renew = edit != null && edit.expiresInDays() != null;
        if (!revoked && !renew && !expiry.isNull()
                && !java.time.Instant.parse(expiry.asText()).isAfter(java.time.Instant.now()))
            throw fail(409, "API_KEY_INACTIVE");
        if (saved.path("revision").longValue() != expected) throw fail(409, "KEY_REVISION_CONFLICT");
        if (edit != null) {
            var apps = node(edit.applications());
            boolean changedScope = !apps.equals(saved.path("applicationIds"));
            // A revoked record retains its original grant even if an application was later deleted.
            if (revoked && changedScope) throw fail(409, "API_KEY_SCOPE_LOCKED");
            if (!revoked && !AgentKeyStore.ownsApplications(c, owner, edit.applications()))
                throw fail(404, "AGENT_NOT_FOUND");
            if (renew || !edit.name().equals(saved.path("name").asText()) || changedScope) {
                var body = saved.deepCopy();
                strip(body);
                body.put("name", edit.name()).put("requestsPerSecond", limit);
                if (changedScope) body.set("applicationIds", apps);
                if (renew) body.put("expiresAt", apiKeyExpiry(edit.expiresInDays()));
                return publicView("api-key", saveVersion(c, owner, "api-key", id, body, expected, null, saved));
            }
        }
        // A rate-only change reuses the immutable authorization root, keeping current streams valid.
        long revision = expected + 1;
        String version = id();
        long now = System.currentTimeMillis();
        if (!AgentKeyStore.advanceRate(c, owner, id, expected, limit, version, now, row))
            throw fail(409, "KEY_REVISION_CONFLICT");
        saved.put("requestsPerSecond", limit).put("revision", revision).put("versionId", version)
                .put("updatedAt", java.time.Instant.ofEpochMilli(now).toString());
        io.agentstudio.platform.persistence.BusinessLinks.resource(c, db.schema, owner.tenantId(), owner.spaceId(),
                owner.userId(), version, id, revision, "api-key", saved, false);
        audit(c, owner, "api-key.rate-updated", id);
        return publicView("api-key", saved);
    }

    JsonNode saveVersion(
            Connection c, Accounts.Actor a, String kind, String id, JsonNode body, Long expected, String secret)
            throws Exception {
        return saveVersion(c, a, kind, id, body, expected, secret, null);
    }

    private JsonNode saveVersion(Connection c, Accounts.Actor a, String kind, String id, JsonNode body,
            Long expected, String secret, JsonNode locked) throws Exception {
        var current = writeContext(c, a);
        long revision = 1, now = System.currentTimeMillis();
        Integer apiKeyLimit = null;
        if ("api-key".equals(kind)) {
            if (body.has("secret") || !body.path("secretHash").asText().matches("[a-f0-9]{64}"))
                throw fail(400, "INVALID_API_KEY_DIGEST");
            var keyBody = (ObjectNode) body.deepCopy();
            var limit = keyBody.remove("requestsPerSecond");
            if (limit != null && (!limit.isIntegralNumber() || !limit.canConvertToInt() || limit.intValue() < 1))
                throw fail(400, "INVALID_KEY_RATE_LIMIT");
            apiKeyLimit = limit == null ? DEFAULT_API_KEY_REQUESTS_PER_SECOND : limit.intValue();
            body = keyBody.put("mask", CredentialProtection.MASK);
        }
        String createdAt;
        String ownerId = a.userId();
        if (id == null) {
            id = id();
            createdAt = java.time.Instant.ofEpochMilli(now).toString();
            ResourceHeads.insert(c, a, kind, id, now, apiKeyLimit);
        } else {
            var old = locked != null ? locked : get(c, a, kind, id, null, true);
            ownerId = old.path("createdByUserId").asText(a.userId());
            createdAt = old.path("createdAt").asText();
            if (shared(kind)
                    && !text(current, "space_role").equals("admin")
                    && !ownerId.equals(a.userId())
                    && !(kind.equals("prompt")
                            && io.agentstudio.platform.identity.RoleAccess.canEditPrompt(c, a, id)))
                throw fail(403, "RESOURCE_OWNER_REQUIRED");
            revision = old.path("revision").asLong() + 1;
            if (expected != null && expected != revision - 1)
                throw fail(409, "RESOURCE_VERSION_CONFLICT");
            if (apiKeyLimit != null) {
                if (!AgentKeyStore.advance(c, a, id, revision - 1, apiKeyLimit))
                    throw fail(409, "KEY_REVISION_CONFLICT");
            } else if (!ResourceHeads.advance(c, a, kind, ownerId, id, revision)) {
                throw fail(409, "RESOURCE_VERSION_CONFLICT");
            }
        }
        String version = id();
        if (CredentialProtection.protects(kind)) {
            if (secret == null && revision > 1) {
                var previous = get(c, a, kind, id, revision - 1, false);
                secret = protection.open(a, kind, previous, body.path("providerId").asText());
            }
            if (secret == null) throw fail(400, "CREDENTIAL_WRITE_REQUIRED");
            body = protection.seal(a, kind, body, id, revision, version, secret);
        }
        String encoded = json(body);
        JsonNode storedBody = ConfigurationStore.JSON.readTree(encoded);
        String contentHash = writeScopedVersion(c, a.tenantId(), a.spaceId(), a.userId(),
                kind, version, id, revision, storedBody, encoded, now);
        audit(c, a, kind + ".saved", id);
        ObjectNode out = (ObjectNode) storedBody.deepCopy();
        if (apiKeyLimit != null) out.put("requestsPerSecond", apiKeyLimit);
        out.put("id", id)
                .put("versionId", version)
                .put("revision", revision)
                .put("createdByUserId", ownerId)
                .put("createdAt", createdAt)
                .put("updatedAt", java.time.Instant.ofEpochMilli(now).toString())
                .put("contentHash", contentHash);
        return out;
    }

    public JsonNode createCredential(Connection c, Accounts.Actor a, String provider, String alias, String secret)
            throws Exception {
        var metadata = ConfigurationStore.JSON.createObjectNode()
                .put("providerId", provider).put("alias", alias)
                .put("enabled", true).put("revoked", false);
        return saveVersion(c, a, "credential", null, metadata, null, secret);
    }

    public String modelSecret(Accounts.Actor owner, JsonNode fixed, String provider) {
        if (!fixed.path("enabled").asBoolean() || fixed.path("revoked").asBoolean())
            throw fail(403, "CREDENTIAL_UNAVAILABLE");
        return protection.open(owner, "credential", fixed, provider);
    }

    static boolean sameOrigin(String first, String second) {
        return ModelResourceService.sameOrigin(first, second);
    }

    public static void strip(ObjectNode b) {
        b.remove(List.of("id", "versionId", "revision", "createdByUserId", "createdAt", "updatedAt",
                "contentHash", "currentVersion", "usageCount"));
    }

    public Object versions(Accounts.Actor a, String kind, String id) throws Exception {
        return db.read(
                c -> {
                    var resource = get(c, a, kind, id, null, false);
                    var out = new ArrayList<JsonNode>();
                    for (var r :
                            rows(
                                    c,
                                    "SELECT id,revision,body_json,created_at FROM"
                                        + " studio_res_version_view WHERE resource_id=? ORDER BY"
                                        + " revision DESC",
                                    id)) {
                        var v = (ObjectNode) ConfigurationStore.JSON.readTree(text(r, "body_json"));
                        long revision = number(r, "revision");
                        v.put("id", id)
                                .put("versionId", text(r, "id"))
                                .put("revision", revision)
                                .put("version", revision)
                                .put("createdByUserId", resource.path("createdByUserId").asText())
                                .put("createdAt", java.time.Instant.ofEpochMilli(number(r, "created_at")).toString());
                        out.add(publicView(kind, v));
                    }
                    return Map.of("items", out);
                });
    }

    public Object delete(Accounts.Actor a, String kind, String id) throws Exception {
        return db.tx(
                c -> {
                    writeContext(c, a);
                    // Any current member may delete a shared prompt. Private rows stay owner-scoped.
                    resourceRow(c, a, kind, id, null, true);
                    update(c, "UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?", id);
                    audit(c, a, kind + ".deleted", id);
                    return Map.of("ok", true);
                });
    }

    public JsonNode provider(Accounts.Actor a, String id, JsonNode input) throws Exception {
        return modelResources.provider(a, id, input);
    }

    public Object customConnection(Accounts.Actor a, JsonNode input) throws Exception {
        return modelResources.customConnection(a, input);
    }

    public JsonNode credential(Accounts.Actor a, String id, JsonNode input) throws Exception {
        return modelResources.credential(a, id, input);
    }

    public static ObjectNode enrichDeployment(JsonNode deployment, JsonNode provider, JsonNode credential) {
        return ModelResourceService.enrichDeployment(deployment, provider, credential);
    }

    public List<JsonNode> listDeployments(WorkspaceScope scope) throws Exception {
        return modelResources.listDeployments(scope);
    }

    public JsonNode createModel(Accounts.Actor a, JsonNode input) throws Exception {
        return modelResources.createModel(a, input);
    }

    public JsonNode updateModel(Accounts.Actor a, String id, JsonNode input) throws Exception {
        return modelResources.updateModel(a, id, input);
    }

    public Object deleteModel(Accounts.Actor a, String id) throws Exception {
        return modelResources.deleteModel(a, id);
    }

    public Object checkDeployment(Accounts.Actor a, JsonNode body) throws Exception {
        return modelResources.checkDeployment(a, body);
    }

    public JsonNode deployment(Accounts.Actor a, String id, JsonNode input) throws Exception {
        return modelResources.deployment(a, id, input);
    }

    public Object parameterSettings(Accounts.Actor a, String id, String operation) throws Exception {
        return modelResources.parameterSettings(a, id, operation, null);
    }

    public Object parameterSettings(Accounts.Actor a, String id, String operation, String parameterBase)
            throws Exception {
        return modelResources.parameterSettings(a, id, operation, parameterBase);
    }

    public Object parameterDefaults(Accounts.Actor a, String id, JsonNode input) throws Exception {
        return modelResources.parameterDefaults(a, id, input);
    }

    public Object modelOptions(WorkspaceScope scope) throws Exception {
        return modelResources.modelOptions(scope);
    }

    public JsonNode prompt(Accounts.Actor a, String id, JsonNode input) throws Exception {
        return promptAndAgentResources.prompt(a, id, input);
    }

    static boolean legacySkillFlagsAllowed(JsonNode value) {
        return PromptAndAgentResources.legacySkillFlagsAllowed(value);
    }

    static ObjectNode inlineSkillManifest(JsonNode m) {
        return PromptAndAgentResources.inlineSkillManifest(m);
    }

    public JsonNode agentResource(Accounts.Actor a, JsonNode body) throws Exception {
        return promptAndAgentResources.agentResource(a, body);
    }
}
