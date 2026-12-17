package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.parameters.ModelParameters;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.*;

import javax.crypto.Cipher;
import javax.crypto.spec.*;

/** Platform resource authority. Credentials are encrypted per immutable resource version. */
public final class Resources {
    public final Jdbc db;
    private final byte[] key;
    final CredentialProtection protection = new CredentialProtection(this);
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

    public Resources(Jdbc db, byte[] key, Set<String> testEndpoints, Set<String> modelOrigins,
            SessionMode sessionMode) throws Exception {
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
                + Base64.getEncoder()
                        .encodeToString(c.doFinal(secret.getBytes(StandardCharsets.UTF_8)));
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
        var r =
                one(
                        c,
                        "SELECT"
                            + " r.id,r.tenant_id,r.space_id,r.owner_id,r.kind,r.revision,r.deleted,r.created_at,v.id"
                            + " AS version_id,v.body_json,v.created_at AS"
                            + " version_time,v.content_hash FROM studio_res_item_view r JOIN"
                            + " studio_res_version_view v ON v.resource_id=r.id AND v.revision="
                                + (revision == null ? "r.revision" : "?")
                                + " WHERE r.id=? AND r.kind=? AND r.tenant_id=? AND r.space_id=?"
                                + " AND r.deleted=FALSE"
                                + (shared(kind) ? "" : " AND r.owner_id=?")
                                + (lock ? " FOR UPDATE" : ""),
                        args(revision, id, kind, a));
        if (r == null) throw fail(404, "RESOURCE_NOT_FOUND");
        var out = (ObjectNode) ConfigurationStore.JSON.readTree(text(r, "body_json"));
        out.put("id", id)
                .put("versionId", text(r, "version_id"))
                .put("revision", revision == null ? number(r, "revision") : revision)
                .put("createdByUserId", text(r, "owner_id"))
                .put(
                        "createdAt",
                        java.time.Instant.ofEpochMilli(number(r, "created_at")).toString())
                .put(
                        "updatedAt",
                        java.time.Instant.ofEpochMilli(number(r, "version_time")).toString())
                .put("contentHash", text(r, "content_hash"));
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
                    for (var row : rows) out.add(listItem(kind, row));
                    return out;
                });
    }

    static JsonNode listItem(String kind, Map<String, Object> row) throws Exception {
        ObjectNode body = (ObjectNode) ConfigurationStore.JSON.readTree(text(row, "body_json"));
        body.put("id", text(row, "id"))
                .put("versionId", text(row, "version_id"))
                .put("revision", number(row, "revision"))
                .put("createdByUserId", text(row, "owner_id"))
                .put(
                        "createdAt",
                        java.time.Instant.ofEpochMilli(number(row, "created_at")).toString())
                .put(
                        "updatedAt",
                        java.time.Instant.ofEpochMilli(number(row, "version_time")).toString());
        return publicView(kind, body);
    }

    public Map<String, List<JsonNode>> privateLists(WorkspaceScope scope, String... kinds)
            throws Exception {
        var lists = new LinkedHashMap<String, List<JsonNode>>();
        for (String kind : kinds) {
            if (shared(kind))
                throw new IllegalArgumentException(
                        "Shared resource requires its own visibility predicate");
            lists.put(kind, new ArrayList<>());
        }
        return db.read(
                c -> {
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
                });
    }

    public static JsonNode publicView(String kind, JsonNode original) {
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
        if (kind.equals("deployment")) {
            v.put("version", v.path("revision").asLong());
        }
        if (kind.equals("prompt")) {
            v.put("currentVersion", v.path("revision").asLong());
            v.remove("usageCount");
        }
        if (kind.equals("agent-resource")) v.put("currentRevision", v.path("revision").asLong());
        return v;
    }

    public Map<String, Object> writeContext(Connection c, Accounts.Actor a) throws Exception {
        one(c, "SELECT id FROM studio_org_tenant WHERE tenant_id=? FOR UPDATE", a.tenantId());
        if (a.sessionHash() != null && !a.sessionHash().isBlank())
            return WorkspaceScope.lockSession(c, a);
        var current = one(c, Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?",
                a.userId(), a.spaceId(), a.tenantId());
        if (current == null) throw fail(403, "WORKSPACE_FORBIDDEN");
        return current;
    }

    /** All resource writers, including channel tickets, share this version and link transaction. */
    public void writeVersion(
            Connection c,
            String actor,
            String kind,
            String version,
            String resource,
            long revision,
            String encoded,
            long now)
            throws Exception {
        update(
                c,
                "INSERT INTO studio_res_version_view"
                    + " (id,resource_id,revision,body_json,content_hash,created_at) VALUES"
                    + " (?,?,?,?,?,?)",
                version,
                resource,
                revision,
                io.agentstudio.platform.persistence.Jdbc.document(c,encoded),
                Passwords.digest(encoded),
                now);
        var scope =
                one(
                        c,
                        "SELECT tenant_id,space_id FROM studio_res_item_view WHERE id=? AND"
                            + " kind=?",
                        resource,
                        kind);
        if (scope == null) throw fail(409, "RESOURCE_SCOPE_MISSING");
        io.agentstudio.platform.persistence.BusinessLinks.resource(
                c,
                text(scope, "tenant_id"),
                text(scope, "space_id"),
                actor,
                version,
                resource,
                revision,
                kind,
                ConfigurationStore.JSON.readTree(encoded),
                false);
    }

    public JsonNode save(
            Connection c, Accounts.Actor a, String kind, String id, JsonNode body, Long expected)
            throws Exception {
        if ("credential".equals(kind)) throw fail(400, "CREDENTIAL_WRITE_REQUIRED");
        return saveVersion(c, a, kind, id, body, expected, null);
    }

    JsonNode saveVersion(
            Connection c, Accounts.Actor a, String kind, String id, JsonNode body,
            Long expected, String secret) throws Exception {
        var current = writeContext(c, a);
        long revision = 1, now = System.currentTimeMillis();
        if (id == null) {
            id = id();
            update(
                    c,
                    "INSERT INTO studio_res_item_view"
                        + " (id,tenant_id,space_id,owner_id,kind,revision,deleted,created_at)"
                        + " VALUES (?,?,?,?,?,1,FALSE,?)",
                    id,
                    a.tenantId(),
                    a.spaceId(),
                    a.userId(),
                    kind,
                    now);
        } else {
            var old = get(c, a, kind, id, null, true);
            if (shared(kind)
                    && !text(current, "space_role").equals("admin")
                    && !old.path("createdByUserId").asText().equals(a.userId())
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
        writeVersion(c, a.userId(), kind, version, id, revision, encoded, now);
        audit(c, a, kind + ".saved", id);
        return get(c, a, kind, id, null, false);
    }

    public JsonNode provider(Accounts.Actor a, String id, JsonNode input) throws Exception {
        validate("provider", input);
        modelEndpoint(input.path("baseUrl").asText());
        if (input.path("protocol").asText().equals("mock"))
            throw fail(400, "MOCK_PROTOCOL_DISABLED");
        return db.tx(
                c -> {
                    writeContext(c, a);
                    if (id != null) {
                        var old = get(c, a, "provider", id, null, true);
                        if (!sameOrigin(old.path("baseUrl").asText(), input.path("baseUrl").asText()))
                            throw fail(409, "NEW_PROVIDER_REQUIRED");
                        if (!old.path("protocol").equals(input.path("protocol")))
                            throw fail(400, "PROTOCOL_IMMUTABLE");
                        if (old.has("catalogProviderId"))
                            throw fail(409, "CATALOG_CONNECTION_MANAGED");
                    }
                    var b = (ObjectNode) input.deepCopy();
                    b.put("origin", "custom");
                    return publicView("provider", save(c, a, "provider", id, b, null));
                });
    }

    public Object customConnection(Accounts.Actor a, JsonNode input) throws Exception {
        fields(input, "name", "protocol", "baseUrl", "credentialAlias", "apiKey");
        var p = ConfigurationStore.JSON.createObjectNode();
        for (String f : List.of("name", "protocol", "baseUrl")) p.set(f, input.path(f));
        validate("provider", p);
        modelEndpoint(p.path("baseUrl").asText());
        String alias = required(input, "credentialAlias", 80),
                secret = secret(input, "apiKey", 8192);
        CredentialProtection.validate("credential", secret, alias, p.path("name").asText(), p.path("baseUrl").asText());
        if (p.path("protocol").asText().equals("mock")) throw fail(400, "MOCK_PROTOCOL_DISABLED");
        return db.tx(
                c -> {
                    p.put("origin", "custom");
                    var provider = save(c, a, "provider", null, p, null);
                    var saved = createCredential(c, a, provider.path("id").asText(), alias, secret);
                    return Map.of(
                            "providerId",
                            provider.path("id").asText(),
                            "credentialId",
                            saved.path("id").asText());
                });
    }

    public JsonNode createCredential(Connection c, Accounts.Actor a, String provider,
            String alias, String secret) throws Exception {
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
        var left = URI.create(first);
        var right = URI.create(second);
        return left.getScheme().equalsIgnoreCase(right.getScheme())
                && left.getHost().equalsIgnoreCase(right.getHost())
                && left.getPort() == right.getPort();
    }

    public JsonNode credential(Accounts.Actor a, String id, JsonNode input) throws Exception {
        return db.tx(
                c -> {
                    writeContext(c, a);
                    ObjectNode b;
                    if (id == null) {
                        validate("credential", input);
                        get(c, a, "provider", input.path("providerId").asText(), null, false);
                        return publicView("credential", createCredential(c, a,
                                input.path("providerId").asText(), input.path("alias").asText(),
                                input.path("secret").asText()));
                    } else {
                        fields(input, "enabled", "revoke", "secret");
                        b = (ObjectNode) get(c, a, "credential", id, null, true);
                        if (b.path("revoked").asBoolean()) throw fail(409, "CREDENTIAL_REVOKED");
                        if (input.has("enabled")) {
                            if (!input.path("enabled").isBoolean())
                                throw fail(400, "INVALID_ENABLED");
                            b.set("enabled", input.get("enabled"));
                        }
                        if (input.has("revoke") && !input.get("revoke").isBoolean())
                            throw fail(400, "INVALID_REVOKE");
                        if (input.path("revoke").asBoolean()) {
                            b.put("revoked", true).put("enabled", false);
                        }
                        strip(b);
                    }
                    return publicView("credential", saveVersion(c, a, "credential", id, b, null,
                            input.has("secret") ? secret(input, "secret", 8192) : null));
                });
    }

    public static void strip(ObjectNode b) {
        b.remove(
                List.of(
                        "id",
                        "versionId",
                        "revision",
                        "createdByUserId",
                        "createdAt",
                        "updatedAt",
                        "contentHash",
                        "currentVersion",
                        "usageCount"));
    }

    private void validateEndpoints(JsonNode body) {
        for (JsonNode endpoint : body.path("endpointConfig")) {
            String mode = endpoint.path("addressMode").asText("inherit");
            if (mode.equals("model-base") && !endpoint.hasNonNull("baseUrlOverride")
                    || mode.equals("full-url") && !endpoint.hasNonNull("requestUrl"))
                throw fail(400, "MODEL_ENDPOINT_REQUIRED");
            for (String field : List.of("statusUrlTemplate", "cancelUrlTemplate"))
                if (endpoint.has(field)) {
                    String v = endpoint.path(field).asText();
                    if (v.indexOf("{taskId}") < 0
                            || v.indexOf("{taskId}") != v.lastIndexOf("{taskId}")
                            || v.replace("{taskId}", "").contains("{"))
                        throw fail(400, "INVALID_TASK_URL_TEMPLATE");
                }
            for (String key :
                    List.of(
                            "baseUrl",
                            "baseUrlOverride",
                            "requestUrl",
                            "statusUrlTemplate",
                            "cancelUrlTemplate",
                            "resultUrlTemplate"))
                if (endpoint.has(key))
                    modelEndpoint(endpoint.path(key).asText().replace("{taskId}", "test-task"));
        }
    }

    private void deploymentValid(Connection c, Accounts.Actor a, JsonNode body) throws Exception {
        validate("deployment", body);
        var provider = get(c, a, "provider", body.path("providerId").asText(), null, false);
        var cred = get(c, a, "credential", body.path("credentialId").asText(), null, false);
        if (!cred.path("providerId").equals(provider.path("id"))
                || !cred.path("enabled").asBoolean()
                || cred.path("revoked").asBoolean()) throw fail(400, "CREDENTIAL_UNAVAILABLE");
        validateEndpoints(body);
    }

    private static String effectiveBaseUrl(JsonNode deployment, JsonNode provider) {
        var chat = deployment.path("config").path("endpointConfig").path("chat");
        String mode = chat.path("addressMode").asText("inherit");
        if (mode.equals("model-base") && !chat.path("baseUrlOverride").asText().isBlank()) {
            return chat.path("baseUrlOverride").asText();
        }
        if (mode.equals("full-url") && !chat.path("requestUrl").asText().isBlank()) {
            String requestUrl = chat.path("requestUrl").asText();
            for (String suffix :
                    List.of(
                            "/chat/completions",
                            "/responses",
                            "/messages",
                            "/images/generations",
                            "/images/edits")) {
                if (requestUrl.endsWith(suffix)) {
                    return requestUrl.substring(0, requestUrl.length() - suffix.length());
                }
            }
        }
        return provider == null ? "" : provider.path("baseUrl").asText("");
    }

    public static ObjectNode enrichDeployment(
            JsonNode deployment, JsonNode provider, JsonNode credential) {
        ObjectNode out = (ObjectNode) publicView("deployment", deployment);
        boolean credActive =
                credential != null
                        && credential.path("enabled").asBoolean()
                        && !credential.path("revoked").asBoolean();
        boolean providerActive = provider != null && provider.path("enabled").asBoolean(true);
        out.put("protocol", provider == null ? "openai" : provider.path("protocol").asText("openai"));
        out.put("baseUrl", effectiveBaseUrl(deployment, provider));
        out.put("sourceName", provider == null ? "" : provider.path("name").asText(""));
        if (provider != null && provider.hasNonNull("catalogProviderId"))
            out.put("catalogProviderId", provider.path("catalogProviderId").asText());
        else out.putNull("catalogProviderId");
        out.put("apiKeyConfigured", credActive);
        out.put("apiKeyMask", credActive ? CredentialProtection.MASK : "");
        out.put("available", out.path("enabled").asBoolean(true) && providerActive && credActive);
        return out;
    }

    private String defaultDeploymentId(WorkspaceScope scope) throws Exception {
        return db.read(
                c -> {
                    long now = System.currentTimeMillis();
                    var args = new ArrayList<Object>();
                    String authority = scope.authority(args, now);
                    try {
                        var row =
                                one(
                                        c,
                                        "SELECT d.deployment_id FROM ("
                                                + authority
                                                + ") sc JOIN studio_user_model_default_view d ON"
                                                + " d.tenant_id=sc.tenant_id AND"
                                                + " d.space_id=sc.space_id AND"
                                                + " d.user_id=sc.user_id",
                                        args.toArray());
                        return row == null ? null : text(row, "deployment_id");
                    } catch (java.sql.SQLException e) {
                        if ("42S02".equals(e.getSQLState())
                                || e.getErrorCode() == 42102
                                || e.getErrorCode() == 42104) return null;
                        throw e;
                    }
                });
    }

    public List<JsonNode> listDeployments(WorkspaceScope scope) throws Exception {
        var lists = privateLists(scope, "provider", "credential", "deployment");
        String defaultId = defaultDeploymentId(scope);
        var providers = new HashMap<String, JsonNode>();
        for (var p : lists.get("provider")) providers.put(p.path("id").asText(), p);
        var credentials = new HashMap<String, JsonNode>();
        for (var cr : lists.get("credential")) credentials.put(cr.path("id").asText(), cr);
        var out = new ArrayList<JsonNode>();
        JsonNode defaultItem = null;
        for (var dep : lists.get("deployment")) {
            ObjectNode enriched =
                    enrichDeployment(
                            dep,
                            providers.get(dep.path("providerId").asText()),
                            credentials.get(dep.path("credentialId").asText()));
            if (defaultId != null
                    && defaultItem == null
                    && defaultId.equals(enriched.path("id").asText())) {
                defaultItem = enriched;
            } else {
                out.add(enriched);
            }
        }
        if (defaultItem != null) out.add(0, defaultItem);
        return out;
    }

    private int countOtherDeploymentRefs(
            Connection c, Accounts.Actor a, String field, String refId, String excludeId)
            throws Exception {
        var rows =
                rows(
                        c,
                        "SELECT r.id,v.body_json FROM studio_res_item_view r JOIN"
                            + " studio_res_version_view v ON v.resource_id=r.id AND"
                            + " v.revision=r.revision WHERE r.kind='deployment' AND r.tenant_id=?"
                            + " AND r.space_id=? AND r.owner_id=? AND r.deleted=FALSE",
                        a.tenantId(),
                        a.spaceId(),
                        a.userId());
        int count = 0;
        for (var row : rows) {
            if (text(row, "id").equals(excludeId)) continue;
            var body = ConfigurationStore.JSON.readTree(text(row, "body_json"));
            if (refId.equals(body.path(field).asText())) count++;
        }
        return count;
    }

    private void retireCredential(Connection c, Accounts.Actor a, String credId) throws Exception {
        var row =
                one(
                        c,
                        "SELECT id FROM studio_res_item_view WHERE id=? AND kind='credential'"
                            + " AND tenant_id=? AND space_id=? AND owner_id=? AND deleted=FALSE",
                        credId,
                        a.tenantId(),
                        a.spaceId(),
                        a.userId());
        if (row == null) return;
        var cred = (ObjectNode) get(c, a, "credential", credId, null, true);
        if (!cred.path("revoked").asBoolean()) {
            cred.put("revoked", true).put("enabled", false);
            strip(cred);
            saveVersion(c, a, "credential", credId, cred, null, null);
        }
        update(c, "UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?", credId);
        audit(c, a, "credential.deleted", credId);
    }

    private void retireProvider(Connection c, Accounts.Actor a, String providerId)
            throws Exception {
        var row =
                one(
                        c,
                        "SELECT id FROM studio_res_item_view WHERE id=? AND kind='provider'"
                            + " AND tenant_id=? AND space_id=? AND owner_id=? AND deleted=FALSE",
                        providerId,
                        a.tenantId(),
                        a.spaceId(),
                        a.userId());
        if (row == null) return;
        update(c, "UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?", providerId);
        audit(c, a, "provider.deleted", providerId);
    }

    public JsonNode createModel(Accounts.Actor a, JsonNode input) throws Exception {
        fields(
                input,
                "name",
                "model",
                "protocol",
                "baseUrl",
                "apiKey",
                "capabilities",
                "parameters",
                "endpointConfig");
        String name = required(input, "name", 80),
                model = required(input, "model", 160),
                protocol = required(input, "protocol", 32),
                baseUrl = required(input, "baseUrl", 500),
                apiKey = secret(input, "apiKey", 8192);
        var p =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("name", name)
                        .put("protocol", protocol)
                        .put("baseUrl", baseUrl);
        validate("provider", p);
        modelEndpoint(baseUrl);
        if (protocol.equals("mock")) throw fail(400, "MOCK_PROTOCOL_DISABLED");
        CredentialProtection.validate("credential", apiKey, name, baseUrl, model);
        return db.tx(
                c -> {
                    writeContext(c, a);
                    p.put("origin", "custom").put("enabled", true);
                    var savedProvider = save(c, a, "provider", null, p, null);
                    String providerId = savedProvider.path("id").asText();
                    var savedCred = createCredential(c, a, providerId, name + " API Key", apiKey);
                    String credentialId = savedCred.path("id").asText();
                    var config =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", name)
                                    .put("model", model)
                                    .put("providerId", providerId)
                                    .put("credentialId", credentialId);
                    config.set(
                            "capabilities",
                            input.has("capabilities")
                                    ? input.path("capabilities").deepCopy()
                                    : ConfigurationStore.JSON.createObjectNode());
                    config.set(
                            "parameters",
                            input.has("parameters") && input.path("parameters").isObject()
                                    ? input.path("parameters").deepCopy()
                                    : ConfigurationStore.JSON.createObjectNode());
                    config.set(
                            "endpointConfig",
                            input.has("endpointConfig") && input.path("endpointConfig").isObject()
                                    ? input.path("endpointConfig").deepCopy()
                                    : ConfigurationStore.JSON.createObjectNode());
                    validate("deployment", config);
                    validateEndpoints(config);
                    var b =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", name)
                                    .put("providerId", providerId)
                                    .put("credentialId", credentialId)
                                    .put("enabled", true);
                    b.set("config", config);
                    var savedDep = save(c, a, "deployment", null, b, null);
                    return enrichDeployment(
                            savedDep,
                            publicView("provider", savedProvider),
                            publicView("credential", savedCred));
                });
    }

    public JsonNode updateModel(Accounts.Actor a, String id, JsonNode input) throws Exception {
        fields(
                input,
                "name",
                "model",
                "protocol",
                "baseUrl",
                "apiKey",
                "capabilities",
                "parameters",
                "endpointConfig");
        return db.tx(
                c -> {
                    writeContext(c, a);
                    var old = (ObjectNode) get(c, a, "deployment", id, null, true);
                    String oldProviderId = old.path("providerId").asText(),
                            oldCredId = old.path("credentialId").asText();
                    var oldProvider = (ObjectNode) get(c, a, "provider", oldProviderId, null, true);
                    var oldCred = (ObjectNode) get(c, a, "credential", oldCredId, null, true);
                    String name =
                            input.has("name") && !input.path("name").isNull()
                                    ? required(input, "name", 80)
                                    : old.path("name").asText();
                    String oldModelId = old.at("/config/model").asText();
                    String modelName =
                            input.has("model") && !input.path("model").isNull()
                                    ? required(input, "model", 160)
                                    : oldModelId;
                    String oldEffectiveBaseUrl = effectiveBaseUrl(old, oldProvider);
                    String targetProtocol =
                            input.has("protocol")
                                            && !input.path("protocol").isNull()
                                            && !input.path("protocol").asText().isEmpty()
                                    ? input.path("protocol").asText()
                                    : oldProvider.path("protocol").asText();
                    String targetBaseUrl =
                            input.has("baseUrl")
                                            && !input.path("baseUrl").isNull()
                                            && !input.path("baseUrl").asText().isEmpty()
                                    ? input.path("baseUrl").asText()
                                    : oldEffectiveBaseUrl;
                    boolean endpointChanged =
                            !targetProtocol.equals(oldProvider.path("protocol").asText())
                                    || !targetBaseUrl.equals(oldEffectiveBaseUrl);
                    String newSecret = null;
                    if (input.has("apiKey")
                            && !input.path("apiKey").isNull()
                            && !input.path("apiKey").asText().isEmpty()) {
                        newSecret = secret(input, "apiKey", 8192);
                    }

                    boolean providerShared =
                            countOtherDeploymentRefs(c, a, "providerId", oldProviderId, id) > 0;
                    boolean credShared =
                            countOtherDeploymentRefs(c, a, "credentialId", oldCredId, id) > 0;
                    JsonNode activeProvider = oldProvider;
                    JsonNode activeCred = oldCred;
                    String activeProviderId = oldProviderId;
                    String activeCredId = oldCredId;
                    boolean retireOldProvider = false;
                    boolean retireOldCred = false;

                    if (endpointChanged) {
                        var p =
                                ConfigurationStore.JSON
                                        .createObjectNode()
                                        .put("name", name)
                                        .put("protocol", targetProtocol)
                                        .put("baseUrl", targetBaseUrl);
                        validate("provider", p);
                        modelEndpoint(targetBaseUrl);
                        if (targetProtocol.equals("mock"))
                            throw fail(400, "MOCK_PROTOCOL_DISABLED");
                        p.put("origin", "custom").put("enabled", true);
                        if (!providerShared
                                && !oldProvider.hasNonNull("catalogProviderId")
                                && sameOrigin(
                                        oldProvider.path("baseUrl").asText(), targetBaseUrl)
                                && targetProtocol.equals(oldProvider.path("protocol").asText())) {
                            activeProvider = save(c, a, "provider", oldProviderId, p, null);
                        } else {
                            activeProvider = save(c, a, "provider", null, p, null);
                            activeProviderId = activeProvider.path("id").asText();
                            String secretToSeal =
                                    newSecret != null
                                            ? newSecret
                                            : modelSecret(a, oldCred, oldProviderId);
                            CredentialProtection.validate(
                                    "credential", secretToSeal, name, targetBaseUrl, modelName);
                            activeCred =
                                    createCredential(
                                            c, a, activeProviderId, name + " API Key", secretToSeal);
                            activeCredId = activeCred.path("id").asText();
                            newSecret = null;
                            retireOldProvider = !providerShared;
                            retireOldCred = !credShared;
                        }
                    }

                    if (newSecret != null) {
                        CredentialProtection.validate(
                                "credential",
                                newSecret,
                                name,
                                activeProvider.path("baseUrl").asText(),
                                modelName);
                        if (!credShared && !oldCred.path("revoked").asBoolean()) {
                            var meta = (ObjectNode) oldCred.deepCopy();
                            meta.put("enabled", true).put("revoked", false);
                            strip(meta);
                            activeCred =
                                    saveVersion(c, a, "credential", oldCredId, meta, null, newSecret);
                            activeCredId = activeCred.path("id").asText();
                        } else {
                            activeCred =
                                    createCredential(
                                            c, a, activeProviderId, name + " API Key", newSecret);
                            activeCredId = activeCred.path("id").asText();
                        }
                    }

                    var oldConfig = old.path("config");
                    var config =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", name)
                                    .put("model", modelName)
                                    .put("providerId", activeProviderId)
                                    .put("credentialId", activeCredId);
                    config.set(
                            "capabilities",
                            input.has("capabilities") && input.path("capabilities").isObject()
                                    ? input.path("capabilities").deepCopy()
                                    : oldConfig.path("capabilities").deepCopy());
                    config.set(
                            "parameters",
                            input.has("parameters") && input.path("parameters").isObject()
                                    ? input.path("parameters").deepCopy()
                                    : oldConfig.has("parameters")
                                            ? oldConfig.path("parameters").deepCopy()
                                            : ConfigurationStore.JSON.createObjectNode());
                    JsonNode nextEndpointConfig;
                    if (input.has("endpointConfig") && input.path("endpointConfig").isObject()) {
                        nextEndpointConfig = input.path("endpointConfig").deepCopy();
                    } else if (endpointChanged) {
                        nextEndpointConfig = ConfigurationStore.JSON.createObjectNode();
                    } else {
                        nextEndpointConfig =
                                oldConfig.has("endpointConfig")
                                        ? oldConfig.path("endpointConfig").deepCopy()
                                        : ConfigurationStore.JSON.createObjectNode();
                    }
                    config.set("endpointConfig", nextEndpointConfig);
                    validate("deployment", config);
                    validateEndpoints(config);

                    var body =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", name)
                                    .put("providerId", activeProviderId)
                                    .put("credentialId", activeCredId)
                                    .put("enabled", true);
                    boolean identityUnchanged = !endpointChanged && modelName.equals(oldModelId);
                    for (String preserve :
                            List.of("personalDefaults", "definitionVersion")) {
                        if (old.has(preserve)) body.set(preserve, old.get(preserve).deepCopy());
                    }
                    if (identityUnchanged) {
                        for (String preserve :
                                List.of(
                                        "catalogModelId",
                                        "publicModelVersionId",
                                        "catalogRevision",
                                        "parameterContracts")) {
                            if (old.has(preserve)) body.set(preserve, old.get(preserve).deepCopy());
                        }
                    }
                    body.set("config", config);
                    var savedDep = save(c, a, "deployment", id, body, null);
                    if (retireOldCred) retireCredential(c, a, oldCredId);
                    if (retireOldProvider) retireProvider(c, a, oldProviderId);
                    return enrichDeployment(
                            savedDep,
                            publicView("provider", activeProvider),
                            publicView("credential", activeCred));
                });
    }

    public Object deleteModel(Accounts.Actor a, String id) throws Exception {
        return db.tx(
                c -> {
                    writeContext(c, a);
                    var old = get(c, a, "deployment", id, null, true);
                    String providerId = old.path("providerId").asText(),
                            credId = old.path("credentialId").asText();
                    update(c, "UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?", id);
                    audit(c, a, "deployment.deleted", id);
                    try {
                        update(
                                c,
                                "DELETE FROM studio_user_model_default_view WHERE tenant_id=?"
                                    + " AND space_id=? AND user_id=? AND deployment_id=?",
                                a.tenantId(),
                                a.spaceId(),
                                a.userId(),
                                id);
                    } catch (java.sql.SQLException e) {
                        if (!"42S02".equals(e.getSQLState())
                                && e.getErrorCode() != 42102
                                && e.getErrorCode() != 42104) throw e;
                    }
                    if (!credId.isEmpty()
                            && countOtherDeploymentRefs(c, a, "credentialId", credId, id) == 0) {
                        retireCredential(c, a, credId);
                    }
                    if (!providerId.isEmpty()
                            && countOtherDeploymentRefs(c, a, "providerId", providerId, id) == 0) {
                        retireProvider(c, a, providerId);
                    }
                    return Map.of("ok", true, "id", id);
                });
    }

    public Object checkDeployment(Accounts.Actor a, JsonNode body) throws Exception {
        return db.read(
                c -> {
                    deploymentValid(c, a, body);
                    return Map.of(
                            "ok", true, "message", "配置和凭据引用检查通过；未调用模型生成内容", "endpoints", List.of());
                });
    }

    public JsonNode deployment(Accounts.Actor a, String id, JsonNode input) throws Exception {
        return db.tx(
                c -> {
                    deploymentValid(c, a, input);
                    var b =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", input.path("name").asText())
                                    .put("providerId", input.path("providerId").asText())
                                    .put("credentialId", input.path("credentialId").asText())
                                    .put("enabled", true);
                    var config = (ObjectNode) input.deepCopy();
                    if (!config.has("parameters"))
                        config.set("parameters", ConfigurationStore.JSON.createObjectNode());
                    if (!config.has("endpointConfig"))
                        config.set("endpointConfig", ConfigurationStore.JSON.createObjectNode());
                    b.set("config", config);
                    return publicView("deployment", save(c, a, "deployment", id, b, null));
                });
    }

    public Object parameterSettings(Accounts.Actor a, String id, String operation)
            throws Exception {
        return db.read(
                c -> {
                    var model = get(c, a, "deployment", id, null, false);
                    var definitions = ModelParameters.definitions(model, operation);
                    var defaults = ModelParameters.activeDefaults(
                            definitions, model.path("personalDefaults").path(operation));
                    var resolved = ModelParameters.resolve(definitions, defaults);
                    return Map.of(
                            "deploymentId",
                            id,
                            "operation",
                            operation,
                            "definitions",
                            definitions,
                            "personalDefaults",
                            defaults,
                            "resolvedParameters",
                            resolved.parameters(),
                            "omittedParameters",
                            resolved.omitted(),
                            "parameterDefinitionVersion",
                            resolved.version());
                });
    }

    public Object parameterDefaults(Accounts.Actor a, String id, JsonNode input) throws Exception {
        fields(input, "operation", "expectedDefinitionVersion", "settings");
        validate("parameter-settings", input.path("settings"));
        return db.tx(
                c -> {
                    writeContext(c, a);
                    var model = (ObjectNode) get(c, a, "deployment", id, null, true);
                    String operation = required(input, "operation", 32);
                    var resolved =
                            ModelParameters.resolve(
                                    ModelParameters.definitions(model, operation),
                                    input.path("settings"));
                    if (!input.path("expectedDefinitionVersion").isIntegralNumber()
                            || input.path("expectedDefinitionVersion").asLong()
                                    != resolved.version())
                        throw fail(409, "PARAMETER_DEFINITION_CONFLICT");
                    model.put(
                            "definitionVersion",
                            model.path("definitionVersion")
                                    .asLong(model.path("revision").asLong()));
                    var defaults = model.withObject("personalDefaults");
                    defaults.set(operation, input.get("settings"));
                    strip(model);
                    save(c, a, "deployment", id, model, null);
                    return Map.of(
                            "deploymentId",
                            id,
                            "settings",
                            input.get("settings"),
                            "parameterDefinitionVersion",
                            resolved.version());
                });
    }

    public JsonNode prompt(Accounts.Actor a, String id, JsonNode input) throws Exception {
        return db.tx(
                c -> {
                    writeContext(c, a);
                    ObjectNode b;
                    Long expected = null;
                    if (id == null) b = (ObjectNode) input.deepCopy();
                    else {
                        if (!input.path("expectedVersion").canConvertToLong()
                                || input.path("expectedVersion").asLong() < 1)
                            throw fail(400, "EXPECTED_VERSION_REQUIRED");
                        expected = input.path("expectedVersion").asLong();
                        b = (ObjectNode) get(c, a, "prompt", id, null, true);
                        strip(b);
                        var changes = (ObjectNode) input.deepCopy();
                        changes.remove("expectedVersion");
                        b.setAll(changes);
                    }
                    validate("prompt", b);
                    if (b.path("content").asText().getBytes(StandardCharsets.UTF_8).length > 51200)
                        throw fail(400, "PROMPT_TOO_LARGE");
                    if (!b.has("category")) b.put("category", "通用");
                    if (!b.has("description")) b.put("description", "");
                    if (!b.has("tags")) b.putArray("tags");
                    var variables = ConfigurationStore.JSON.createArrayNode();
                    var names = new LinkedHashSet<String>();
                    var matcher =
                            java.util.regex.Pattern.compile("\\{\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}\\}")
                                    .matcher(b.path("content").asText());
                    while (matcher.find()) names.add(matcher.group(1));
                    if (names.size() > 100) throw fail(400, "PROMPT_VARIABLE_LIMIT");
                    Set<String> supplied = new HashSet<>();
                    for (var v : b.path("variables"))
                        if (!supplied.add(v.path("name").asText()))
                            throw fail(400, "DUPLICATE_PROMPT_VARIABLE");
                    for (String name : names) {
                        JsonNode match = null;
                        for (var v : b.path("variables"))
                            if (v.path("name").asText().equals(name)) match = v;
                        if (match == null)
                            match =
                                    ConfigurationStore.JSON
                                            .createObjectNode()
                                            .put("name", name)
                                            .put("displayName", name)
                                            .put("description", "")
                                            .put("required", true)
                                            .put("defaultValue", "");
                        variables.add(match);
                    }
                    b.set("variables", variables);
                    return publicView("prompt", save(c, a, "prompt", id, b, expected));
                });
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
                                .put(
                                        "createdAt",
                                        java.time.Instant.ofEpochMilli(number(r, "created_at"))
                                                .toString());
                        out.add(publicView(kind, v));
                    }
                    return Map.of("items", out);
                });
    }

    public Object modelOptions(WorkspaceScope scope) throws Exception {
        var lists = privateLists(scope, "provider", "credential", "deployment");
        var providers = new HashMap<String, JsonNode>();
        for (var p : lists.get("provider")) providers.put(p.path("id").asText(), p);
        var credentials = new HashMap<String, JsonNode>();
        for (var c : lists.get("credential")) credentials.put(c.path("id").asText(), c);
        var out = new ArrayList<Object>();
        for (var model : lists.get("deployment")) {
            var p = providers.get(model.path("providerId").asText());
            var c = credentials.get(model.path("credentialId").asText());
            if (p == null
                    || c == null
                    || !c.path("enabled").asBoolean()
                    || c.path("revoked").asBoolean()
                    || p.has("enabled") && !p.path("enabled").asBoolean()) continue;
            boolean chat = false;
            for (var op : model.path("config").path("capabilities").path("operations"))
                if (op.asText().equals("chat")) chat = true;
            String tools = "unverified";
            if (chat)
                for (var d : ModelParameters.definitions(model, "chat"))
                    if (d.path("key").asText().equals("tools")) tools = d.path("support").asText();
            out.add(
                    Map.of(
                            "id",
                            model.path("id").asText(),
                            "available",
                            chat,
                            "background",
                            chat,
                            "stream",
                            chat,
                            "tools",
                            tools,
                            "verification",
                            "not-live-verified"));
        }
        return Map.of("items", out);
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

    public JsonNode agentResource(Accounts.Actor a, JsonNode body) throws Exception {
        fields(body, "type", "name", "manifest");
        String type = required(body, "type", 16);
        required(body, "name", 120);
        var m = body.path("manifest");
        if (!m.isObject()) throw fail(400, "INVALID_MANIFEST");
        if (type.equals("skill")) {
            fields(m, "name", "description", "instructions", "executionMode", "scriptsDeclared");
            if (!required(m, "name", 80).matches("[a-zA-Z][a-zA-Z0-9_-]*")
                    || !m.path("executionMode").asText().equals("instruction_only")
                    || !m.path("scriptsDeclared").isBoolean()
                    || m.path("scriptsDeclared").asBoolean()) throw fail(400, "INVALID_SKILL");
            required(m, "instructions", 50000);
        } else if (type.equals("mcp")) {
            fields(m, "url", "transport", "readOnly", "allowedTools");
            endpoint(required(m, "url", 500));
            if (!m.path("transport").asText().equals("streamable-http")
                    || !m.path("readOnly").asBoolean()
                    || !m.path("allowedTools").isArray()
                    || m.path("allowedTools").isEmpty()
                    || m.path("allowedTools").size() > 32) throw fail(400, "INVALID_MCP");
            Set<String> tools = new HashSet<>();
            for (var tool : m.path("allowedTools"))
                if (!tool.isTextual()
                        || !tool.asText().matches("[a-zA-Z_][a-zA-Z0-9_.-]{0,79}")
                        || !tools.add(tool.asText())) throw fail(400, "INVALID_MCP_TOOL");
        } else if (!type.equals("memory")) throw fail(400, "INVALID_RESOURCE_TYPE");
        return db.tx(
                c -> {
                    if (type.equals("memory")) {
                        fields(m, "applicationId", "memberKey", "text");
                        required(m, "memberKey", 80);
                        if (!m.path("text").isTextual() || m.path("text").asText().length() > 50000)
                            throw fail(400, "INVALID_MEMORY");
                        if (one(
                                        c,
                                        "SELECT agent_id FROM studio_agent_app_view WHERE agent_id=? AND"
                                            + " tenant_id=? AND workspace_id=? AND created_by=?",
                                        required(m, "applicationId", 64),
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId())
                                == null) throw fail(404, "AGENT_NOT_FOUND");
                    }
                    ObjectNode b = (ObjectNode) body.deepCopy();
                    b.put("readOnly", type.equals("mcp")).put("scriptsDeclared", false);
                    if (type.equals("skill")) b.put("executionMode", "instruction_only");
                    return publicView(
                            "agent-resource", save(c, a, "agent-resource", null, b, null));
                });
    }
}
