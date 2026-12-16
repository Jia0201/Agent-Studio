package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.sql.Connection;
import java.time.Instant;
import java.util.*;

/** Offline only. Authenticate the original value before binding it to an immutable revision. */
public final class CredentialMigration {
    private CredentialMigration() {}

    public static void normalize(
            Resources resources, Map<String, Object> owner, Map<String, Object> version)
            throws Exception {
        String kind = text(owner, "kind");
        if (!CredentialProtection.protects(kind) && !"api-key".equals(kind)) return;
        String body = text(version, "body_json");
        if (!ConfigurationStore.hash(body).equals(text(version, "content_hash")))
            throw fail(409, "CREDENTIAL_DIGEST_MISMATCH");
        if (!(parse(body) instanceof ObjectNode stored)) throw fail(409, "CREDENTIAL_BODY_INVALID");
        if ("api-key".equals(kind)) {
            fields(stored, "name", "mask", "expiresAt", "applicationIds", "revokedAt", "lastUsedAt", "secretHash");
            if (!stored.path("secretHash").asText().matches("[a-f0-9]{64}"))
                throw fail(409, "INVALID_API_KEY_DIGEST");
            String masked = json(stored.put("mask", CredentialProtection.MASK));
            version.put("body_json", masked);
            version.put("content_hash", ConfigurationStore.hash(masked));
            return;
        }
        if (resources == null) throw fail(409, "RESOURCE_KEY_REQUIRED");
        fields(stored, "providerId", "alias", "name", "enabled", "revoked", "ciphertext", "mask");
        var actor =
                new Accounts.Actor(
                        text(owner, "owner_id"),
                        text(owner, "space_id"),
                        text(owner, "tenant_id"),
                        "",
                        "",
                        false,
                        "",
                        "",
                        "",
                        "");
        String id = text(version, "resource_id");
        String versionId = text(version, "id");
        long revision = number(version, "revision");
        String provider = stored.path("providerId").asText();
        String ciphertext = stored.path("ciphertext").asText();
        if (CredentialProtection.currentEnvelope(ciphertext)) {
            ObjectNode fixed = stored.deepCopy();
            fixed.put("id", id).put("versionId", versionId).put("revision", revision);
            String secret = resources.protection.open(actor, kind, fixed, provider);
            CredentialProtection.validate(
                    kind, secret, stored.path("alias").asText(), stored.path("name").asText());
        } else {
            if (id.isBlank() || versionId.isBlank() || revision < 1
                    || actor.tenantId().isBlank() || actor.spaceId().isBlank() || actor.userId().isBlank()
                    || ("credential".equals(kind) ? provider.isBlank() : !provider.isEmpty()))
                throw fail(409, "CREDENTIAL_BODY_INVALID");
            String scope = actor.tenantId() + ":" + actor.spaceId() + ":" + actor.userId()
                    + ":" + ("credential".equals(kind) ? provider : kind);
            String secret;
            try {
                secret = resources.decrypt(ciphertext, scope);
            } catch (Exception invalid) {
                throw fail(409, "CREDENTIAL_UNAVAILABLE");
            }
            var sealed = resources.protection.seal(actor, kind, stored, id, revision, versionId, secret);
            sealed.put("id", id).put("versionId", versionId).put("revision", revision);
            if (!secret.equals(resources.protection.open(actor, kind, sealed, provider)))
                throw fail(409, "CREDENTIAL_VERIFICATION_FAILED");
            stored.set("ciphertext", sealed.get("ciphertext"));
        }
        stored.put("mask", CredentialProtection.MASK);
        String safe = json(stored);
        version.put("body_json", safe);
        version.put("content_hash", ConfigurationStore.hash(safe));
    }

    private static JsonNode parse(String body) {
        try {
            return ConfigurationStore.JSON
                    .reader()
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(body);
        } catch (Exception malformed) {
            throw fail(409, "CREDENTIAL_BODY_INVALID");
        }
    }

    private record Pin(String id, long revision) {}

    private record Receipt(Map<String, Object> row, ObjectNode body, Pin pin) {}

    /**
     * Returns only verified credential receipts. Other idempotency scopes must remain untouched.
     */
    static List<Map<String, Object>> receipts(
            Connection c, List<Map<String, Object>> batch) throws Exception {
        var candidates = new ArrayList<Receipt>();
        var params = new ArrayList<Object>();
        for (var row : batch) {
            String response = text(row, "response_json");
            if (!response.contains("mask")) continue;
            if (!(parse(response) instanceof ObjectNode body)
                    || !body.has("mask")
                    || !body.has("id")
                    || !body.has("revision")) continue;
            if (!body.has("revoked") && !body.has("name")) continue;
            String revision = body.path("revision").asText();
            if (!revision.matches("[1-9][0-9]{0,17}")) throw fail(409, "MCP_RECEIPT_INVALID");
            var pin = new Pin(body.path("id").asText(), Long.parseLong(revision));
            candidates.add(new Receipt(row, body, pin));
            params.add(pin.id);
            params.add(pin.revision);
        }
        if (candidates.isEmpty()) return List.of();
        var owners = new HashMap<Pin, Map<String, Object>>();
        String resources = "studio_res_item_view";
        String versions = "studio_res_version_view";
        String sql =
                "SELECT r.tenant_id,r.space_id,r.owner_id,r.created_at,r.id AS resource_id,"
                        + "v.revision,v.body_json,v.content_hash,v.created_at AS updated_at FROM "
                        + resources
                        + " r JOIN "
                        + versions
                        + " v"
                        + " ON v.resource_id=r.id WHERE r.kind='mcp-credential' AND ("
                        + String.join(
                                " OR ",
                                Collections.nCopies(candidates.size(), "(r.id=? AND v.revision=?)"))
                        + ")";
        for (var row : rows(c, sql, params.toArray())) {
            var pin = new Pin(text(row, "resource_id"), number(row, "revision"));
            if (owners.put(pin, row) != null) throw fail(409, "MCP_RECEIPT_INVALID");
        }
        var valid = new ArrayList<Map<String, Object>>();
        for (Receipt receipt : candidates) {
            var row = receipt.row;
            var body = receipt.body;
            var version = owners.get(receipt.pin);
            if (version == null) {
                if (body.has("name") && body.has("revoked"))
                    throw fail(409, "MCP_RECEIPT_OWNER_MISSING");
                continue;
            }
            fields(body, "id", "revision", "name", "revoked", "mask", "createdAt", "updatedAt");
            String scope =
                    Passwords.digest(
                            text(version, "tenant_id")
                                    + ":"
                                    + text(version, "space_id")
                                    + ":mcp-credential:"
                                    + (receipt.pin.revision == 1 ? "new" : receipt.pin.id));
            String original = text(version, "body_json");
            if (!ConfigurationStore.hash(original).equals(text(version, "content_hash")))
                throw fail(409, "CREDENTIAL_DIGEST_MISMATCH");
            var resource = parse(original);
            if (!text(row, "actor_id").equals(text(version, "owner_id"))
                    || !scope.equals(text(row, "scope_id"))
                    || !text(row, "digest").matches("[0-9a-f]{64}")
                    || !body.path("name").isTextual()
                    || !body.path("name").equals(resource.path("name"))
                    || !body.path("revoked").isBoolean()
                    || !body.path("revoked").equals(resource.path("revoked"))
                    || !body.path("mask").isTextual()
                    || !matchesTime(body, "createdAt", number(version, "created_at"))
                    || !matchesTime(body, "updatedAt", number(version, "updated_at")))
                throw fail(409, "MCP_RECEIPT_SCOPE_MISMATCH");
            body.put("mask", CredentialProtection.MASK);
            row.put("response_json", json(body));
            valid.add(row);
        }
        return valid;
    }

    private static boolean matchesTime(JsonNode body, String field, long time) {
        return !body.has(field)
                || Instant.ofEpochMilli(time).toString().equals(body.path(field).asText());
    }
}
