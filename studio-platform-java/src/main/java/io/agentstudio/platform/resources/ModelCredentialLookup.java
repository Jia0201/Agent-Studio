package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

/** A compiled platform binding is immutable. Membership and revocations must be live. */
final class ModelCredentialLookup {
    private ModelCredentialLookup() {}

    // Each resource is looked up by its unique business id, each version by (resource_id,revision).
    // The aliases and kinds below are constants. Only the fingerprint is supplied by the caller.
    private static String versions(String kind, String alias) {
        return """
                JOIN studio_res_item_view %1$s ON %1$s.id=m.%2$s_id AND %1$s.kind='%2$s'
                  AND %1$s.tenant_id=m.tenant_id AND %1$s.space_id=m.space_id
                  AND %1$s.owner_id=m.user_id AND %1$s.deleted=FALSE
                JOIN studio_res_version_view %1$sf ON %1$sf.resource_id=%1$s.id
                  AND %1$sf.revision=m.%2$s_revision
                JOIN studio_res_version_view %1$sc ON %1$sc.resource_id=%1$s.id
                  AND %1$sc.revision=%1$s.revision
                """.formatted(alias, kind);
    }

    // Top-level fields use the parent index even on older versions without a field_path.
    private static String flag(String version, String field, String alias) {
        return """
                LEFT JOIN studio_value_node %1$s ON %1$s.parent_id=%2$s.body_json
                  AND %1$s.root_id=%1$s.parent_id AND %1$s.field_name='%3$s'
                """.formatted(alias, version, field);
    }

    private static final String LOOKUP = """
            SELECT m.tenant_id,m.space_id,m.user_id,m.provider_id,m.credential_id,m.credential_revision,
                   kf.id AS version_id,scope.user_id AS active_user,endpoint.value_text AS base_url,
                   (de.id IS NULL OR (de.value_type='boolean' AND de.value_text='true'))
                   AND (dcen.id IS NULL OR (dcen.value_type='boolean' AND dcen.value_text='true'))
                   AND (pe.id IS NULL OR (pe.value_type='boolean' AND pe.value_text='true'))
                   AND (pcen.id IS NULL OR (pcen.value_type='boolean' AND pcen.value_text='true'))
                   AND ke.value_type='boolean' AND ke.value_text='true'
                   AND kcen.value_type='boolean' AND kcen.value_text='true'
                   AND kr.value_type='boolean' AND kr.value_text='false'
                   AND kcr.value_type='boolean' AND kcr.value_text='false' AS available,
                   sealed.value_text AS ciphertext
            FROM studio_model_pin m
            """ + versions("deployment", "d") + versions("provider", "p") + versions("credential", "k") + """
            JOIN studio_res_dependency dp ON dp.version_id=df.id AND dp.relation_code='providerId'
              AND dp.target_id=m.provider_id
            JOIN studio_res_dependency dk ON dk.version_id=df.id AND dk.relation_code='credentialId'
              AND dk.target_id=m.credential_id
            JOIN studio_res_dependency kp ON kp.version_id=kf.id AND kp.relation_code='providerId'
              AND kp.target_id=m.provider_id
            JOIN studio_value_node ref ON ref.parent_id=m.pin_root_id AND ref.root_id=m.pin_root_id
              AND ref.field_name='credentialRef' AND ref.value_type='string' AND ref.value_text='platform-version'
            JOIN studio_value_node endpoint ON endpoint.parent_id=m.pin_root_id AND endpoint.root_id=m.pin_root_id
              AND endpoint.field_name='baseUrl' AND endpoint.value_type='string'
            LEFT JOIN (
            """ + Accounts.CONTEXT + """
            ) scope ON scope.tenant_id=m.tenant_id AND scope.space_id=m.space_id AND scope.user_id=m.user_id
            LEFT JOIN studio_value_node sealed ON scope.user_id IS NOT NULL AND sealed.parent_id=kf.body_json
              AND sealed.root_id=kf.body_json AND sealed.field_name='ciphertext' AND sealed.value_type='string'
            """ + flag("df", "enabled", "de") + flag("dc", "enabled", "dcen")
                + flag("pf", "enabled", "pe") + flag("pc", "enabled", "pcen")
                + flag("kf", "enabled", "ke") + flag("kc", "enabled", "kcen")
                + flag("kf", "revoked", "kr") + flag("kc", "revoked", "kcr") + """
            WHERE m.fingerprint=? LIMIT 2
            """;

    static String resolve(Resources resources, String fingerprint) throws Exception {
        if (fingerprint == null || !fingerprint.matches("[a-f0-9]{64}"))
            throw fail(404, "MODEL_PIN_NOT_FOUND");
        var result = resources.db.read(c -> rows(c, LOOKUP, fingerprint));
        if (result.isEmpty()) throw fail(404, "MODEL_PIN_NOT_FOUND");
        if (result.size() != 1) throw fail(409, "MODEL_PIN_CORRUPT");
        var row = result.get(0);
        if (row.get("active_user") == null) throw fail(403, "WORKSPACE_FORBIDDEN");
        if (!yes(row, "available")) throw fail(403, "MODEL_CREDENTIAL_UNAVAILABLE");
        resources.modelEndpoint(text(row, "base_url"));
        String provider = text(row, "provider_id");
        var fixed = ConfigurationStore.JSON.createObjectNode()
                .put("id", text(row, "credential_id"))
                .put("revision", number(row, "credential_revision"))
                .put("versionId", text(row, "version_id"))
                .put("providerId", provider)
                .put("ciphertext", text(row, "ciphertext"));
        return resources.protection.open(Accounts.actor(row, ""), "credential", fixed, provider);
    }
}
