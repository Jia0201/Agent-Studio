package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.RelationalValues;
import io.agentstudio.platform.persistence.ValueReferences;

import java.sql.Connection;
import java.util.*;

/** Offline, backup-derived platform clone only. Never rewrite any business ID, secret or request key. */
public final class LegacyCredentialUpgrade {
    private LegacyCredentialUpgrade() {}

    public record Report(
            long credentials, long receipts, long credentialChanges, long receiptChanges) {}

    public static Report migrate(Resources resources, boolean apply) throws Exception {
        if (resources == null) throw fail(409, "CREDENTIAL_STORAGE_REQUIRED");
        return resources.db.tx(
                c -> {
                    var changes = new LinkedHashMap<Long, Change>();
                    long versions = versions(c, resources, changes);
                    int changed = changes.size();
                    long receipts = receipts(c, changes);
                    if (!changes.isEmpty()) {
                        ValueReferences.requirePrivate(c, changes.keySet());
                        if (apply) {
                            for (Change change : changes.values()) change.apply(c);
                            var remaining = new HashMap<Long, Change>();
                            if (versions(c, resources, remaining) != versions
                                    || receipts(c, remaining) != receipts
                                    || !remaining.isEmpty())
                                throw fail(409, "CREDENTIAL_VERIFICATION_FAILED");
                        }
                    }
                    return new Report(versions, receipts, changed, changes.size() - changed);
                });
    }

    private static long versions(Connection c, Resources resources, Map<Long, Change> changes)
            throws Exception {
        String after = "";
        long count = 0;
        while (true) {
            var page =
                    rows(
                            c,
                            """
                            SELECT r.tenant_id,r.space_id,r.owner_id,r.kind,v.id,v.resource_id,v.revision,
                                   v.body_json AS root_ref,v.body_json,v.content_hash
                              FROM studio_res_version_view v JOIN studio_res_item_view r ON v.resource_id=r.id
                             WHERE r.kind IN ('credential','mcp-credential','api-key') AND v.id>?
                             ORDER BY v.id LIMIT 64
                            """,
                            after);
            if (page.isEmpty()) return count;
            for (var row : page) {
                after = text(row, "id");
                String old = text(row, "body_json");
                CredentialMigration.normalize(resources, row, row);
                change(changes, row, after, old, text(row, "body_json"));
                count++;
            }
        }
    }

    private static long receipts(Connection c, Map<Long, Change> changes) throws Exception {
        long after = 0, count = 0;
        while (true) {
            var page =
                    rows(
                            c,
                            """
                            SELECT b.studio_row_id,b.actor_id,b.scope_id,b.digest,b.response_json AS root_ref,b.response_json
                              FROM studio_biz_request_view b
                             WHERE b.studio_row_id>? AND EXISTS
                                   (SELECT 1 FROM studio_value_node n WHERE n.root_id=b.response_json
                                     AND n.parent_id=b.response_json AND n.field_name='mask')
                             ORDER BY b.studio_row_id LIMIT 64
                            """,
                            after);
            if (page.isEmpty()) return count;
            var originals = new IdentityHashMap<Map<String, Object>, String>();
            for (var row : page) {
                after = number(row, "studio_row_id");
                originals.put(row, text(row, "response_json"));
            }
            for (var row : CredentialMigration.receipts(c, page)) {
                change(changes, row, null, originals.get(row), text(row, "response_json"));
                count++;
            }
        }
    }

    private static void change(
            Map<Long, Change> changes,
            Map<String, Object> row,
            String version,
            String old,
            String safe)
            throws Exception {
        if (old.equals(safe)) return;
        long root = number(row, "root_ref");
        var previous = ConfigurationStore.JSON.readTree(old);
        var normalized = ConfigurationStore.JSON.readTree(safe);
        boolean maskChanged = !previous.path("mask").equals(normalized.path("mask"));
        boolean rewrapped = !previous.path("ciphertext").equals(normalized.path("ciphertext"));
        if (!previous.path("mask").isTextual()
                || (rewrapped && (version == null || !previous.path("ciphertext").isTextual()
                        || !CredentialProtection.currentEnvelope(normalized.path("ciphertext").asText())))
                || root <= 0
                || changes.put(
                                root,
                                new Change(
                                        root,
                                        version,
                                        ConfigurationStore.hash(old),
                                        ConfigurationStore.hash(safe),
                                        maskChanged,
                                        rewrapped ? normalized.path("ciphertext").asText() : null))
                        != null) throw fail(409, "CREDENTIAL_ROOT_INVALID");
    }

    /** Never retain decrypted values. Replace existing nodes to avoid orphaning old credentials. */
    private record Change(long root, String version, String before, String after,
                          boolean maskChanged, String replacementCiphertext) {
        @Override
        public String toString() {
            return "Change[root=" + root + "]";
        }

        void apply(Connection c) throws Exception {
            if (!ConfigurationStore.hash(RelationalValues.read(c, root)).equals(before))
                throw fail(409, "CREDENTIAL_SOURCE_CHANGED");
            if (maskChanged && update(
                            c,
                            "UPDATE studio_value_node SET value_text=? WHERE root_id=? AND"
                                    + " parent_id=? AND field_name='mask' AND value_type='string'",
                            CredentialProtection.MASK,
                            root,
                            root)
                    != 1) throw fail(409, "CREDENTIAL_MASK_MISMATCH");
            if (replacementCiphertext != null
                    && update(
                                    c,
                                    "UPDATE studio_value_node SET value_text=? WHERE root_id=? AND"
                                            + " parent_id=? AND field_name='ciphertext' AND value_type='string'",
                                    replacementCiphertext,
                                    root,
                                    root)
                            != 1) throw fail(409, "CREDENTIAL_SOURCE_CHANGED");
            if (version != null
                    && update(
                                    c,
                                    "UPDATE studio_res_version SET content_hash=? WHERE"
                                            + " resource_version_id=? AND body_root_id=? AND"
                                            + " content_hash=?",
                                    after,
                                    version,
                                    root,
                                    before)
                            != 1) throw fail(409, "CREDENTIAL_SOURCE_CHANGED");
            if (!ConfigurationStore.hash(RelationalValues.read(c, root)).equals(after))
                throw fail(409, "CREDENTIAL_VERIFICATION_FAILED");
        }
    }
}
