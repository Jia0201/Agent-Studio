package io.agentstudio.platform.compilation;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.InternalModelAccess;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.migration.LegacySnapshotUpgrade;
import io.agentstudio.platform.migration.LegacySnapshots;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class CompiledSnapshotsTest {
    @TempDir Path directory;
    private final WorkspacePrincipal owner = new WorkspacePrincipal("t", "w", "u");
    private final ObjectNode catalog = JSON.createObjectNode();
    private final ObjectNode saved = JSON.createObjectNode();
    private Jdbc db;
    private Connection keep;
    private Resources resources;
    private CompiledSnapshots snapshots;

    @BeforeEach
    void setup() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        keep = source.getConnection();
        for (var name : new String[] {"values", "compiled"}) {
            try (var in = getClass().getResourceAsStream("/db/platform/" + name + ".sql");
                    var ddl = keep.createStatement()) {
                for (var statement :
                        new String(in.readAllBytes(), StandardCharsets.UTF_8).split(";")) {
                    if (!statement.isBlank())
                        ddl.execute(
                                statement
                                        .substring(0, statement.indexOf(" ENGINE="))
                                        .replace("CONSTRAINT pk_id PRIMARY KEY", "PRIMARY KEY")
                                        .replaceAll("UNIQUE KEY \\w+ ", "UNIQUE ")
                                        .replaceAll(",\\s+KEY \\w+ \\([^)]+\\)", ""));
                }
            }
        }
        db = new Jdbc(source, PlatformSchema.CURRENT);
        resources = new Resources(db, new byte[32], Set.of());
        snapshots = new CompiledSnapshots(db);
        catalog.putArray("vaultIds");
        catalog.putArray("models")
                .addObject()
                .put("tenantId", "t")
                .put("workspaceId", "w")
                .put("userId", "u")
                .put("id", "demo")
                .put("revision", "1")
                .putObject("configuration")
                .put("modelName", "initial")
                .put("credentialRef", "MODEL_KEY")
                .put("baseUrl", "https://example.org/v1");
        var definition = (ObjectNode) JSON.readTree(ConfigurationApiTest.DEFINITION);
        ((ObjectNode) definition.at("/members/0"))
                .put("systemPrompt", "Explain")
                .putObject("model")
                .put("id", "demo")
                .put("revision", "1");
        saved.put("id", "app")
                .put("revision", "1")
                .put("contentSha256", ConfigurationStore.hash(JSON.writeValueAsString(definition)))
                .set("definition", definition);
    }

    @AfterEach
    void close() throws Exception {
        keep.close();
    }

    @Test
    void completionPolicyIsStructuredAtRestAndRestoredAsWireJson() throws Exception {
        var compiled = JSON.createObjectNode();
        var files = compiled.putObject("definitionFiles");
        var policy = JSON.createObjectNode();
        policy.putArray("files").add("report.csv");
        files.put(CompiledTeamDefinition.COMPLETION, JSON.writeValueAsString(policy));
        var encoded = SnapshotStorage.encode(compiled, resources, "delivery");
        assertEquals(policy, JSON.readTree(encoded).path("definitionFiles").path(CompiledTeamDefinition.COMPLETION));
        assertEquals(compiled, SnapshotStorage.decode(encoded, resources, "delivery"));
        assertThrows(ConfigurationStore.Failure.class,
                () -> SnapshotStorage.decode(JSON.writeValueAsString(compiled), resources, "delivery"));
    }

    @Test
    void preservesNativeCompactionInFrozenSnapshot() throws Exception {
        ObjectNode def = (ObjectNode) saved.get("definition");
        var settings = def.putObject("execution").putObject("harnessCompaction").put("triggerMessages", 31);
        saved.put("contentSha256", ConfigurationStore.hash(JSON.writeValueAsString(def)));
        var compiled = new DefinitionCompiler(catalog, resources).compile(owner, saved);
        var document = compiled.at("/definitionFiles/studio~1harnessCompaction.json");
        assertEquals(settings, JSON.readTree(document.asText()));
        assertEquals(compiled, new DefinitionCompiler(catalog, resources).compile(owner, saved));
    }

    @Test
    void v3FreezesModelAndDefinitionWithoutFilesAndRequiresTheExactOwner() throws Exception {
        var compiler = new DefinitionCompiler(catalog, resources);
        var result = compiler.compile(owner, saved);
        String id = result.path("model").asText().substring(7);
        try (var files = Files.list(directory)) { assertEquals(0, files.count()); }
        String raw = snapshots.model(id);
        assertEquals(id, ConfigurationStore.hash(raw));
        try (var timing = JdbcTiming.begin()) {
            var model = snapshots.modelPin(id);
            assertEquals(2, timing.statements());
            assertEquals(raw, model.encoded());
            assertEquals(JSON.readTree(raw), model.pin());
        }
        assertEquals(0, JSON.readTree(raw).at("/parameters/temperature").asInt(-1));
        assertEquals("u", JSON.readTree(raw).at("/owner/userId").asText());
        ((ObjectNode) catalog.at("/models/0/configuration")).put("modelName", "changed");
        var restarted = new DefinitionCompiler(catalog, resources);
        assertEquals(result, restarted.compile(owner, saved));
        assertEquals("initial", JSON.readTree(snapshots.model(id)).path("modelName").asText());
        var key =
                Jdbc.text(
                        Jdbc.one(keep, "SELECT compilation_key FROM studio_compiled_snapshot"),
                        "compilation_key");
        for (var other :
                new WorkspacePrincipal[] {
                    new WorkspacePrincipal("t2", "w", "u"),
                    new WorkspacePrincipal("t", "w2", "u"),
                    new WorkspacePrincipal("t", "w", "other")
                }) assertNull(snapshots.find(other, saved, key));
        var pins = Map.of(id, raw);
        var before =
                Jdbc.number(Jdbc.one(keep, "SELECT COUNT(*) AS n FROM studio_value_node"), "n");
        snapshots.save(owner, saved, key, JSON.writeValueAsString(result), pins);
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> snapshots.save(owner, saved, key, "{}", pins));
        assertEquals(
                before,
                Jdbc.number(Jdbc.one(keep, "SELECT COUNT(*) AS n FROM studio_value_node"), "n"));
        Jdbc.update(keep, "UPDATE studio_compiled_snapshot SET compiled_digest='invalid'");
        assertThrows(ConfigurationStore.Failure.class, () -> restarted.compile(owner, saved));
    }

    @Test
    void teamPolicySurvivesRelationalRoundTripWithoutSerializingTheTeamAsText() throws Exception {
        ObjectNode definition = (ObjectNode) saved.path("definition");
        var members = (com.fasterxml.jackson.databind.node.ArrayNode) definition.path("members");
        var worker = ((ObjectNode) members.get(0)).deepCopy().put("key", "reviewer").put("name", "核对");
        members.add(worker);
        ((ObjectNode) members.get(0)).putArray("allowTargets").add("reviewer");
        definition.putObject("execution")
                .put("mode", "plan").put("collaboration", "teams").put("leader", "main")
                .put("replan", false).put("showProgress", true).put("shareProgress", true)
                .put("discussion", true).put("review", true).put("reassign", false)
                .put("maxIterations", 8).put("timeoutSeconds", 120).put("maxTokens", "")
                .put("steps", 8).put("replans", 0).put("parallelism", 1).put("rounds", 2);
        saved.put("contentSha256", ConfigurationStore.hash(JSON.writeValueAsString(definition)));
        var compiler = new DefinitionCompiler(catalog, resources).fixedTeams(true).executionStrategies(true);
        var result = compiler.compile(owner, saved);
        String key = DefinitionCompiler.compilationKey(owner, saved);
        var reloaded = new CompiledSnapshots(db, resources).find(owner, saved, key);
        assertEquals(result, reloaded);
        var pin = JSON.readTree(snapshots.model(reloaded.path("model").asText().substring(7)));
        var policy = pin.path("studioExecution");
        assertEquals("reviewer", policy.at("/allowTargets/0").asText());
        assertEquals(0, policy.path("replans").asInt(-1));
        assertEquals(0, Jdbc.number(Jdbc.one(keep, "SELECT COUNT(*) AS n FROM studio_value_node"
                + " WHERE field_name=? AND value_type='string'", CompiledTeamDefinition.FILE), "n"));
        // Optional integration handoff contains only policy settings for this synthetic team.
        var output = System.getenv("STUDIO_FIXTURE_POLICY_OUTPUT");
        if (output != null)
            Files.writeString(Path.of(output), JSON.writeValueAsString(policy),
                    java.nio.file.StandardOpenOption.CREATE_NEW);
    }

    @Test
    void internalReadersRequireAuthorizationAndReceiveExactBytesWithoutASecret() throws Exception {
        var result = new DefinitionCompiler(catalog, resources).compile(owner, saved);
        String id = result.path("model").asText().substring(7);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String token = "synthetic-model-reader-service-token";
        server.createContext(
                "/internal/agent-models/", new InternalModelAccess(resources, token));
        server.start();
        try {
            var client = HttpClient.newHttpClient();
            var endpoint =
                    URI.create(
                            "http://127.0.0.1:"
                                    + server.getAddress().getPort()
                                    + "/internal/agent-models/"
                                    + id
                                    + "/pin");
            var request = HttpRequest.newBuilder(endpoint).GET();
            var body = HttpResponse.BodyHandlers.ofString();
            assertEquals(401, client.send(request.build(), body).statusCode());
            var authorized = request.header("Authorization", "Bearer " + token).build();
            var response = client.send(authorized, body);
            assertEquals(200, response.statusCode());
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals(id, ConfigurationStore.hash(response.body()));
            assertFalse(JSON.readTree(response.body()).has("apiKey"));
            Jdbc.update(
                    keep,
                    "UPDATE studio_value_node SET value_text='changed' WHERE"
                        + " field_name='modelName'");
            assertEquals(409, client.send(authorized, body).statusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void oldFilesNeverSupplyOrOverrideRunningServiceSnapshots() throws Exception {
        var historical = CompilerFixture.create(catalog, directory).compile(owner, saved);
        ((ObjectNode) catalog.at("/models/0/configuration")).put("modelName", "changed");
        var current = new DefinitionCompiler(catalog, resources).compile(owner, saved);
        assertNotEquals(historical, current);
        assertNull(snapshots.model(historical.path("model").asText().substring(7)));
        assertEquals("changed", JSON.readTree(snapshots.model(current.path("model").asText().substring(7)))
                .path("modelName").asText());
        assertEquals(1, Jdbc.number(Jdbc.one(keep, "SELECT COUNT(*) AS n FROM studio_compiled_snapshot"), "n"));
    }

    @Test
    void classifySeparatesUnmatchedFilesAndPreservesTheOriginalCompilerKey() throws Exception {
        var source = Files.createDirectory(directory.resolve("frozen"));
        var target = directory.resolve("verified");
        ((ObjectNode) saved.path("definition")).putObject("execution").put("mode", "plan");
        saved.put("contentSha256", ConfigurationStore.hash(JSON.writeValueAsString(saved.path("definition"))));
        String key = DefinitionCompiler.compilationKey(owner, saved);
        String earlyKey = DefinitionCompiler.compilationKey(owner, saved, false);
        assertNotEquals(earlyKey, key);
        // The old compiler ignored the execution policy but retained the configuration digest.
        var early = saved.deepCopy();
        ((ObjectNode) early.path("definition")).remove("execution");
        var result = CompilerFixture.create(catalog, source).compile(owner, early);
        Path unrelated = Files.writeString(source.resolve("definition-" + "b".repeat(64) + ".json"), "{}");
        Files.writeString(source.resolve("c".repeat(64) + ".json"), "{}");
        try (var stmt = keep.createStatement()) {
            stmt.execute("CREATE TABLE studio_agent_config(id BIGINT,tenant_id VARCHAR,space_id VARCHAR,"
                    + "created_by VARCHAR,agent_id VARCHAR,revision BIGINT,content_digest VARCHAR,definition_root_id BIGINT)");
        }
        indexSource();
        var report = LegacySnapshots.classify(resources, source, target, null);
        assertEquals(1, report.definitions(), report::toString);
        assertEquals(1, report.historicalKeys());
        assertEquals(1, report.orphanDefinitions());
        assertEquals(1, report.excludedPins());
        assertTrue(report.excludedDefinitions().isEmpty());
        assertTrue(Files.exists(unrelated));
        assertFalse(Files.exists(target.resolve(unrelated.getFileName())));
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(target)));
        assertThrows(ConfigurationStore.Failure.class, () -> LegacySnapshots.classify(resources, source, target, null));
        assertThrows(ConfigurationStore.Failure.class, () -> LegacySnapshots.classify(resources, source, source.resolve("nested"), null));
        assertEquals(0, Jdbc.number(Jdbc.one(keep, "SELECT COUNT(*) AS n FROM studio_model_pin"), "n"));
        assertEquals(1, LegacySnapshots.migrate(resources, target, true).modelPins());
        assertNull(snapshots.find(owner, saved, key));
        assertEquals(result, snapshots.find(owner, saved, earlyKey));
    }

    @Test
    void frozenFilesVerifyOwnershipSealCapabilitiesAndRollbackOrphans() throws Exception {
        var result = new DefinitionCompiler(catalog, resources).compile(owner, saved);
        String id = result.path("model").asText().substring(7);
        String key = DefinitionCompiler.compilationKey(owner, saved);
        String pin = snapshots.model(id);
        try (var statement = keep.createStatement()) {
            statement.execute("CREATE TABLE studio_agent_config(id BIGINT,tenant_id VARCHAR,space_id VARCHAR,"
                    + "created_by VARCHAR,agent_id VARCHAR,revision BIGINT,content_digest VARCHAR,definition_root_id BIGINT)");
            statement.execute("DELETE FROM studio_compiled_snapshot");
            statement.execute("DELETE FROM studio_model_pin");
        }
        indexSource();
        Files.writeString(directory.resolve(id + ".json"), pin);
        var server = ((ObjectNode) result).putArray("mcpServers").addObject();
        String synthetic = "Bearer " + UUID.randomUUID();
        server.put("name", "orders").put("url", "https://mcp.example/orders");
        server.putObject("headers").put("Authorization", synthetic);
        Files.writeString(directory.resolve("definition-" + key + ".json"), JSON.writeValueAsString(result));
        assertEquals(1, LegacySnapshots.migrate(resources, directory, false).definitions());
        assertNull(snapshots.model(id));
        Path orphan = directory.resolve("a".repeat(64) + ".json");
        Files.writeString(orphan, pin);
        assertThrows(ConfigurationStore.Failure.class,
                () -> LegacySnapshots.migrate(resources, directory, true));
        assertNull(snapshots.model(id));
        Files.delete(orphan);
        for (int i = 0; i < 2; i++)
            assertEquals(1, LegacySnapshots.migrate(resources, directory, true).modelPins());
        assertEquals(1, Jdbc.number(Jdbc.one(keep, "SELECT COUNT(*) AS n FROM studio_compiled_snapshot"), "n"));
        assertEquals(0, Jdbc.number(Jdbc.one(keep,
                "SELECT COUNT(*) AS n FROM studio_value_node WHERE value_text LIKE ?", "%" + synthetic + "%"), "n"));
        assertEquals(pin, snapshots.model(id));
        assertEquals(result, new DefinitionCompiler(catalog, resources).compile(owner, saved));
        String protectedBody = SnapshotStorage.encode(result, resources, key);
        assertThrows(Exception.class, () -> SnapshotStorage.decode(protectedBody, resources, "other"));
    }

    @Test
    void oldRelationalSnapshotsUpgradeOnACopyOnlyAndAreVerifiedOnRepeatedRuns() throws Exception {
        var result = (ObjectNode) new DefinitionCompiler(catalog, resources).compile(owner, saved);
        String key = DefinitionCompiler.compilationKey(owner, saved);
        String secret = "Bearer " + UUID.randomUUID();
        result.putArray("mcpServers").addObject().put("name", "orders")
                .putObject("headers").put("Authorization", secret);
        String raw = JSON.writeValueAsString(result);
        db.tx(c -> Jdbc.update(c, "UPDATE studio_compiled_snapshot SET compiled_digest=?,definition_root_id=?",
                ConfigurationStore.hash(raw), Jdbc.document(c, raw)));
        var error = assertThrows(ConfigurationStore.Failure.class,
                () -> snapshots.find(owner, saved, key));
        assertEquals("SNAPSHOT_MIGRATION_REQUIRED", error.getMessage());
        assertEquals(1, LegacySnapshotUpgrade.migrate(resources, false).replacements());
        assertEquals(1, Jdbc.number(Jdbc.one(keep,
                "SELECT COUNT(*) AS n FROM studio_value_node WHERE value_text=?", secret), "n"));
        assertEquals(1, LegacySnapshotUpgrade.migrate(resources, true).replacements());
        assertEquals(0, LegacySnapshotUpgrade.migrate(resources, true).replacements());
        assertEquals(0, Jdbc.number(Jdbc.one(keep,
                "SELECT COUNT(*) AS n FROM studio_value_node WHERE value_text=?", secret), "n"));
        assertEquals(result, new CompiledSnapshots(db, resources).find(owner, saved, key));
        Jdbc.update(keep, "UPDATE studio_compiled_snapshot SET compiled_digest='invalid'");
        assertThrows(ConfigurationStore.Failure.class, () -> LegacySnapshotUpgrade.migrate(resources, false));
    }

    private void indexSource() throws Exception {
        db.tx(c -> {
            Jdbc.update(c, "INSERT INTO studio_agent_config (tenant_id,space_id,created_by,agent_id,"
                    + "revision,content_digest,definition_root_id) VALUES ('t','w','u','app',1,?,?)",
                    saved.path("contentSha256").asText(),
                    Jdbc.document(c, JSON.writeValueAsString(saved.path("definition"))));
            return null;
        });
    }

    @Test
    void originalEnvironmentPinNeedsExactReviewedBindingAndConflictsFailAtPreflight() throws Exception {
        var result = (ObjectNode) CompilerFixture.create(catalog, directory).compile(owner, saved);
        var key = DefinitionCompiler.compilationKey(owner, saved);
        Path current = directory.resolve(result.path("model").asText().substring(7) + ".json");
        var legacy = (ObjectNode) JSON.readTree(Files.readString(current));
        legacy.remove("owner");
        Files.delete(current);
        String original = JSON.writeValueAsString(legacy);
        String id = ConfigurationStore.hash(original);
        Files.writeString(directory.resolve(id + ".json"), original);
        result.put("model", "studio:" + id);
        Files.writeString(directory.resolve("definition-" + key + ".json"), JSON.writeValueAsString(result));
        assertFalse(JSON.readTree(original).has("owner"));
        try (var statement = keep.createStatement()) {
            statement.execute("CREATE TABLE studio_agent_config(id BIGINT,tenant_id VARCHAR,space_id VARCHAR,"
                    + "created_by VARCHAR,agent_id VARCHAR,revision BIGINT,content_digest VARCHAR,definition_root_id BIGINT)");
        }
        indexSource();
        assertThrows(ConfigurationStore.Failure.class,
                () -> LegacySnapshots.migrate(resources, directory, false));
        var bindings = Files.writeString(directory.resolve("bindings.tsv"), id + "\t" + key + "\n");
        for (boolean apply : new boolean[]{false, true})
            assertEquals(1, LegacySnapshots.migrate(
                    resources, directory, apply, bindings).definitions());
        assertEquals(original, snapshots.model(id));
        Files.writeString(directory.resolve("definition-" + key + ".json"),
                JSON.writeValueAsString(((ObjectNode) result).put("instructions", "mismatch")));
        assertThrows(ConfigurationStore.Failure.class,
                () -> LegacySnapshots.migrate(resources, directory, false, bindings));
        assertEquals(1, Jdbc.number(Jdbc.one(keep, "SELECT COUNT(*) AS n FROM studio_compiled_snapshot"), "n"));
    }

    @Test
    void rejectCredentialFieldsInsideModelParameters() throws Exception {
        var pin = JSON.createObjectNode().put("baseUrl", "https://models.example/v1")
                .put("credentialRef", "MODEL_KEY").put("modelName", "model");
        pin.putObject("parameters").putObject("extras").put("API_KEY", "synthetic");
        String encoded = JSON.writeValueAsString(pin);
        assertThrows(ConfigurationStore.Failure.class, () ->
                CompiledSnapshots.checkedPin(ConfigurationStore.hash(encoded), encoded));
    }
}
