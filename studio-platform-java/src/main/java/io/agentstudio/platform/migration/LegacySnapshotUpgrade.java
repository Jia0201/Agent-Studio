package io.agentstudio.platform.migration;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.compilation.SnapshotStorage;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.RelationalValues;
import io.agentstudio.platform.persistence.ValueReferences;
import io.agentstudio.platform.resources.Resources;

/** Explicitly invoked only on a frozen platform copy. A failure rolls back all field replacements. */
public final class LegacySnapshotUpgrade {
    private LegacySnapshotUpgrade() {}

    public record Report(long verified, long replacements) {}

    public static Report migrate(Resources resources, boolean apply) throws Exception {
        return resources.db.tx(c -> {
            long cursor = 0, verified = 0, replacements = 0;
            for (;;) {
                var batch = rows(c, "SELECT id,tenant_id,space_id,user_id,agent_id,revision,"
                        + "configuration_digest,compilation_key,compiled_digest,definition_root_id"
                        + " FROM studio_compiled_snapshot WHERE id>? ORDER BY id LIMIT 32"
                        + (apply ? " FOR UPDATE" : ""), cursor);
                if (batch.isEmpty()) break;
                for (var row : batch) {
                    cursor = number(row, "id");
                    String key = text(row, "compilation_key");
                    long oldRoot = number(row, "definition_root_id");
                    String raw = RelationalValues.read(c, oldRoot);
                    if (!ConfigurationStore.hash(raw).equals(text(row, "compiled_digest")))
                        throw fail(409, "EXECUTION_RESOURCE_PIN_CORRUPT");
                    var owner = new WorkspacePrincipal(text(row, "tenant_id"), text(row, "space_id"),
                            text(row, "user_id"));
                    var saved = JSON.createObjectNode().put("id", text(row, "agent_id"))
                            .put("revision", number(row, "revision"))
                            .put("contentSha256", text(row, "configuration_digest"));
                    if (!key.equals(DefinitionCompiler.compilationKey(owner, saved, false))
                            && !key.equals(DefinitionCompiler.compilationKey(owner, saved, true)))
                        throw fail(409, "EXECUTION_RESOURCE_PIN_CONFLICT");
                    var decoded = SnapshotStorage.decodeFrozen(raw, resources, key);
                    verified++;
                    if (!SnapshotStorage.needsUpgrade(JSON.readTree(raw))) continue;
                    String encoded = SnapshotStorage.encode(decoded, resources, key);
                    if (SnapshotStorage.needsUpgrade(JSON.readTree(encoded))
                            || !decoded.equals(SnapshotStorage.decode(encoded, resources, key)))
                        throw fail(409, "SNAPSHOT_CONVERSION_MISMATCH");
                    ValueReferences.requirePrivate(c, java.util.Set.of(oldRoot));
                    replacements++;
                    if (!apply) continue;
                    long replacement = (Long) document(c, encoded);
                    if (!encoded.equals(RelationalValues.read(c, replacement))
                            || update(c, "UPDATE studio_compiled_snapshot SET definition_root_id=?,"
                                    + "compiled_digest=? WHERE id=? AND definition_root_id=? AND compiled_digest=?",
                                    replacement, ConfigurationStore.hash(encoded), cursor,
                                    oldRoot, text(row, "compiled_digest")) != 1)
                        throw fail(409, "SNAPSHOT_CONVERSION_MISMATCH");
                    // Roots are private to one snapshot. Do not leave its plaintext nodes on the copy.
                    if (update(c, "DELETE FROM studio_value_node WHERE root_id=?", oldRoot) == 0)
                        throw fail(409, "MISSING_DEFINITION_FIELDS");
                }
            }
            return new Report(verified, replacements);
        });
    }
}
