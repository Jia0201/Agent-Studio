package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.AgentKeyDirectory;
import io.agentstudio.platform.persistence.AgentKeyStore;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.DirectoryPageSize;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.time.Instant;
import java.util.*;

/** External consumption grants. Never accepts a client-selected user or administrator identity. */
public final class AgentApiKeys {
    private static final ContractValidator RATE_LIMIT =
            new ContractValidator("agent-api-key-limit.v1.schema.json");
    private static final ContractValidator CREATE =
            new ContractValidator("agent-api-key-create.v1.schema.json");
    private static final ContractValidator UPDATE =
            new ContractValidator("agent-api-key-update.v1.schema.json");
    private static final String DIRECTORY = "agent-api-key-directory.v1.schema.json";
    private static final ContractValidator KEY_QUERY = new ContractValidator(DIRECTORY, "keyQuery");
    private static final ContractValidator OPTION_QUERY = new ContractValidator(DIRECTORY, "optionQuery");
    private static final ContractValidator RECEIPT_QUERY = new ContractValidator(DIRECTORY, "receiptQuery");
    private final Resources resources;

    public AgentApiKeys(Resources resources) {
        this.resources = resources;
    }

    private static AgentKeyDirectory.Query query(Map<String, String> params, ContractValidator contract) {
        var values = (ObjectNode) node(params);
        for (String field : List.of("page", "pageSize")) {
            if (!params.containsKey(field)) continue;
            if (!params.get(field).matches("[1-9][0-9]{0,5}")) throw fail(400, "INVALID_QUERY");
            values.put(field, Integer.parseInt(params.get(field)));
        }
        if (!contract.valid(values)) throw fail(400, "INVALID_QUERY");
        return new AgentKeyDirectory.Query(values.path("page").asInt(1),
                values.path("pageSize").asInt(DirectoryPageSize.DEFAULT),
                values.path("search").asText("").strip().toLowerCase(Locale.ROOT),
                values.path("status").asText(""));
    }

    private static Object result(AgentKeyDirectory.Query query, long total, List<?> items) {
        return Map.of("items", items, "page", query.page(), "pageSize", query.pageSize(), "total", total);
    }

    public Object options(Accounts.Actor actor, Map<String, String> params) throws Exception {
        var query = query(params, OPTION_QUERY);
        return resources.db.read(c -> {
            var page = AgentKeyDirectory.options(c, actor, query);
            var items = page.rows().stream()
                    .map(row -> Map.of("id", text(row, "id"), "name", text(row, "name"))).toList();
            return result(query, page.total(), items);
        });
    }

    public Object list(Accounts.Actor actor, Map<String, String> params) throws Exception {
        var query = query(params, KEY_QUERY);
        return resources.db.read(c -> {
            var page = AgentKeyDirectory.keys(c, actor, query);
            var names = AgentKeyDirectory.applications(c, actor, page);
            var items = new ArrayList<JsonNode>();
            for (var row : page.rows()) {
                var apps = names.get(number(row, "value_root"));
                if (apps == null || apps.isEmpty()) throw fail(503, "INVALID_KEY_GRANT");
                var item = ConfigurationStore.JSON.createObjectNode()
                        .put("id", text(row, "id")).put("name", text(row, "name"))
                        .put("versionId", text(row, "version_id")).put("revision", number(row, "revision"))
                        .put("createdByUserId", text(row, "owner_id"))
                        .put("createdAt", Instant.ofEpochMilli(number(row, "created_at")).toString())
                        .put("updatedAt", Instant.ofEpochMilli(number(row, "version_time")).toString())
                        .put("requestsPerSecond", Resources.apiKeyRate(row));
                item.set("expiresAt", node(row.get("expires_at")));
                item.set("revokedAt", node(row.get("revoked_at")));
                item.set("lastUsedAt", node(row.get("last_used_at")));
                item.set("applicationIds", node(apps.keySet()));
                var view = (ObjectNode) Resources.publicView("api-key", item);
                view.set("applicationNames", node(apps));
                items.add(view);
            }
            return result(query, page.total(), items);
        });
    }

    public JsonNode get(Accounts.Actor actor, String id) throws Exception {
        return resources.get(actor, "api-key", keyId(id));
    }

    private static String keyId(String id) {
        if (id == null || id.length() != 36 || !RequestFields.uuid(id).equals(id))
            throw fail(400, "INVALID_IDENTIFIER");
        return id;
    }

    private static String scope(Accounts.Actor actor, String operation) throws Exception {
        String prefix = switch (operation) {
            case "create" -> "agent-key-create";
            case "update" -> "agent-key-update";
            case "rate-limit" -> "agent-key-limit";
            default -> throw fail(400, "INVALID_QUERY");
        };
        return Passwords.digest(json(List.of(prefix, actor.tenantId(), actor.spaceId())));
    }

    public JsonNode receipt(Accounts.Actor actor, String key, Map<String, String> params) throws Exception {
        RequestFields.requestKey(key);
        if (!RECEIPT_QUERY.valid(node(params))) throw fail(400, "INVALID_QUERY");
        String scope = scope(actor, params.get("operation"));
        return resources.db.read(c -> {
            var row = AgentKeyStore.receipt(c, actor, scope, key, false);
            if (row == null) throw fail(404, "KEY_REQUEST_NOT_FOUND");
            return metadata(row);
        });
    }

    private static JsonNode metadata(Map<String, Object> receipt) throws Exception {
        return Resources.publicView("api-key", ConfigurationStore.JSON.readTree(text(receipt, "response_json")));
    }

    private JsonNode replay(Connection c, Accounts.Actor actor, String scope, String key, String digest)
            throws Exception {
        resources.writeContext(c, actor);
        var prior = AgentKeyStore.receipt(c, actor, scope, key, true);
        if (prior == null) return null;
        if (!digest.equals(text(prior, "digest"))) throw fail(409, "IDEMPOTENCY_CONFLICT");
        return metadata(prior);
    }

    private static int rate(JsonNode input) {
        var value = input.path("requestsPerSecond");
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1)
            throw fail(400, "INVALID_KEY_RATE_LIMIT");
        return value.intValue();
    }

    private static int expiryDays(JsonNode input) {
        var days = input.path("expiresInDays");
        if (!days.isIntegralNumber() || !days.canConvertToInt() || !Set.of(0, 7, 30, 90, 365).contains(days.asInt()))
            throw fail(400, "INVALID_KEY_EXPIRY");
        return days.intValue();
    }

    private static Set<String> applications(JsonNode input, ContractValidator contract) {
        JsonNode apps = input.path("applicationIds");
        if (!apps.isArray() || apps.isEmpty() || apps.size() > 100) throw fail(400, "APPLICATION_REQUIRED");
        if (!contract.valid(input)) throw fail(400, "INVALID_APPLICATION_IDS");
        var unique = new LinkedHashSet<String>();
        apps.forEach(app -> unique.add(app.textValue()));
        return unique;
    }

    public JsonNode create(Accounts.Actor actor, String key, JsonNode input) throws Exception {
        RequestFields.requestKey(key);
        fields(input, "name", "applicationIds", "expiresInDays", "requestsPerSecond");
        int limit = input.has("requestsPerSecond") ? rate(input) : Resources.DEFAULT_API_KEY_REQUESTS_PER_SECOND;
        String name = required(input, "name", 80);
        int days = expiryDays(input);
        var unique = applications(input, CREATE);
        String scope = scope(actor, "create");
        String digest = Passwords.digest(json(List.of(name, unique, days, limit)));
        return resources.db.tx(c -> {
            var prior = replay(c, actor, scope, key, digest);
            if (prior != null) return prior;
            if (!AgentKeyStore.ownsApplications(c, actor, unique)) throw fail(404, "AGENT_NOT_FOUND");
            String secret = Passwords.token();
            var body = ConfigurationStore.JSON.createObjectNode().put("name", name)
                    .put("requestsPerSecond", limit).put("secretHash", Passwords.digest(secret))
                    .put("expiresAt", Resources.apiKeyExpiry(days))
                    .putNull("revokedAt").putNull("lastUsedAt");
            body.set("applicationIds", node(unique));
            var saved = resources.save(c, actor, "api-key", null, body, null);
            var response = (ObjectNode) Resources.publicView("api-key", saved);
            // The durable receipt never contains the one-time token, even on an ambiguous commit.
            AgentKeyStore.remember(c, actor, scope, key, digest, json(response));
            return response.put("secret", "asv2_" + saved.path("id").asText() + "_" + secret);
        });
    }

    public JsonNode revoke(Accounts.Actor actor, String id) throws Exception {
        keyId(id);
        return resources.db.tx(c -> resources.revokeApiKey(c, actor, id));
    }

    public Object delete(Accounts.Actor actor, String id) throws Exception {
        resources.delete(actor, "api-key", keyId(id));
        return Map.of("id", id, "deleted", true);
    }

    public JsonNode update(Accounts.Actor actor, String id, String key, JsonNode input) throws Exception {
        RequestFields.requestKey(key);
        keyId(id);
        fields(input, "name", "applicationIds", "expiresInDays", "requestsPerSecond", "revision");
        var version = input.path("revision");
        if (!version.isIntegralNumber() || !version.canConvertToLong()
                || version.longValue() < 1 || version.longValue() >= 9007199254740991L)
            throw fail(400, "INVALID_KEY_REVISION");
        long revision = version.longValue();
        int limit = rate(input);
        String name = required(input, "name", 80);
        Integer days = input.has("expiresInDays") ? expiryDays(input) : null;
        var apps = applications(input, UPDATE);
        String scope = scope(actor, "update");
        String digest = Passwords.digest(json(Arrays.asList(id, revision, name, apps, days, limit)));
        return resources.db.tx(c -> {
            var prior = replay(c, actor, scope, key, digest);
            if (prior != null) return prior;
            var saved = resources.updateApiKey(c, actor, id, revision, limit,
                    new Resources.ApiKeyEdit(name, apps, days));
            AgentKeyStore.remember(c, actor, scope, key, digest, json(saved));
            return saved;
        });
    }

    public JsonNode updateRate(Accounts.Actor actor, String id, String key, JsonNode input) throws Exception {
        RequestFields.requestKey(key);
        keyId(id);
        if (!RATE_LIMIT.valid(input) || !input.path("revision").isIntegralNumber())
            throw fail(400, "INVALID_KEY_RATE_LIMIT");
        long revision = input.path("revision").longValue();
        int limit = rate(input);
        String scope = scope(actor, "rate-limit");
        String digest = Passwords.digest(json(List.of(id, revision, limit)));
        return resources.db.tx(c -> {
            var prior = replay(c, actor, scope, key, digest);
            if (prior != null) return prior;
            var saved = resources.updateApiKeyRate(c, actor, id, revision, limit);
            AgentKeyStore.remember(c, actor, scope, key, digest, json(saved));
            return saved;
        });
    }

    public record Consumer(Accounts.Actor actor, String keyId) {
        public String tenantId() {
            return actor.tenantId();
        }

        public String spaceId() {
            return actor.spaceId();
        }

        public String userId() {
            return actor.userId();
        }

        @Override
        public String toString() {
            return "Consumer[keyId=" + keyId + "]";
        }
    }

    public Consumer authorize(String token, String space, String application) throws Exception {
        return authorizeStream(token, space, application).consumer();
    }

    /** Request-local proof. The version fixes the digest, application grants and expiry. */
    public record StreamGrant(Consumer consumer, String versionId, Instant expiresAt, int requestsPerSecond) {
        public StreamGrant(Consumer consumer, String versionId, Instant expiresAt) {
            this(consumer, versionId, expiresAt, Resources.DEFAULT_API_KEY_REQUESTS_PER_SECOND);
        }
    }

    public StreamGrant authorizeStream(String token, String space, String application) throws Exception {
        if (token == null || !token.matches("asv2_[a-f0-9-]{36}_[a-f0-9]{64}"))
            throw fail(401, "INVALID_API_KEY");
        String id = token.substring(5, 41), secret = token.substring(42);
        return resources.db.read(
                c -> {
                    var row = AgentKeyStore.grant(c, application, space, id);
                    if (row == null) throw fail(401, "INVALID_API_KEY");
                    if (!java.security.MessageDigest.isEqual(
                                    Passwords.digest(secret)
                                            .getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                                    text(row, "key_digest")
                                            .getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
                        throw fail(401, "INVALID_API_KEY");
                    var expiresAt = row.get("expires_at") == null ? Instant.MAX : Instant.parse(text(row, "expires_at"));
                    if (!expiresAt.isAfter(Instant.now())) throw fail(401, "INVALID_API_KEY");
                    if (application == null || !application.equals(row.get("allowed_application"))
                            || row.get("user_id") == null
                            || !text(row, "key_space_id").equals(space)
                            || !text(row, "key_tenant_id").equals(text(row, "tenant_id")))
                        throw fail(403, "API_KEY_SCOPE_DENIED");
                    return new StreamGrant(new Consumer(Accounts.actor(row, ""), id),
                            text(row, "key_version"), expiresAt, Resources.apiKeyRate(row));
                });
    }

    /** Recheck revocation and membership without treating a rate-only edit as a new authorization. */
    public void requireCurrent(StreamGrant grant) throws Exception {
        var scope = grant.consumer();
        var row = resources.db.read(c ->
                AgentKeyStore.current(c, scope.actor(), scope.keyId(), grant.versionId()));
        if (row == null || !grant.expiresAt().isAfter(Instant.now())) throw fail(401, "INVALID_API_KEY");
        if (!yes(row, "active_member")) throw fail(403, "API_KEY_SCOPE_DENIED");
    }
}
