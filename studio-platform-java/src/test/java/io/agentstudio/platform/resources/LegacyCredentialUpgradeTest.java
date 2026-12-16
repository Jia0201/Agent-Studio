package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.*;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

/** Isolated in-memory schema and synthetic credentials only. */
class LegacyCredentialUpgradeTest {
    private static final String MASK = "•••• old-tail";
    private static final String DIGEST = Passwords.digest("synthetic-request");
    private final Accounts.Actor owner =
            new Accounts.Actor("owner", "space", "tenant", "", "", false, "", "", "", "");
    private Jdbc db;
    private Resources resources;
    private long model, mcp, receipt, ordinary;
    private final String modelId = id(), mcpId = id();
    private String mcpScope;

    @BeforeEach
    void setup() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + id() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(dataSource);
        resources = new Resources(db, new byte[32], Set.of());
        db.tx(
                c -> {
                    try (var statement = c.createStatement()) {
                        ProjectionFixture.install(c);
                        statement.execute(
                                "CREATE TABLE studio_model_fixture(id BIGINT PRIMARY KEY,"
                                    + " snapshot_root_id BIGINT)");
                    }
                    return null;
                });
        model = version("credential", modelId, 1, true);
        mcp = version("mcp-credential", mcpId, 1, false);
        mcpScope = Passwords.digest("tenant:space:mcp-credential:new");
        receipt = receipt(mcpId, 1, mcpScope);
        ordinary =
                db.tx(
                        c -> {
                            long root =
                                    (Long)
                                            document(
                                                    c,
                                                    json(
                                                            node(
                                                                    Map.of(
                                                                            "mask",
                                                                            "keep-me",
                                                                            "revision",
                                                                            1,
                                                                            "id",
                                                                            "ordinary",
                                                                            "name",
                                                                            "model"))));
                            update(
                                    c,
                                    "INSERT INTO"
                                        + " studio_biz_request(actor_id,scope_id,request_key,digest,response_root_id)"
                                        + " VALUES(?,?,?,?,?)",
                                    "owner",
                                    "other",
                                    "test",
                                    DIGEST,
                                    root);
                            return root;
                        });
    }

    @AfterEach
    void close() throws Exception {
        db.read(
                c -> {
                    c.createStatement().execute("SHUTDOWN");
                    return null;
                });
    }

    private long version(String kind, String resource, long revision, boolean legacy)
            throws Exception {
        String version = id();
        ObjectNode body = ConfigurationStore.JSON.createObjectNode().put("revoked", false);
        if (kind.equals("credential"))
            body.put("providerId", "provider").put("alias", "display-name").put("enabled", true);
        else body.put("name", "metadata");
        if (legacy)
            body.put(
                    "ciphertext",
                    resources.encrypt("synthetic-value", "tenant:space:owner:"
                            + ("credential".equals(kind) ? "provider" : kind)));
        else
            body =
                    resources.protection.seal(
                            owner, kind, body, resource, revision, version, "synthetic-value");
        String encoded = json(body.put("mask", MASK));
        return db.tx(
                c -> {
                    if (revision == 1)
                        update(
                                c,
                                "INSERT INTO"
                                    + " studio_res_item(resource_id,tenant_id,space_id,owner_id,item_kind,revision,created_at)"
                                    + " VALUES(?,?,?,?,?,?,?)",
                                resource,
                                "tenant",
                                "space",
                                "owner",
                                kind,
                                revision,
                                0L);
                    else
                        update(
                                c,
                                "UPDATE studio_res_item SET revision=? WHERE resource_id=?",
                                revision,
                                resource);
                    long root = (Long) document(c, encoded);
                    update(
                            c,
                            "INSERT INTO"
                                + " studio_res_version(resource_version_id,resource_id,revision,body_root_id,content_hash,created_at)"
                                + " VALUES(?,?,?,?,?,?)",
                            version,
                            resource,
                            revision,
                            root,
                            ConfigurationStore.hash(encoded),
                            0L);
                    return root;
                });
    }

    private long receipt(String id, long revision, String scope) throws Exception {
        String text =
                json(
                        Map.of(
                                "name",
                                "metadata",
                                "id",
                                id,
                                "revision",
                                String.valueOf(revision),
                                "mask",
                                MASK,
                                "revoked",
                                false,
                                "updatedAt",
                                "1970-01-01T00:00:00Z"));
        return db.tx(
                c -> {
                    long root = (Long) document(c, text);
                    update(
                            c,
                            "INSERT INTO"
                                + " studio_biz_request(actor_id,scope_id,request_key,digest,response_root_id)"
                                + " VALUES(?,?,?,?,?)",
                            "owner",
                            scope,
                            "synthetic-" + revision,
                            DIGEST,
                            root);
                    return root;
                });
    }

    private String read(long root) throws Exception {
        return db.read(c -> RelationalValues.read(c, root));
    }

    private List<Map<String, Object>> list(String sql) throws Exception {
        return db.read(c -> rows(c, sql));
    }

    @Test
    void apiKeyOnlyKeepsItsVerifierAndAnOpaqueLabel() throws Exception {
        var verifier = Passwords.digest(Passwords.token());
        var value = ConfigurationStore.JSON.createObjectNode().put("secretHash", verifier).put("mask", "old-label");
        String encoded = json(value);
        var row = new java.util.HashMap<String, Object>();
        row.put("body_json", encoded);
        row.put("content_hash", ConfigurationStore.hash(encoded));
        CredentialMigration.normalize(null, java.util.Map.of("kind", "api-key"), row);
        var masked = ConfigurationStore.JSON.readTree(text(row, "body_json"));
        assertEquals("••••", masked.path("mask").asText());
        assertEquals(verifier, masked.path("secretHash").asText());
        assertEquals(ConfigurationStore.hash(text(row, "body_json")), text(row, "content_hash"));
    }

    @Test
    void upgradesOnlyLegacyEnvelopesMasksAndDigestsAndLeavesNoAbandonedNodes() throws Exception {
        long next = version("mcp-credential", mcpId, 2, false);
        long edit = receipt(mcpId, 2, Passwords.digest("tenant:space:mcp-credential:" + mcpId));
        var original =
                list("SELECT id,root_id,field_name,value_text FROM studio_value_node ORDER BY id");
        var fixed = new LegacyCredentialUpgrade.Report(3, 2, 3, 2);
        assertEquals(fixed, LegacyCredentialUpgrade.migrate(resources, false));
        assertEquals(
                original,
                list("SELECT id,root_id,field_name,value_text FROM studio_value_node ORDER BY id"));
        String other = read(ordinary);
        var raw = new HashMap<Long, String>();
        for (long id : List.of(model, mcp, receipt, next, edit)) raw.put(id, read(id));
        assertEquals(fixed, LegacyCredentialUpgrade.migrate(resources, true));
        String replacement = ConfigurationStore.JSON.readTree(read(model)).path("ciphertext").asText();
        assertTrue(replacement.startsWith("g2."));
        ObjectNode expected = (ObjectNode) ConfigurationStore.JSON.readTree(raw.remove(model));
        expected.put("mask", "••••").put("ciphertext", replacement);
        assertEquals(expected, ConfigurationStore.JSON.readTree(read(model)));
        assertEquals("synthetic-value", resources.modelSecret(owner, fixed(model), "provider"));
        for (long id : raw.keySet()) assertEquals(raw.get(id).replace(MASK, "••••"), read(id));
        assertEquals(other, read(ordinary));
        assertTrue(
                list("SELECT id FROM studio_value_node WHERE value_text LIKE '%old-tail%'")
                        .isEmpty());
        var updated =
                list("SELECT id,root_id,field_name,value_text FROM studio_value_node ORDER BY id");
        for (var row : original) {
            if (MASK.equals(row.get("value_text"))) row.put("value_text", "••••");
            if (number(row, "root_id") == model && "ciphertext".equals(row.get("field_name")))
                row.put("value_text", replacement);
        }
        assertEquals(original, updated);
        for (var row : list("SELECT body_root_id,content_hash FROM studio_res_version"))
            assertEquals(
                    ConfigurationStore.hash(read(number(row, "body_root_id"))),
                    text(row, "content_hash"));
        for (var row : list("SELECT digest FROM studio_biz_request"))
            assertEquals(DIGEST, text(row, "digest"));
        assertEquals(
                new LegacyCredentialUpgrade.Report(3, 2, 0, 0),
                LegacyCredentialUpgrade.migrate(resources, true));
    }

    private ObjectNode fixed(long root) throws Exception {
        var row = db.read(c -> one(c, "SELECT resource_version_id,resource_id,revision"
                + " FROM studio_res_version WHERE body_root_id=?", root));
        ObjectNode value = (ObjectNode) ConfigurationStore.JSON.readTree(read(root));
        return value.put("id", text(row, "resource_id")).put("versionId", text(row, "resource_version_id"))
                .put("revision", number(row, "revision"));
    }

    @Test
    void rejectsLegacyMcpOnlineAndRewrapsItOfflineEvenIfMaskIsCurrent() throws Exception {
        long root = version("mcp-credential", mcpId, 2, true);
        String normalizedMask = read(root).replace(MASK, CredentialProtection.MASK);
        db.tx(c -> {
            update(c, "UPDATE studio_value_node SET value_text=? WHERE root_id=? AND field_name='mask'",
                    CredentialProtection.MASK, root);
            update(c, "UPDATE studio_res_version SET content_hash=? WHERE body_root_id=?",
                    ConfigurationStore.hash(normalizedMask), root);
            return null;
        });
        ObjectNode old = fixed(root);
        var denied = assertThrows(ConfigurationStore.Failure.class,
                () -> resources.protection.open(owner, "mcp-credential", old, ""));
        assertEquals("CREDENTIAL_UNAVAILABLE", denied.getMessage());
        assertEquals(3, LegacyCredentialUpgrade.migrate(resources, false).credentialChanges());
        assertEquals(normalizedMask, read(root));
        assertEquals(3, LegacyCredentialUpgrade.migrate(resources, true).credentialChanges());
        ObjectNode current = fixed(root);
        assertEquals("synthetic-value", resources.protection.open(owner, "mcp-credential", current, ""));
        current.put("versionId", id());
        assertThrows(ConfigurationStore.Failure.class,
                () -> resources.protection.open(owner, "mcp-credential", current, ""));
        assertEquals(0, LegacyCredentialUpgrade.migrate(resources, true).credentialChanges());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "digest",
                "owner",
                "scope",
                "shared",
                "content",
                "invalid-key",
                "invalid-revision"
            })
    void rejectsInconsistentOwnersAndSharedOrCorruptedValuesWithoutPartialWrites(String failure)
            throws Exception {
        switch (failure) {
            case "digest" ->
                    db.tx(
                            c ->
                                    update(
                                            c,
                                            "UPDATE studio_res_version SET content_hash='other'"
                                                    + " WHERE body_root_id=?",
                                            model));
            case "owner" ->
                    db.tx(
                            c ->
                                    update(
                                            c,
                                            "UPDATE studio_biz_request SET actor_id='other' WHERE"
                                                    + " response_root_id=?",
                                            receipt));
            case "scope" ->
                    db.tx(
                            c ->
                                    update(
                                            c,
                                            "UPDATE studio_biz_request SET scope_id='wrong' WHERE"
                                                    + " response_root_id=?",
                                            receipt));
            case "shared" ->
                    db.tx(
                            c ->
                                    update(
                                            c,
                                            "INSERT INTO studio_model_fixture(snapshot_root_id)"
                                                + " VALUES(?)",
                                            model));
            case "content" ->
                    db.tx(
                            c ->
                                    update(
                                            c,
                                            "UPDATE studio_value_node SET value_text='unexpected'"
                                                    + " WHERE field_name='name' AND root_id=?",
                                            mcp));
            case "invalid-revision" ->
                    db.tx(
                            c ->
                                    update(
                                            c,
                                            "UPDATE studio_value_node SET value_text='99' WHERE"
                                                    + " field_name='revision' AND root_id=?",
                                            receipt));
            case "invalid-key" -> {
                byte[] wrong = new byte[32];
                wrong[0] = 1;
                resources = new Resources(db, wrong, Set.of());
            }
        }
        var before = list("SELECT id,value_text FROM studio_value_node ORDER BY id");
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> LegacyCredentialUpgrade.migrate(resources, true));
        assertEquals(before, list("SELECT id,value_text FROM studio_value_node ORDER BY id"));
    }

    @Test
    void rollsBackTheNodeEditIfDigestUpdateCannotCommit() throws Exception {
        var original = read(model);
        var before = list("SELECT id,value_text FROM studio_value_node ORDER BY id");
        db.read(
                c -> {
                    try (var statement = c.createStatement()) {
                        statement.execute(
                                "ALTER TABLE studio_res_version ADD CONSTRAINT synthetic_failure"
                                        + " CHECK (body_root_id <> "
                                        + model
                                        + " OR content_hash = '"
                                        + ConfigurationStore.hash(original)
                                        + "')");
                    }
                    return null;
                });
        assertThrows(
                java.sql.SQLException.class,
                () -> LegacyCredentialUpgrade.migrate(resources, true));
        assertEquals(before, list("SELECT id,value_text FROM studio_value_node ORDER BY id"));
        assertEquals(original, read(model));
    }
}
