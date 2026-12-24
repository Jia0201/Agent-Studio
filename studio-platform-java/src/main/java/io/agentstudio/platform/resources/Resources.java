package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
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
    static final List<String> MODEL_URL_SUFFIXES = ModelResourceService.MODEL_URL_SUFFIXES;

    public final Jdbc db;
    private final byte[] key;
    final CredentialProtection protection = new CredentialProtection(this);
    private final ModelResourceService modelResources = new ModelResourceService(this);
    private final PromptAndAgentResources promptAndAgentResources = new PromptAndAgentResources(this);
    public final Set<String> testEndpoints;
    public final JsonNode catalog;
    private final Map<String, ContractValidator> validators = new HashMap<>();
    private final Set<String> modelOrigins;
    public final SessionMode sessionMode;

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

    private static final String RESOURCE_VERSION =
            "SELECT r.id,r.tenant_id,r.space_id,r.owner_id,r.kind,r.revision,r.deleted,r.created_at,"
                    + "v.id AS version_id,v.body_json,v.created_at AS version_time,v.content_hash"
                    + " FROM studio_res_item_view r JOIN studio_res_version_view v"
                    + " ON v.resource_id=r.id AND v.revision=";

    public JsonNode get(
            Connection c, Accounts.Actor a, String kind, String id, Long revision, boolean lock)
            throws Exception {
        var r =
                one(
                        c,
                        RESOURCE_VERSION
                                + (revision == null ? "r.revision" : "?")
                                + " WHERE r.id=? AND r.kind=? AND r.tenant_id=? AND r.space_id=?"
                                + " AND r.deleted=FALSE"
                                + (shared(kind) ? "" : " AND r.owner_id=?")
                                + (lock ? " FOR UPDATE" : ""),
                        args(revision, id, kind, a));
        if (r == null) throw fail(404, "RESOURCE_NOT_FOUND");
        var resource = resourceBody(r).put("id", id);
        if (revision != null) resource.put("revision", revision.longValue());
        return resource;
    }

    private static ObjectNode resourceBody(Map<String, Object> row) throws Exception {
        return listBody(row).put("contentHash", text(row, "content_hash"));
    }

    record ResourceKey(String kind, String id) {}

    Map<ResourceKey, JsonNode> currentOwned(
            Connection c, Accounts.Actor owner, Set<ResourceKey> keys) throws Exception {
        var out = new HashMap<ResourceKey, JsonNode>();
        if (keys.isEmpty()) return out;
        var args = new ArrayList<Object>();
        Collections.addAll(args, owner.tenantId(), owner.spaceId(), owner.userId());
        for (var key : keys) Collections.addAll(args, key.kind(), key.id());
        String sql = RESOURCE_VERSION + "r.revision"
                + " WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.deleted=FALSE"
                + " AND (r.kind,r.id) IN (" + String.join(",", Collections.nCopies(keys.size(), "(?,?)")) + ")";
        for (var row : rows(c, sql, args.toArray()))
            out.put(new ResourceKey(text(row, "kind"), text(row, "id")), resourceBody(row));
        return out;
    }

    private Object[] args(Long rev, String id, String kind, Accounts.Actor a) {
        var list = new ArrayList<Object>();
        if (rev != null) list.add(rev);
        Collections.addAll(list, id, kind, a.tenantId(), a.spaceId());
        if (!shared(kind)) list.add(a.userId());
        return list.toArray();
    }

    public JsonNode get(Accounts.Actor a, String kind, String id) throws Exception {
        return db.read(c -> publicView(kind, get(c, a, kind, id, null, false)));
    }

    public List<JsonNode> list(Accounts.Actor a, String kind) throws Exception {
        return db.read(
                c -> {
                    var args = new ArrayList<Object>(List.of(kind, a.tenantId(), a.spaceId()));
                    if (!shared(kind)) args.add(a.userId());
                    var rows =
                            rows(
                                    c,
                                    "SELECT"
                                        + " r.id,r.tenant_id,r.space_id,r.owner_id,r.kind,r.revision,r.deleted,r.created_at,v.id"
                                        + " AS version_id,v.body_json,v.created_at AS version_time"
                                        + " FROM studio_res_item_view r JOIN"
                                        + " studio_res_version_view v ON v.resource_id=r.id AND"
                                        + " v.revision=r.revision WHERE r.kind=? AND r.tenant_id=?"
                                        + " AND r.space_id=? AND r.deleted=FALSE"
                                            + (shared(kind) ? "" : " AND r.owner_id=?")
                                            + " ORDER BY r.created_at,r.id",
                                    args.toArray());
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
        body.put("id", text(row, "id"))
                .put("versionId", text(row, "version_id"))
                .put("revision", number(row, "revision"))
                .put("createdByUserId", text(row, "owner_id"))
                .put("createdAt", java.time.Instant.ofEpochMilli(number(row, "created_at")).toString())
                .put("updatedAt", java.time.Instant.ofEpochMilli(number(row, "version_time")).toString());
        return body;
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
        String sql =
                "SELECT"
                    + " sc.last_seen,r.kind,r.id,r.owner_id,r.created_at,r.revision,v.id"
                    + " AS version_id,v.body_json,v.created_at AS version_time FROM ("
                        + authority
                        + ") sc LEFT JOIN (studio_res_item_view r JOIN"
                        + " studio_res_version_view v ON v.resource_id=r.id AND"
                        + " v.revision=r.revision) ON r.tenant_id=sc.tenant_id AND"
                        + " r.space_id=sc.space_id AND r.owner_id=sc.user_id AND"
                        + " r.deleted=FALSE AND r.kind IN ("
                        + String.join(",", Collections.nCopies(kinds.length, "?"))
                        + ") ORDER BY r.created_at,r.id";
        var records = rows(c, sql, args.toArray());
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
        if ("api-key".equals(kind)) {
            v.remove("secret");
            v.put("mask", CredentialProtection.MASK);
        }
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
        one(c, "SELECT id FROM studio_org_tenant WHERE tenant_id=? FOR UPDATE", a.tenantId());
        Map<String, Object> current;
        if (a.sessionHash() != null && !a.sessionHash().isBlank()) {
            current = WorkspaceScope.lockSession(c, a);
        } else {
            current = one(c, Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?",
                    a.userId(), a.spaceId(), a.tenantId());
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
        String contentHash = Passwords.digest(encoded);
        update(
                c,
                "INSERT INTO studio_res_version_view"
                    + " (id,resource_id,revision,body_json,content_hash,created_at) VALUES"
                    + " (?,?,?,?,?,?)",
                version,
                resource,
                revision,
                Jdbc.document(c, encoded),
                contentHash,
                now);
        var scope = one(c, "SELECT tenant_id,space_id FROM studio_res_item_view WHERE id=? AND kind=?", resource, kind);
        if (scope == null) throw fail(409, "RESOURCE_SCOPE_MISSING");
        io.agentstudio.platform.persistence.BusinessLinks.resource(
                c, db.schema, text(scope, "tenant_id"), text(scope, "space_id"), actor, version, resource,
                revision, kind, ConfigurationStore.JSON.readTree(encoded), false);
    }

    private String writeScopedVersion(
            Connection c, Accounts.Actor a, String kind, String version, String resource, long revision,
            JsonNode body, String encoded, long now)
            throws Exception {
        String contentHash = Passwords.digest(encoded);
        update(
                c,
                "INSERT INTO studio_res_version_view"
                    + " (id,resource_id,revision,body_json,content_hash,created_at) VALUES"
                    + " (?,?,?,?,?,?)",
                version,
                resource,
                revision,
                Jdbc.document(c, encoded),
                contentHash,
                now);
        io.agentstudio.platform.persistence.BusinessLinks.resource(
                c, db.schema, a.tenantId(), a.spaceId(), a.userId(), version, resource,
                revision, kind, body, false);
        return contentHash;
    }

    public JsonNode save(
            Connection c, Accounts.Actor a, String kind, String id, JsonNode body, Long expected)
            throws Exception {
        if ("credential".equals(kind)) throw fail(400, "CREDENTIAL_WRITE_REQUIRED");
        return saveVersion(c, a, kind, id, body, expected, null);
    }

    JsonNode saveVersion(
            Connection c, Accounts.Actor a, String kind, String id, JsonNode body, Long expected, String secret)
            throws Exception {
        var current = writeContext(c, a);
        long revision = 1, now = System.currentTimeMillis();
        String createdAt;
        String ownerId = a.userId();
        if (id == null) {
            id = id();
            createdAt = java.time.Instant.ofEpochMilli(now).toString();
            update(
                    c,
                    "INSERT INTO studio_res_item_view"
                        + " (id,tenant_id,space_id,owner_id,kind,revision,deleted,created_at)"
                        + " VALUES (?,?,?,?,?,1,FALSE,?)",
                    id, a.tenantId(), a.spaceId(), a.userId(), kind, now);
        } else {
            var old = get(c, a, kind, id, null, true);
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
            update(c, "UPDATE studio_res_item_view SET revision=? WHERE id=?", revision, id);
        }
        String version = id();
        if ("api-key".equals(kind)) {
            if (body.has("secret") || !body.path("secretHash").asText().matches("[a-f0-9]{64}"))
                throw fail(400, "INVALID_API_KEY_DIGEST");
            body = ((ObjectNode) body.deepCopy()).put("mask", CredentialProtection.MASK);
        }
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
        String contentHash = writeScopedVersion(c, a, kind, version, id, revision, storedBody, encoded, now);
        audit(c, a, kind + ".saved", id);
        ObjectNode out = (ObjectNode) storedBody.deepCopy();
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
                    var current = writeContext(c, a);
                    var old = get(c, a, kind, id, null, true);
                    if (shared(kind)
                            && !text(current, "space_role").equals("admin")
                            && !old.path("createdByUserId").asText().equals(a.userId()))
                        throw fail(403, "RESOURCE_OWNER_REQUIRED");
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
