package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * H2, private in-memory archives and a controlled CP HTTP fixture; no model or script execution.
 */
class SkillRuntimeFilesTest {
    SkillPackagesApiTest fixture;
    SkillWorkspaceApi workspace;
    SkillWorkspaceChecks checks;
    SkillPackagesApi.Blobs storage;
    AtomicInteger reads;
    static final byte[] BINARY = {0, (byte) 255, 1, (byte) 128};

    @BeforeEach
    void setup() throws Exception {
        fixture = new SkillPackagesApiTest();
        fixture.setup();
        fixture.db.read(
                c -> {
                    c.createStatement()
                            .execute(
                                    "CREATE ALIAS JSON_VALUE FOR"
                                        + " 'io.agentstudio.platform.channels.MobileHomesTest.jsonValue'");
                    return null;
                });
        reads = new AtomicInteger();
        storage =
                new SkillPackagesApi.Blobs() {
                    public void put(String key, byte[] bytes) throws Exception {
                        fixture.api.blobs.put(key, bytes);
                    }

                    public byte[] get(String key) throws Exception {
                        reads.incrementAndGet();
                        return fixture.api.blobs.get(key);
                    }
                };
        checks = new SkillWorkspaceChecks(null, Set.of(), true);
        workspace = new SkillWorkspaceApi(fixture.resources, storage, checks);
    }

    @AfterEach
    void closeDatabase() throws Exception {
        if (fixture != null && fixture.db != null)
            fixture.db.read(
                    c -> {
                        c.createStatement().execute("SHUTDOWN");
                        return null;
                    });
    }

    ObjectNode document(String marker) throws Exception {
        var document =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("name", "runtime_guide")
                        .put("description", "Controlled reference files")
                        .put("skillType", "instruction");
        document.putArray("files")
                .add(
                        SkillWorkspaceFiles.file(
                                "SKILL.md",
                                ("# Guide "
                                                + marker
                                                + "\n"
                                                + "Read [policy](references/policy.txt) and"
                                                + " [binary](examples/raw.bin).\n")
                                        .getBytes(StandardCharsets.UTF_8)))
                .add(
                        SkillWorkspaceFiles.file(
                                "references/policy.txt",
                                ("Policy " + marker + "\n").getBytes(StandardCharsets.UTF_8)))
                .add(SkillWorkspaceFiles.file("examples/raw.bin", BINARY));
        return document;
    }

    JsonNode publish(JsonNode document, String key) throws Exception {
        var saved = workspace.save(fixture.actor, null, document, key + "-save");
        return release(saved.path("id").asText(), key);
    }

    JsonNode release(String id, String key) throws Exception {
        var detail = workspace.detail(fixture.actor, id);
        return workspace.publish(
                fixture.actor,
                id,
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("expectedRevision", detail.path("draftRevision").asText())
                        .put("contentDigest", detail.path("contentDigest").asText()),
                key + "-publish");
    }

    JsonNode fixed(JsonNode released) throws Exception {
        return new ExecutionResources(fixture.resources)
                .resource(
                        fixture.actor.principal(),
                        "agent-resource",
                        node(
                                Map.of(
                                        "id",
                                        released.path("id").asText(),
                                        "revision",
                                        released.path("version").asText())));
    }

    JsonNode configuration(JsonNode released, String key) throws Exception {
        var definition =
                (ObjectNode) ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
        var member = (ObjectNode) definition.path("members").get(0);
        member.put(
                "systemPrompt",
                "Use the configured runtime guide and its fixed reference files for this controlled"
                        + " test.");
        member.set("model", node(Map.of("id", "controlled", "revision", "1")));
        member.withArray("skills")
                .add(
                        node(
                                Map.of(
                                        "id",
                                        released.path("id").asText(),
                                        "revision",
                                        released.path("version").asText())));
        return new ConfigurationStore(fixture.db.source)
                .save(fixture.actor.principal(), null, null, key, definition);
    }

    DefinitionCompiler compiler() {
        var scope =
                node(
                        Map.of(
                                "environmentId",
                                "controlled",
                                "vaultIds",
                                List.of(),
                                "models",
                                List.of(
                                        Map.of(
                                                "id",
                                                "controlled",
                                                "revision",
                                                "1",
                                                "tenantId",
                                                fixture.actor.tenantId(),
                                                "workspaceId",
                                                fixture.actor.spaceId(),
                                                "configuration",
                                                Map.of(
                                                        "baseUrl",
                                                        "http://127.0.0.1:18107/v1",
                                                        "modelName",
                                                        "controlled",
                                                        "credentialRef",
                                                        "CONTROLLED_MODEL_KEY"))),
                                "mcpBindings",
                                List.of()));
        return new DefinitionCompiler(scope, fixture.resources);
    }

    JsonNode compile(JsonNode configuration) throws Exception {
        return compiler()
                .skillFiles(new SkillRuntimeFiles(fixture.resources, storage)::resolve)
                .compile(fixture.actor.principal(), configuration);
    }

    @Test
    void publishesCompleteTextAndBinaryReferencesWithoutExpandingExecutionPermissions()
            throws Exception {
        assertTrue(checks.capabilities().path("runtimeAttachments").asBoolean());
        assertFalse(checks.capabilities().path("scriptExecution").asBoolean());
        var released = publish(document("v1"), "complete");
        var compiled = compile(configuration(released, "complete-config"));
        var files = compiled.path("definitionFiles");
        assertEquals(3, files.size());
        assertTrue(files.path("skills/runtime_guide/SKILL.md").asText().contains("# Guide v1"));
        assertEquals(
                "Policy v1\n", files.path("skills/runtime_guide/references/policy.txt").asText());
        assertEquals(
                "base64:" + Base64.getEncoder().encodeToString(BINARY),
                files.path("skills/runtime_guide/examples/raw.bin").asText());
        assertFalse(compiled.at("/tools/0/defaultConfig/enabled").asBoolean(true));
        for (var tool : compiled.at("/tools/0/configs")) {
            if (tool.path("enabled").asBoolean())
                assertEquals("load_skill_through_path", tool.path("name").asText());
        }
    }

    @Test
    void aggregateBudgetCountsEncodedUtf8AndDoesNotReduceIndividualPackageLimits()
            throws Exception {
        assertEquals(1048576, SkillWorkspaceFiles.LIMITS.get("maxFileBytes"));
        assertEquals(2097152, SkillWorkspaceFiles.LIMITS.get("maxTotalBytes"));
        assertEquals(8388608, SkillWorkspaceFiles.LIMITS.get("maxDefinitionBytes"));
        var files = ConfigurationStore.JSON.createObjectNode();
        long used = 2;
        used =
                SkillRuntimeFiles.putFile(
                        files, "skills/guide/references/说明.txt", "中文\n\"quoted\"", used);
        assertEquals(ConfigurationStore.JSON.writeValueAsBytes(files).length, used);
        String oneMiB = "a".repeat(1048576);
        for (int i = 0; i < 7; i++)
            used =
                    SkillRuntimeFiles.putFile(
                            files, "skills/guide/references/" + i + ".txt", oneMiB, used);
        assertEquals(ConfigurationStore.JSON.writeValueAsBytes(files).length, used);
        long before = used;
        assertEquals(
                "SKILL_DEFINITION_BUDGET_EXCEEDED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        SkillRuntimeFiles.putFile(
                                                files,
                                                "skills/guide/references/overflow.txt",
                                                oneMiB,
                                                before))
                        .getMessage());
        assertFalse(files.has("skills/guide/references/overflow.txt"));
    }

    @Test
    void newPublicationCannotChangePreviouslyPinnedFilesEvenOnFirstCompilation() throws Exception {
        var first = publish(document("v1"), "first");
        var oldConfiguration = configuration(first, "first-config");
        String id = first.path("id").asText();
        var current = workspace.detail(fixture.actor, id);
        var edit = document("v2").put("expectedRevision", current.path("draftRevision").asText());
        ((ArrayNode) edit.path("files"))
                .set(2, SkillWorkspaceFiles.file("examples/raw.bin", new byte[] {(byte) 255, 7}));
        workspace.save(fixture.actor, id, edit, "second-save");
        var second = release(id, "second");
        assertEquals("2", second.path("version").asText());
        var oldFiles = compile(oldConfiguration).path("definitionFiles");
        var newFiles = compile(configuration(second, "second-config")).path("definitionFiles");
        assertEquals(
                "Policy v1\n",
                oldFiles.path("skills/runtime_guide/references/policy.txt").asText());
        assertEquals(
                "base64:" + Base64.getEncoder().encodeToString(BINARY),
                oldFiles.path("skills/runtime_guide/examples/raw.bin").asText());
        assertEquals(
                "Policy v2\n",
                newFiles.path("skills/runtime_guide/references/policy.txt").asText());
        assertNotEquals(
                oldFiles.path("skills/runtime_guide/examples/raw.bin"),
                newFiles.path("skills/runtime_guide/examples/raw.bin"));
        assertEquals(oldFiles, compile(oldConfiguration).path("definitionFiles"));
    }

    @Test
    void deniesOtherOwnerOtherSpaceAndRevokedMembershipBeforeAnyBlobRead() throws Exception {
        var resource = fixed(publish(document("v1"), "private"));
        var other =
                new Accounts(fixture.db, true)
                        .bootstrap("19900000809", "Controlled-reference-test", "Other test owner");
        String secondSpace = UUID.randomUUID().toString();
        fixture.db.tx(
                c -> {
                    update(
                            c,
                            "INSERT INTO studio_org_tenant_member_view (tenant_id,user_id,role,enabled) VALUES (?,?,'admin',TRUE)",
                            fixture.actor.tenantId(),
                            other.get("userId"));
                    update(
                            c,
                            "INSERT INTO studio_org_space_member_view (space_id,user_id,role,enabled) VALUES (?,?,'admin',TRUE)",
                            fixture.actor.spaceId(),
                            other.get("userId"));
                    update(
                            c,
                            "INSERT INTO studio_org_space_view (id,tenant_id,name,is_default,enabled,created_at) VALUES (?,?,?,FALSE,TRUE,?)",
                            secondSpace,
                            fixture.actor.tenantId(),
                            "Other space",
                            System.currentTimeMillis());
                    update(
                            c,
                            "INSERT INTO studio_org_space_member_view (space_id,user_id,role,enabled) VALUES (?,?,'admin',TRUE)",
                            secondSpace,
                            fixture.actor.userId());
                    return null;
                });
        var resolver = new SkillRuntimeFiles(fixture.resources, storage);
        reads.set(0);
        for (var principal :
                List.of(
                        new WorkspacePrincipal(
                                fixture.actor.tenantId(),
                                fixture.actor.spaceId(),
                                other.get("userId")),
                        new WorkspacePrincipal(
                                fixture.actor.tenantId(), secondSpace, fixture.actor.userId()),
                        new WorkspacePrincipal(
                                other.get("tenantId"),
                                other.get("workspaceId"),
                                other.get("userId")))) {
            assertEquals(
                    "RESOURCE_NOT_FOUND",
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () -> resolver.resolve(principal, resource))
                            .getMessage());
            assertEquals(0, reads.get());
        }
        fixture.db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE space_id=? AND"
                                    + " user_id=?",
                            fixture.actor.spaceId(),
                            fixture.actor.userId());
                    return null;
                });
        assertEquals(
                "WORKSPACE_FORBIDDEN",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> resolver.resolve(fixture.actor.principal(), resource))
                        .getMessage());
        assertEquals(0, reads.get());
    }

    JsonNode alteredResource(JsonNode original, java.util.function.Consumer<ObjectNode> alter)
            throws Exception {
        ObjectNode payload = original.deepCopy();
        Resources.strip(payload);
        alter.accept((ObjectNode) payload.path("manifest"));
        // Deliberately inject a self-consistent database record to isolate archive/index
        // validation.
        return fixture.db.tx(
                c ->
                        fixture.resources.save(
                                c, fixture.actor, "agent-resource", null, payload, null));
    }

    @Test
    void rejectsCorruptArchiveIndexInstructionsAndSuppliedSnapshot() throws Exception {
        var resource = fixed(publish(document("v1"), "corrupt"));
        var resolver = new SkillRuntimeFiles(fixture.resources, storage);
        String archiveHash = resource.at("/manifest/workspaceArchiveHash").asText();
        String key =
                fixture.objects.keySet().stream()
                        .filter(k -> k.endsWith(archiveHash + ".bin"))
                        .findFirst()
                        .orElseThrow();
        byte[] original = fixture.objects.get(key);
        fixture.objects.put(key, "[]".getBytes(StandardCharsets.UTF_8));
        assertEquals(
                "SKILL_ARCHIVE_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> resolver.resolve(fixture.actor.principal(), resource))
                        .getMessage());
        fixture.objects.put(key, original);
        // A self-consistent but shortened manifest fails against the immutable binary.
        var shorter = alteredResource(
                resource, manifest -> ((ArrayNode) manifest.path("files")).remove(1));
        assertEquals(
                "SKILL_ARCHIVE_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> resolver.resolve(fixture.actor.principal(), shorter))
                        .getMessage());
        // A divergent relational file index must fail before any blob is read.
        var indexMismatch = alteredResource(resource, manifest -> {});
        fixture.db.tx(c -> update(c,
                "UPDATE studio_skill_file SET file_size=file_size+1 WHERE version_id=? AND ordinal_no=1",
                indexMismatch.path("versionId").asText()));
        reads.set(0);
        assertEquals(
                "SKILL_FILE_INDEX_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> resolver.resolve(fixture.actor.principal(), indexMismatch))
                        .getMessage());
        assertEquals(0, reads.get());
        var instructionsMismatch =
                alteredResource(
                        resource,
                        manifest -> manifest.put("instructions", "Different instructions"));
        assertEquals(
                "SKILL_INSTRUCTIONS_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        resolver.resolve(
                                                fixture.actor.principal(), instructionsMismatch))
                        .getMessage());
        ObjectNode forged = resource.deepCopy();
        ((ObjectNode) forged.path("manifest")).put("instructions", "Untrusted supplied text");
        reads.set(0);
        assertEquals(
                "SKILL_RESOURCE_SNAPSHOT_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> resolver.resolve(fixture.actor.principal(), forged))
                        .getMessage());
        assertEquals(0, reads.get());
        fixture.db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_res_version_view SET content_hash=? WHERE"
                                    + " resource_id=?",
                            "0".repeat(64),
                            resource.path("id").asText());
                    return null;
                });
        assertEquals(
                "SKILL_RESOURCE_HASH_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> resolver.resolve(fixture.actor.principal(), resource))
                        .getMessage());
        assertEquals(0, reads.get());
    }

    @Test
    void missingReaderStorageOrArchiveNeverCompilesPartialFiles() throws Exception {
        var release = publish(document("v1"), "unavailable");
        var configuration = configuration(release, "unavailable-config");
        var resource = fixed(release);
        assertEquals(
                "SKILL_RUNTIME_FILES_UNAVAILABLE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> compiler().compile(fixture.actor.principal(), configuration))
                        .getMessage());
        assertEquals(
                "SKILL_STORAGE_NOT_CONFIGURED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        compiler()
                                                .skillFiles(
                                                        new SkillRuntimeFiles(
                                                                        fixture.resources, null)
                                                                ::resolve)
                                                .compile(fixture.actor.principal(), configuration))
                        .getMessage());
        var unreadable =
                new SkillPackagesApi.Blobs() {
                    public void put(String key, byte[] value) {
                        fail("Read-only fixture");
                    }

                    public byte[] get(String key) {
                        throw new IllegalStateException("Controlled unavailable storage");
                    }
                };
        assertEquals(
                "SKILL_ARCHIVE_UNAVAILABLE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        new SkillRuntimeFiles(fixture.resources, unreadable)
                                                .resolve(fixture.actor.principal(), resource))
                        .getMessage());
        fixture.objects.clear();
        assertEquals(
                "SKILL_ARCHIVE_MISMATCH",
                assertThrows(ConfigurationStore.Failure.class, () -> compile(configuration))
                        .getMessage());
    }

    @Test
    void runtimeAttachmentsDoNotAuthorizeScriptsAndReservedPathsRemainDraftOnly() throws Exception {
        var script =
                document("script")
                        .put("skillType", "script")
                        .put("entrypoint", "scripts/main.py")
                        .put("pythonTarget", "py311");
        ((ArrayNode) script.path("files"))
                .add(
                        SkillWorkspaceFiles.file(
                                "scripts/main.py",
                                "raise RuntimeError('must never execute')\n"
                                        .getBytes(StandardCharsets.UTF_8)));
        var saved = workspace.save(fixture.actor, null, script, "script-draft");
        var state = workspace.detail(fixture.actor, saved.path("id").asText());
        var validation =
                workspace.validate(
                        fixture.actor,
                        saved.path("id").asText(),
                        node(Map.of("contentDigest", state.path("contentDigest").asText())));
        assertFalse(validation.path("valid").asBoolean());
        assertTrue(validation.toString().contains("SANDBOX_RUNTIME_NOT_AVAILABLE"));
        assertEquals(
                "SKILL_VALIDATION_FAILED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> release(saved.path("id").asText(), "script"))
                        .getMessage());
        int index = 0;
        for (String path :
                List.of(
                        "references/MeMoRy/data.txt",
                        "sessions/state.json",
                        "references/two..dots.txt",
                        "examples/TRACE.LOG.JSONL")) {
            var doc = document("reserved");
            ((ArrayNode) doc.path("files"))
                    .add(
                            SkillWorkspaceFiles.file(
                                    path,
                                    "archived but not executable"
                                            .getBytes(StandardCharsets.UTF_8)));
            var draft = workspace.save(fixture.actor, null, doc, "reserved-" + index++);
            assertEquals("0", draft.path("publishedRevision").asText());
            assertEquals(
                    "SKILL_VALIDATION_FAILED",
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () ->
                                            release(
                                                    draft.path("id").asText(),
                                                    "reserved-publish-"
                                                            + draft.path("id").asText()))
                            .getMessage());
        }
        assertTrue(fixture.resources.list(fixture.actor, "agent-resource").isEmpty());
    }

    @Test
    void officialWorkspaceReceivesBothReferencesAndPublishesBeforeAgentRegistration()
            throws Exception {
        var definition =
                compile(configuration(publish(document("v1"), "transport"), "transport-config"));
        var requests = new ArrayList<Map.Entry<String, JsonNode>>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    var path = exchange.getRequestURI().getPath();
                    requests.add(
                            Map.entry(
                                    exchange.getRequestMethod() + " " + path,
                                    ConfigurationStore.JSON.readTree(exchange.getRequestBody())));
                    Object response =
                            path.equals("/api/workspaces")
                                    ? Map.of("id", "controlled_references")
                                    : path.endsWith("/publish")
                                            ? Map.of(
                                                    "version",
                                                    7,
                                                    "digest",
                                                    "controlled-fixed-digest")
                                            : Map.of("ok", true);
                    byte[] body = ConfigurationStore.JSON.writeValueAsBytes(response);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        try {
            var principal = fixture.actor.principal();
            var scopes =
                    node(
                            List.of(
                                    Map.of(
                                            "tenantId",
                                            principal.tenantId(),
                                            "workspaceId",
                                            principal.workspaceId(),
                                            "userId",
                                            principal.userId(),
                                            "officialTenant",
                                            "controlled",
                                            "officialNamespace",
                                            "references")));
            var client =
                    new OfficialServiceClient(
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                            "controlled-transport-token",
                            scopes);
            var request = ConfigurationStore.JSON.createObjectNode();
            request.set("definition", definition);
            client.request(principal, "POST", "/api/v1/agents", request);
            assertEquals(7, requests.size());
            var uploaded = new LinkedHashMap<String, String>();
            for (var entry : requests)
                if (entry.getKey().startsWith("PUT "))
                    uploaded.put(
                            entry.getValue().path("path").asText(),
                            entry.getValue().path("content").asText());
            assertEquals(4, uploaded.size());
            assertEquals("Policy v1\n", uploaded.get("skills/runtime_guide/references/policy.txt"));
            assertEquals(
                    "base64:" + Base64.getEncoder().encodeToString(BINARY),
                    uploaded.get("skills/runtime_guide/examples/raw.bin"));
            assertEquals(
                    "POST /api/workspaces/controlled_references/publish", requests.get(5).getKey());
            assertEquals("POST /api/v1/agents", requests.get(6).getKey());
            var registered = requests.get(6).getValue().path("definition");
            assertFalse(registered.has("definitionFiles"));
            assertEquals(7, registered.at("/workspaceBinding/version").asInt());
            assertEquals(
                    "controlled-fixed-digest", registered.at("/workspaceBinding/digest").asText());
            client.request(principal, "POST", "/api/v1/agents", request);
            assertEquals(
                    8,
                    requests.size(),
                    "An identical immutable definition reuses its published workspace");
            for (String path :
                    List.of(
                            "skills/runtime_guide/../../escape",
                            "skills/runtime_guide/inputs/data.txt",
                            "skills/runtime_guide/references/TRACE.LOG.JSONL")) {
                ObjectNode invalid = definition.deepCopy();
                ((ObjectNode) invalid.path("definitionFiles")).put(path, "never uploaded");
                var rejected = ConfigurationStore.JSON.createObjectNode();
                rejected.set("definition", invalid);
                assertEquals(
                        "SKILL_FILE_NOT_AUTHORIZED",
                        assertThrows(
                                        ConfigurationStore.Failure.class,
                                        () ->
                                                client.request(
                                                        principal,
                                                        "POST",
                                                        "/api/v1/agents",
                                                        rejected))
                                .getMessage());
                assertEquals(
                        8,
                        requests.size(),
                        "Unsafe definition is rejected before any HTTP request");
            }
            ObjectNode oversized = definition.deepCopy();
            var oversizedFiles = oversized.putObject("definitionFiles");
            for (int i = 0; i < 8; i++)
                oversizedFiles.put(
                        "skills/runtime_guide/references/" + i + ".txt", "a".repeat(1048576));
            var oversizedRequest = ConfigurationStore.JSON.createObjectNode();
            oversizedRequest.set("definition", oversized);
            assertEquals(
                    "SKILL_DEFINITION_BUDGET_EXCEEDED",
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () ->
                                            client.request(
                                                    principal,
                                                    "POST",
                                                    "/api/v1/agents",
                                                    oversizedRequest))
                            .getMessage());
            assertEquals(8, requests.size(), "Aggregate budget is checked before staging HTTP");
        } finally {
            server.stop(0);
        }
    }
}
