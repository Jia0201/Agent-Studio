package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.List;

/** Model and MCP credentials are encrypted before their first serialization to a resource. */
final class CredentialProtection {
    private static final String PREFIX = "g2.";
    static final String MASK = "••••";
    private final Resources resources;

    CredentialProtection(Resources resources) {
        this.resources = resources;
    }

    static boolean protects(String kind) {
        return "credential".equals(kind) || "mcp-credential".equals(kind);
    }

    static boolean currentEnvelope(String ciphertext) {
        return ciphertext.startsWith(PREFIX);
    }

    private static String domain(
            Accounts.Actor owner, String kind, String provider, String id, long revision, String version)
            throws Exception {
        return ConfigurationStore.JSON.writeValueAsString(
                List.of("studio-credential/v2", owner.tenantId(), owner.spaceId(), owner.userId(),
                        kind, provider, id, revision, version));
    }

    static void validate(String kind, String secret, String... publicValues) {
        if (secret == null || secret.isBlank() || secret.length() > 8192
                || ("credential".equals(kind) && (secret.length() < 4
                        || secret.chars().anyMatch(c -> c < 33 || c > 126)))
                || secret.chars().anyMatch(Character::isISOControl))
            throw fail(400, "INVALID_CREDENTIAL");
        for (String value : publicValues)
            if (value != null && value.contains(secret)) throw fail(400, "INVALID_CREDENTIAL_METADATA");
    }

    ObjectNode seal(Accounts.Actor owner, String kind, JsonNode fields, String id,
            long revision, String version, String secret) throws Exception {
        String provider = fields.path("providerId").asText();
        validate(kind, secret, fields.path("alias").asText(), fields.path("name").asText());
        // Never copy arbitrary request fields or an old mask into a new revision.
        ObjectNode out = ConfigurationStore.JSON.createObjectNode();
        for (String key : kind.equals("credential")
                ? List.of("providerId", "alias", "enabled", "revoked")
                : List.of("name", "revoked"))
            if (fields.has(key)) out.set(key, fields.get(key));
        return out.put("mask", MASK).put("ciphertext", PREFIX + resources.encrypt(
                secret, domain(owner, kind, provider, id, revision, version)));
    }

    String open(Accounts.Actor owner, String kind, JsonNode stored, String provider) {
        if (!protects(kind) || !stored.path("providerId").asText().equals(provider))
            throw fail(403, "CREDENTIAL_PROVIDER_MISMATCH");
        String ciphertext = stored.path("ciphertext").asText();
        if (!currentEnvelope(ciphertext)) throw fail(409, "CREDENTIAL_UNAVAILABLE");
        try {
            return resources.decrypt(
                    ciphertext.substring(PREFIX.length()),
                    domain(owner, kind, provider, stored.path("id").asText(),
                            stored.path("revision").asLong(), stored.path("versionId").asText()));
        } catch (Exception invalid) {
            throw fail(409, "CREDENTIAL_UNAVAILABLE");
        }
    }
}
