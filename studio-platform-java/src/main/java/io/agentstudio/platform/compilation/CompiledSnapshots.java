package io.agentstudio.platform.compilation;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.persistence.ConfigurationSecrets;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.context.WorkspacePrincipal;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.TreeMap;
import java.util.Set;

/** Write all member pins and the compiled definition atomically after compilation succeeds. */
public final class CompiledSnapshots implements DefinitionCompiler.SnapshotStore {
    private static final ContractValidator MODEL =
            new ContractValidator("model-pin.v1.schema.json");
    public static final int MAX_PIN_BYTES = 65_536;
    private final Jdbc db;

    private final Resources protection;

    public CompiledSnapshots(Jdbc db) {
        this(db, null);
    }

    public CompiledSnapshots(Jdbc db, Resources protection) {
        this.protection = protection;
        this.db = db;
    }

    public JsonNode find(WorkspacePrincipal owner, JsonNode saved, String key) throws Exception {
        return db.read(c -> definition(c, owner, saved, key, false));
    }

    private JsonNode definition(
            Connection c, WorkspacePrincipal owner, JsonNode saved, String key, boolean lock)
            throws Exception {
        var row =
                one(
                        c,
                        "SELECT compiled_digest,definition_root_id AS body_json"
                                + " FROM studio_compiled_snapshot WHERE compilation_key=?"
                                + " AND tenant_id=? AND space_id=? AND user_id=? AND agent_id=?"
                                + " AND revision=? AND configuration_digest=?"
                                + (lock ? " FOR UPDATE" : ""),
                        key,
                        owner.tenantId(),
                        owner.workspaceId(),
                        owner.userId(),
                        saved.path("id").asText(),
                        saved.path("revision").asLong(),
                        saved.path("contentSha256").asText());
        if (row == null) return null;
        String content = text(row, "body_json");
        if (!ConfigurationStore.hash(content).equals(text(row, "compiled_digest")))
            throw fail(409, "EXECUTION_RESOURCE_PIN_CORRUPT");
        return SnapshotStorage.decode(content, protection, key);
    }

    private static boolean sameOwner(JsonNode pin, String tenant, String space, String user) {
        var scope = pin.path(pin.has("source") ? "source" : "owner");
        return tenant.equals(scope.path("tenantId").asText())
                && space.equals(scope.path("workspaceId").asText())
                && user.equals(scope.path("userId").asText());
    }

    public String model(String fingerprint) throws Exception {
        var model = modelPin(fingerprint);
        return model == null ? null : model.encoded();
    }

    /** Read the immutable, non-secret descriptors once when installing a definition on a gateway. */
    JsonNode registrationModels(WorkspacePrincipal owner, Set<String> ids) throws Exception {
        if (ids.isEmpty() || ids.size() > 18) throw fail(409, "MODEL_PIN_INVALID");
        var parameters = new java.util.ArrayList<String>();
        java.util.Collections.addAll(parameters, owner.tenantId(), owner.workspaceId(), owner.userId());
        for (var id : ids) {
            if (!id.matches("studio:[a-f0-9]{64}")) throw fail(409, "MODEL_PIN_INVALID");
            parameters.add(id.substring(7));
        }
        var sql = "SELECT fingerprint, pin_root_id AS body_json FROM studio_model_pin"
                + " WHERE tenant_id=? AND space_id=? AND user_id=? AND fingerprint IN ("
                + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ")";
        return db.read(c -> {
            var result = JSON.createObjectNode();
            for (var row : rows(c, sql, parameters.toArray())) {
                String fingerprint = text(row, "fingerprint");
                String encoded = text(row, "body_json");
                var pin = checkedPin(fingerprint, encoded);
                if (!legacyEnvironment(pin) && !sameOwner(pin, owner.tenantId(), owner.workspaceId(), owner.userId()))
                    throw fail(409, "MODEL_PIN_CORRUPT");
                result.put(fingerprint, encoded);
            }
            if (result.size() != ids.size()) throw fail(409, "MODEL_PIN_NOT_FOUND");
            return result;
        });
    }

    /** Keep the original bytes for fingerprint checks and the validated tree for this request only. */
    public record ModelPin(String encoded, JsonNode pin) {
        @Override public String toString() { return "ModelPin[redacted]"; }
    }

    /** Only the authenticated internal broker may look up a model by its scoped fingerprint. */
    public ModelPin modelPin(String fingerprint) throws Exception {
        return db.read(
                c -> {
                    var row =
                            one(
                                    c,
                                    "SELECT tenant_id,space_id,user_id,pin_root_id AS body_json"
                                            + " FROM studio_model_pin WHERE fingerprint=?",
                                    fingerprint);
                    if (row == null) return null;
                    String encoded = text(row, "body_json");
                    var pin = checkedPin(fingerprint, encoded);
                    // Ownerless environment pins can only enter via an explicitly reviewed
                    // frozen binding. The row, not a guessed owner in a rewritten file, scopes it.
                    if (!legacyEnvironment(pin) && !sameOwner(
                            pin,
                            text(row, "tenant_id"),
                            text(row, "space_id"),
                            text(row, "user_id"))) throw fail(409, "MODEL_PIN_CORRUPT");
                    return new ModelPin(encoded, pin);
                });
    }

    public static boolean legacyEnvironment(JsonNode pin) {
        return !pin.has("owner") && !pin.has("source")
                && !"platform-version".equals(pin.path("credentialRef").asText());
    }

    public static JsonNode checkedPin(String fingerprint, String encoded) throws Exception {
        if (encoded.getBytes(StandardCharsets.UTF_8).length > MAX_PIN_BYTES
                || !ConfigurationStore.hash(encoded).equals(fingerprint))
            throw fail(409, "MODEL_PIN_CORRUPT");
        var pin = JSON.readTree(encoded);
        ConfigurationSecrets.check(pin);
        if (!MODEL.valid(pin)) throw fail(409, "MODEL_PIN_INVALID");
        return pin;
    }

    public void save(
            WorkspacePrincipal owner,
            JsonNode saved,
            String key,
            String definition,
            Map<String, String> pins)
            throws Exception {
        db.tx(c -> {
            save(c, owner, saved, key, definition, pins);
            return null;
        });
    }

    public void save(Connection c, WorkspacePrincipal owner, JsonNode saved, String key,
            String definition, Map<String, String> pins) throws Exception {
        process(c, owner, saved, key, definition, pins, Set.of(), true);
    }

    /** The offline importer supplies only bindings approved for this exact compilation key. */
    public void process(Connection c, WorkspacePrincipal owner, JsonNode saved, String key,
            String definition, Map<String, String> pins, Set<String> approvedLegacy, boolean apply)
            throws Exception {
        if (c.getAutoCommit()) throw fail(409, "RELATIONAL_TRANSACTION_REQUIRED");
        var original = JSON.readTree(definition);
        String stored = SnapshotStorage.encode(original, protection, key);
        if (!SnapshotStorage.decode(stored, protection, key).equals(original))
            throw fail(409, "SNAPSHOT_CONVERSION_MISMATCH");
        // Lock shared pins in fingerprint order across concurrently compiled teams.
        for (var entry : new TreeMap<>(pins).entrySet())
            pin(c, owner, entry.getKey(), entry.getValue(), approvedLegacy.contains(entry.getKey()), apply);
        if (!apply) {
            if (one(c, "SELECT compilation_key FROM studio_compiled_snapshot WHERE compilation_key=?", key)
                    != null && !original.equals(definition(c, owner, saved, key, false)))
                throw fail(409, "EXECUTION_RESOURCE_PIN_CONFLICT");
            return;
        }
        var point = c.setSavepoint();
        try {
            update(
                    c,
                    "INSERT INTO studio_compiled_snapshot"
                        + " (tenant_id,space_id,user_id,agent_id,revision,configuration_digest,compilation_key,compiled_digest,definition_root_id)"
                        + " VALUES (?,?,?,?,?,?,?,?,?)",
                    owner.tenantId(),
                    owner.workspaceId(),
                    owner.userId(),
                    saved.path("id").asText(),
                    saved.path("revision").asLong(),
                    saved.path("contentSha256").asText(),
                    key,
                    ConfigurationStore.hash(stored),
                    document(c, stored));
        } catch (SQLException collision) {
            if (!duplicate(collision)) throw collision;
            c.rollback(point);
            var winner = definition(c, owner, saved, key, true);
            if (!original.equals(winner)) throw fail(409, "EXECUTION_RESOURCE_PIN_CONFLICT");
            return; // Use the locking read above under REPEATABLE READ.
        }
        var readBack = definition(c, owner, saved, key, false);
        if (!original.equals(readBack)) throw fail(409, "SNAPSHOT_CONVERSION_MISMATCH");
    }

    private static void pin(
            Connection c, WorkspacePrincipal owner, String fingerprint, String encoded,
            boolean approvedLegacy, boolean apply) throws Exception {
        var pin = checkedPin(fingerprint, encoded);
        if (!sameOwner(pin, owner.tenantId(), owner.workspaceId(), owner.userId())
                && !(approvedLegacy && legacyEnvironment(pin)))
            throw fail(403, "RESOURCE_VERSION_NOT_AUTHORIZED");
        if (alreadyPinned(c, owner, fingerprint, encoded, false) || !apply) return;
        var source = pin.path("source");
        var point = c.setSavepoint();
        try {
            update(
                    c,
                    "INSERT INTO studio_model_pin"
                            + " (tenant_id,space_id,user_id,fingerprint,model_name,deployment_id,"
                            + "deployment_revision,provider_id,provider_revision,credential_id,"
                            + "credential_revision,pin_root_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    owner.tenantId(),
                    owner.workspaceId(),
                    owner.userId(),
                    fingerprint,
                    pin.path("modelName").asText(),
                    source.path("deploymentId").asText(null),
                    source.isObject() ? source.path("deploymentRevision").asLong() : null,
                    source.path("providerId").asText(null),
                    source.isObject() ? source.path("providerRevision").asLong() : null,
                    source.path("credentialId").asText(null),
                    source.isObject() ? source.path("credentialRevision").asLong() : null,
                    document(c, encoded));
        } catch (SQLException collision) {
            if (!duplicate(collision)) throw collision;
            c.rollback(point);
            if (!alreadyPinned(c, owner, fingerprint, encoded, true)) throw collision;
        }
    }

    private static boolean alreadyPinned(
            Connection c,
            WorkspacePrincipal owner,
            String fingerprint,
            String encoded,
            boolean lock)
            throws Exception {
        var row =
                one(
                        c,
                        "SELECT tenant_id,space_id,user_id,pin_root_id AS body_json FROM studio_model_pin"
                                + " WHERE fingerprint=?" + (lock ? " FOR UPDATE" : ""), fingerprint);
        if (row == null) return false;
        if (!owner.tenantId().equals(text(row, "tenant_id"))
                || !owner.workspaceId().equals(text(row, "space_id"))
                || !owner.userId().equals(text(row, "user_id"))
                || !encoded.equals(text(row, "body_json"))) throw fail(409, "MODEL_PIN_CONFLICT");
        return true;
    }

    private static boolean duplicate(SQLException ex) {
        return ex.getErrorCode() == 1062 || "23505".equals(ex.getSQLState());
    }
}
