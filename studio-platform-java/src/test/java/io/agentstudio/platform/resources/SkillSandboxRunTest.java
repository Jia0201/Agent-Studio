package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.*;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** H2, private in-memory archives, a static parser and a synthetic script node. */
class SkillSandboxRunTest {
    private final SkillRuntimeFilesTest runtime = new SkillRuntimeFilesTest();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<JsonNode> sent = new AtomicReference<>();
    private final String output = id(), key = id();
    private SkillPackagesApiTest fixture;
    private SkillWorkspaceApi workspace;
    private SkillScripts scripts;
    private SkillSandboxRun runs;
    private ObjectNode document, policyFile, request;
    private String skill;

    @BeforeEach
    void setup() throws Exception {
        runtime.setup();
        fixture = runtime.fixture;
        document = fixture.input();
        policyFile = JSON.createObjectNode();
        policyFile.putArray("policies").add(fixture.policy);
        policyFile.putArray("approvals").addObject().put("userId", fixture.actor.userId())
                .put("policyVersionId", fixture.policy.path("id").asText())
                .put("entrypoint", document.path("entrypoint").asText())
                .put("packageHash", document.path("packageHash").asText());
        document.remove(List.of("instructions", "packageHash", "idempotencyKey"));
        document.put("skillType", "script").put("pythonTarget", "py311");
        scripts = new SkillScripts(policyFile);
        String tool = System.getProperty("studio.test.ruff", "");
        var checks = new SkillWorkspaceChecks(tool.isBlank() ? null : Path.of(tool), Set.of("STUDIO_INPUT"));
        workspace = new SkillWorkspaceApi(fixture.resources, runtime.storage, checks, scripts);
        runs = runs(scripts, spec -> {
            sent.set(spec);
            calls.incrementAndGet();
            return output;
        });
        var draft = workspace.save(fixture.actor, null, document, "new");
        skill = draft.path("id").asText();
        request = JSON.createObjectNode().put("expectedRevision", "1");
        request.set("contentDigest", draft.get("contentDigest"));
        request.putObject("input").put("sample", id());
    }

    private SkillSandboxRun runs(SkillScripts approval, SkillExecution.Sandbox client) {
        var packages = new SkillPackagesApi(fixture.resources, runtime.storage, approval);
        return new SkillSandboxRun(workspace, approval, new SkillExecution(packages, approval, client),
                new Semaphore(2));
    }

    @AfterEach
    void close() throws Exception {
        runtime.closeDatabase();
    }

    private static void requireRuff() {
        Assumptions.assumeFalse(System.getProperty("studio.test.ruff", "").isBlank());
    }

    @Test
    void onlyTheSharedContractAndNonSecretTestInputAreAccepted() throws Exception {
        var examples = JSON.readTree(Files.readString(Path.of("../studio-contracts/fixtures/skill-builder.json")));
        var valid = (ObjectNode) examples.path("run");
        SkillSandboxRun.validate(valid);
        for (var change : examples.path("invalidRun")) {
            var invalid = valid.deepCopy();
            invalid.setAll((ObjectNode) change);
            assertThrows(Failure.class, () -> SkillSandboxRun.validate(invalid));
        }
        for (String invalid : List.of("bad", "1-2-3-4-5", "AAAAAAAA-0000-4000-8000-000000000001"))
            assertThrows(Failure.class, () -> runs.run(fixture.actor, skill, invalid, request));
        request.putObject("input").putObject("nested").put("apiKey", id());
        assertEquals("USE_CREDENTIAL_REFERENCE", assertThrows(Failure.class,
                () -> runs.run(fixture.actor, skill, key, request)).getMessage());
        request.putObject("input").put("data", "a".repeat(65536));
        assertEquals(413, assertThrows(Failure.class, () -> runs.run(fixture.actor, skill, key, request)).status);
        assertEquals(0, calls.get());
    }

    @Test
    void dispatchesOnlyTheApprovedSnapshotAndReadsTheEncryptedReceiptAcrossRevisions() throws Exception {
        requireRuff();
        var result = runs.run(fixture.actor, skill, key, request);
        assertEquals(output, result.path("output").asText());
        assertEquals(5, result.size());
        assertEquals("succeeded", result.path("status").asText());
        assertEquals(key, result.path("operationId").asText());
        assertEquals(request.path("contentDigest"), result.path("contentDigest"));
        assertEquals(fixture.input().path("packageHash"), result.path("packageHash"));
        var spec = sent.get();
        assertEquals(fixture.input().path("files"), spec.path("files"));
        assertEquals(fixture.policy.path("image"), spec.path("image"));
        assertEquals("deny", spec.at("/network/mode").asText());
        assertEquals(request.path("input"), spec.path("input"));
        assertEquals(fixture.actor.userId(), spec.path("ownerUserId").asText());
        assertEquals(0, fixture.resources.list(fixture.actor, "agent-resource").size());
        var row = fixture.db.read(c -> one(c,
                "SELECT response_json FROM studio_biz_request_view WHERE request_key=?", key));
        assertFalse(text(row, "response_json").contains(output));
        assertFalse(text(row, "response_json").contains(request.at("/input/sample").asText()));
        workspace.save(fixture.actor, skill, document.put("expectedRevision", "1").put("description", "new"), id());
        int reads = runtime.reads.get();
        assertEquals(result, runs.result(fixture.actor, skill, key));
        assertEquals(result, runs.run(fixture.actor, skill, key, request));
        assertEquals(reads, runtime.reads.get());
        var changed = request.deepCopy();
        changed.putObject("input");
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(Failure.class,
                () -> runs.run(fixture.actor, skill, key, changed)).getMessage());
        assertEquals(404, assertThrows(Failure.class, () -> runs.result(fixture.actor, id(), key)).status);
        policyFile.withArray("approvals").removeAll();
        var revoked = runs(new SkillScripts(policyFile), spec2 -> fail("Revoked script"));
        assertEquals(403, assertThrows(Failure.class, () -> revoked.result(fixture.actor, skill, key)).status);
        assertEquals(1, calls.get());
    }

    @Test
    void workbenchAdmitsAnAuthenticatedPreviewOverTheApprovedNodeProtocol() throws Exception {
        requireRuff();
        policyFile.putArray("draftGrants").addObject().put("userId", fixture.actor.userId())
                .set("policyVersionId", fixture.policy.get("id"));
        scripts = new SkillScripts(policyFile);
        String session = Passwords.token(), nodeKey = Passwords.token();
        long now = System.currentTimeMillis();
        fixture.db.tx(c -> update(c, """
                INSERT INTO studio_auth_session_view
                    (token_hash,user_id,space_id,expires_at,last_seen,revoked) VALUES (?,?,?,?,?,FALSE)
                """, Passwords.digest(session), fixture.actor.userId(), fixture.actor.spaceId(), now + 600000, now));
        var node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        node.createContext("/internal/sandbox/approved-executions", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                sent.set(JSON.readTree(exchange.getRequestBody()));
                if (!("Bearer " + nodeKey).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        || !"runsc".equals(exchange.getRequestHeaders().getFirst("X-Required-Runtime"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                byte[] bytes = JSON.writeValueAsBytes(Map.of("status", "succeeded", "exitCode", 0, "stdout", output));
                exchange.getResponseHeaders().set("X-Sandbox-Runtime", "runsc");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        node.start();
        try (var workbench = new WorkbenchFixture(new Accounts(fixture.db, true), fixture.resources,
                Set.of(WorkspaceHttpApiTest.ORIGIN), false)) {
            var config = new PlatformConfiguration(Map.of("STUDIO_SKILL_SANDBOX_ENABLED", "true",
                    "STUDIO_SKILL_EXECUTION_TOKEN", id(),
                    "SKILL_SANDBOX_AUTH_KEY", nodeKey,
                    "SKILL_SANDBOX_URL", "http://127.0.0.1:" + node.getAddress().getPort()));
            var packages = new SkillPackagesApi(fixture.resources, runtime.storage, scripts);
            var access = new InternalSkillAccess(config, packages, scripts);
            workbench.skillWorkspaces = new SkillWorkspaceApi(
                    fixture.resources, runtime.storage, workspace.checks, scripts, access);
            assertTrue(workbench.skillWorkspaces.detail(fixture.actor, skill)
                    .at("/capabilities/scriptExecution").asBoolean());
            try (var server = new PlatformServer(0, new ConfigurationStore(fixture.db.source),
                    Map.of(), null, workbench.build())) {
                server.start();
                String path = "http://127.0.0.1:" + server.port() + "/api/skill-workspaces/" + skill + "/sandbox-run";
                var client = HttpClient.newHttpClient();
                var builder = HttpRequest.newBuilder(URI.create(path))
                        .header("Content-Type", "application/json").header("Idempotency-Key", key)
                        .header("Cookie", "studio_session=" + session)
                        .POST(HttpRequest.BodyPublishers.ofString(json(request)));
                var response = HttpResponse.BodyHandlers.ofString();
                assertEquals(403, client.send(builder.build(), response).statusCode());
                assertEquals(0, calls.get());
                var submit = builder.header("Origin", WorkspaceHttpApiTest.ORIGIN)
                        .header("X-Studio-Request", "1").build();
                var result = client.send(submit, response);
                assertEquals(200, result.statusCode());
                assertEquals(output, JSON.readTree(result.body()).path("output").asText());
                var read = HttpRequest.newBuilder(URI.create(path + "/" + key))
                        .header("Cookie", "studio_session=" + session).GET().build();
                assertEquals(result.body(), client.send(read, response).body());
                assertEquals(result.body(), client.send(submit, response).body());
                assertEquals(1, calls.get());
                assertFalse(sent.get().toString().contains(session) || sent.get().toString().contains(nodeKey));
                assertEquals(fixture.input().path("files"), sent.get().path("files"));

                // The unsaved path shares the authenticated node, but has its own receipt namespace.
                var preview = URI.create("http://127.0.0.1:" + server.port()
                        + "/api/skill-workspaces/sandbox-preview");
                var edited = document.deepCopy();
                edited.withArray("files").set(1, fixture.file("scripts/main.py", "print('edit')\n"));
                var body = JSON.createObjectNode();
                body.set("document", edited);
                var check = HttpRequest.newBuilder(URI.create(preview + "/validate"))
                        .header("Content-Type", "application/json")
                        .header("Origin", WorkspaceHttpApiTest.ORIGIN).header("X-Studio-Request", "1")
                        .header("Cookie", "studio_session=" + session)
                        .POST(HttpRequest.BodyPublishers.ofString(json(body))).build();
                var validation = client.send(check, response);
                assertEquals(200, validation.statusCode());
                var checked = JSON.readTree(validation.body());
                assertTrue(checked.path("valid").asBoolean());
                body.set("input", request.get("input"));
                var run = HttpRequest.newBuilder(check, (name, value) -> true).uri(preview)
                        .POST(HttpRequest.BodyPublishers.ofString(json(body)));
                assertEquals(400, client.send(run.build(), response).statusCode());
                var attempt = run.header("Idempotency-Key", key).build();
                var duplicate = run.header("Idempotency-Key", id()).build();
                assertEquals(400, client.send(duplicate, response).statusCode());
                var noOrigin = HttpRequest.newBuilder(attempt, (name, value) -> !name.equalsIgnoreCase("Origin"));
                assertEquals(403, client.send(noOrigin.build(), response).statusCode());
                assertEquals(1, calls.get());
                var executed = client.send(attempt, response);
                assertEquals(200, executed.statusCode());
                var nowEdited = JSON.readTree(executed.body());
                assertEquals(checked.path("contentDigest"), nowEdited.path("contentDigest"));
                assertEquals(checked.path("packageHash"), nowEdited.path("packageHash"));
                assertNotEquals(request.get("contentDigest"), nowEdited.get("contentDigest"));
                assertEquals(edited.path("files"), sent.get().path("files"));
                var lookup = HttpRequest.newBuilder(URI.create(preview + "/" + key))
                        .header("Cookie", "studio_session=" + session).GET().build();
                assertEquals(executed.body(), client.send(lookup, response).body());
                assertEquals(executed.body(), client.send(attempt, response).body());
                assertEquals(result.body(), client.send(read, response).body());
                assertEquals(2, calls.get());
            }
        } finally {
            node.stop(0);
        }
    }

    @Test
    void draftLookupCannotRedispatchAnExecutionRejectedBeforeStart() throws Exception {
        requireRuff();
        var busy = runs(scripts, spec -> {
            calls.incrementAndGet();
            throw new SkillExecution.AtCapacity();
        });
        assertEquals("SKILL_EXECUTION_BUSY", assertThrows(Failure.class,
                () -> busy.run(fixture.actor, skill, key, request)).getMessage());
        assertEquals("SKILL_EXECUTION_BUSY", assertThrows(Failure.class,
                () -> runs.result(fixture.actor, skill, key)).getMessage());
        assertEquals(1, calls.get());
        assertEquals(runs.run(fixture.actor, skill, key, request), runs.result(fixture.actor, skill, key));
        assertEquals(2, calls.get());
    }

    @Test
    void timeoutsStayUnknownAndNeitherLookupNorDuplicateSubmissionDispatchesAgain() throws Exception {
        requireRuff();
        var failed = runs(scripts, spec -> {
            calls.incrementAndGet();
            throw new java.io.IOException();
        });
        assertEquals("SKILL_EXECUTION_UNKNOWN", assertThrows(Failure.class,
                () -> failed.run(fixture.actor, skill, key, request)).getMessage());
        assertEquals("SKILL_EXECUTION_UNKNOWN", assertThrows(Failure.class,
                () -> runs.result(fixture.actor, skill, key)).getMessage());
        assertEquals("SKILL_EXECUTION_UNKNOWN", assertThrows(Failure.class,
                () -> runs.run(fixture.actor, skill, key, request)).getMessage());
        assertEquals(1, calls.get());
    }

    @Test
    void aConcurrentEditDuringArchiveRetrievalInvalidatesTheAdmission() throws Exception {
        requireRuff();
        var storage = new SkillPackagesApi.Blobs() {
            public void put(String name, byte[] bytes) {
                fail("A test run must not publish or store another archive");
            }

            public byte[] get(String name) throws Exception {
                workspace.save(fixture.actor, skill,
                        document.put("expectedRevision", "1").put("description", "Concurrent edit"), id());
                return runtime.storage.get(name);
            }
        };
        var concurrent = new SkillWorkspaceApi(fixture.resources, storage, workspace.checks, scripts);
        var packages = new SkillPackagesApi(fixture.resources, storage, scripts);
        var client = new SkillExecution(packages, scripts, spec -> fail("Stale script"));
        var runner = new SkillSandboxRun(concurrent, scripts, client, new Semaphore(2));
        assertEquals("SKILL_DRAFT_VERSION_CONFLICT", assertThrows(Failure.class,
                () -> runner.run(fixture.actor, skill, key, request)).getMessage());
        assertEquals(404, assertThrows(Failure.class, () -> runner.result(fixture.actor, skill, key)).status);
    }

    @Test
    void missingStaticValidationBlocksEvenApprovedBytes() throws Exception {
        var disabled = new SkillWorkspaceApi(fixture.resources, runtime.storage,
                new SkillWorkspaceChecks(null, Set.of()), scripts);
        var client = new SkillExecution(fixture.api, scripts, spec -> fail("Unchecked script"));
        var runner = new SkillSandboxRun(disabled, scripts, client, new Semaphore(2));
        assertEquals("SKILL_VALIDATION_FAILED", assertThrows(Failure.class,
                () -> runner.run(fixture.actor, skill, key, request)).getMessage());
        assertEquals(404, assertThrows(Failure.class, () -> runner.result(fixture.actor, skill, key)).status);
    }

    @Test
    void staleDigestRevisionWrongTypeUnapprovedAndRevokedMembershipNeverReachTheNode() throws Exception {
        assertEquals("SKILL_CONTENT_CHANGED", assertThrows(Failure.class, () -> runs.run(
                fixture.actor, skill, key, request.deepCopy().put("contentDigest", "a".repeat(64)))).getMessage());
        assertEquals("SKILL_DRAFT_VERSION_CONFLICT", assertThrows(Failure.class, () -> runs.run(
                fixture.actor, skill, key, request.deepCopy().put("expectedRevision", "2"))).getMessage());
        var instructions = workspace.save(fixture.actor, null, runtime.document("instructions"), id());
        var body = request.deepCopy();
        body.set("contentDigest", instructions.get("contentDigest"));
        assertEquals("SKILL_SCRIPT_REQUIRED", assertThrows(Failure.class, () -> runs.run(
                fixture.actor, instructions.path("id").asText(), key, body)).getMessage());
        document.withArray("files").set(1, fixture.file("scripts/main.py", "print(1)\n"));
        var changed = workspace.save(fixture.actor, skill, document.put("expectedRevision", "1"), id());
        request.put("expectedRevision", "2").set("contentDigest", changed.get("contentDigest"));
        assertEquals("SKILL_SCRIPT_NOT_APPROVED", assertThrows(Failure.class,
                () -> runs.run(fixture.actor, skill, key, request)).getMessage());
        assertEquals(404, assertThrows(Failure.class, () -> runs.result(fixture.actor, skill, key)).status);
        fixture.db.tx(c -> update(c, "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE user_id=?",
                fixture.actor.userId()));
        assertEquals(403, assertThrows(Failure.class, () -> runs.run(fixture.actor, skill, key, request)).status);
        assertEquals(403, assertThrows(Failure.class, () -> runs.result(fixture.actor, skill, key)).status);
        assertEquals(0, calls.get());
    }
}
