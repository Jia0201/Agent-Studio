package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** In-memory workspace, no saved Skill, synthetic node. Ruff parses data, never runs it. */
class SkillPreviewRunTest {
    private final SkillRuntimeFilesTest runtime = new SkillRuntimeFilesTest();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<JsonNode> sent = new AtomicReference<>();
    private final String output = id(), key = id();
    private final Semaphore slots = new Semaphore(1);
    private SkillPackagesApiTest fixture;
    private Accounts.Actor owner;
    private ObjectNode config, doc, request;
    private SkillScripts scripts;
    private SkillWorkspaceApi workspace;
    private SkillPreviewRun preview;

    @BeforeEach
    void setup() throws Exception {
        runtime.setup();
        fixture = runtime.fixture;
        owner = fixture.actor;
        doc = fixture.input();
        doc.remove(List.of("instructions", "packageHash", "idempotencyKey"));
        doc.put("pythonTarget", "py311");
        request = JSON.createObjectNode();
        request.set("document", doc);
        request.putObject("input").put("sample", id());
        config = JSON.createObjectNode();
        config.putArray("policies").add(fixture.policy);
        config.putArray("approvals");
        config.putArray("draftGrants").addObject().put("userId", owner.userId())
                .set("policyVersionId", fixture.policy.get("id"));
        scripts = new SkillScripts(config);
        String tool = System.getProperty("studio.test.ruff", "");
        var checks = new SkillWorkspaceChecks(tool.isBlank() ? null : Path.of(tool), Set.of());
        workspace = new SkillWorkspaceApi(fixture.resources, runtime.storage, checks, scripts);
        preview = runner(scripts, spec -> {
            calls.incrementAndGet();
            sent.set(spec);
            return output;
        });
    }

    @AfterEach
    void close() throws Exception {
        runtime.closeDatabase();
    }

    private SkillPreviewRun runner(SkillScripts grants, SkillExecution.Sandbox client) {
        var packages = new SkillPackagesApi(fixture.resources, runtime.storage, grants);
        return new SkillSandboxRun(workspace, grants, new SkillExecution(packages, grants, client), slots).preview;
    }

    private static void requireRuff() {
        Assumptions.assumeFalse(System.getProperty("studio.test.ruff", "").isBlank());
    }

    private ObjectNode validationBody() {
        return JSON.createObjectNode().set("document", doc);
    }

    @Test
    void draftGrantsArePerOwnerAndDenyNetworkPolicyAndNeverAuthorizePublication() throws Exception {
        String policy = fixture.policy.path("id").asText();
        var other = fixture.policy.deepCopy().put("id", id());
        config.withArray("policies").add(other);
        var grants = new SkillScripts(config);
        assertTrue(grants.draftAllowed(owner.principal(), policy));
        assertFalse(grants.draftAllowed(owner.principal(), other.path("id").asText()));
        assertFalse(grants.draftAllowed(new WorkspacePrincipal(id(), owner.spaceId(), owner.userId()), policy));
        assertFalse(grants.draftAllowed(new WorkspacePrincipal(owner.tenantId(), id(), owner.userId()), policy));
        assertFalse(grants.draftAllowed(new WorkspacePrincipal(owner.tenantId(), owner.spaceId(), id()), policy));
        assertNull(grants.pythonPolicy(owner.principal()));
        String hash = SkillPackagesApi.packageHash(doc.path("files"));
        assertEquals("SKILL_SCRIPT_NOT_APPROVED", assertThrows(Failure.class,
                () -> grants.publication(owner.principal(), doc, hash)).getMessage());
        var published = JSON.createObjectNode().put("type", "skill");
        published.putObject("manifest").put("name", "test").put("executionMode", "sandbox")
                .put("scriptsDeclared", true).put("packageHash", hash).put("policyVersionId", policy)
                .put("entrypoint", doc.path("entrypoint").asText()).put("policyDigest", SkillScripts.digest(fixture.policy));
        assertFalse(grants.bindable(owner.principal(), published));
        var api = new SkillPackagesApi(fixture.resources, runtime.storage, grants);
        JsonNode response = JSON.valueToTree(api.policies(owner));
        assertTrue(response.at("/items/0/draftExecution").booleanValue());
        assertTrue(response.at("/items/1/draftExecution").isBoolean());
        assertFalse(response.at("/items/1/draftExecution").booleanValue());
        assertFalse(response.toString().contains(owner.userId()));
        assertFalse(response.toString().contains(owner.tenantId()));
        assertFalse(response.toString().contains(owner.spaceId()));
        config.withArray("draftGrants").addObject().put("userId", owner.userId())
                .set("policyVersionId", other.get("id"));
        assertTrue(new SkillScripts(config).draftAllowed(owner.principal(), other.path("id").asText()));
    }

    @Test
    void invalidDraftGrantsAndNetworkedPoliciesFailClosed() {
        assertThrows(Failure.class, () -> new SkillScripts(config.deepCopy().put("draftGrants", true)));
        var duplicate = config.deepCopy();
        duplicate.withArray("draftGrants").add(config.at("/draftGrants/0"));
        assertThrows(Failure.class, () -> new SkillScripts(duplicate));
        for (String field : List.of("userId", "policyVersionId", "extra")) {
            var invalid = config.deepCopy();
            ((ObjectNode) invalid.at("/draftGrants/0")).put(field, "*");
            assertThrows(Failure.class, () -> new SkillScripts(invalid));
        }
        var unknown = config.deepCopy();
        ((ObjectNode) unknown.at("/draftGrants/0")).put("policyVersionId", id());
        assertThrows(Failure.class, () -> new SkillScripts(unknown));
        ((ObjectNode) fixture.policy.get("network")).put("mode", "approved_https");
        assertThrows(Failure.class, () -> new SkillScripts(config));
    }

    @Test
    void fixedApprovalsAndGeneratedPythonDoNotGrantPreview() throws Exception {
        config.remove("draftGrants");
        config.putArray("pythonGrants").addObject().put("userId", owner.userId())
                .set("policyVersionId", fixture.policy.get("id"));
        String hash = SkillPackagesApi.packageHash(doc.path("files"));
        config.withArray("approvals").addObject().put("userId", owner.userId())
                .put("packageHash", hash).put("entrypoint", doc.path("entrypoint").asText())
                .set("policyVersionId", fixture.policy.get("id"));
        var grants = new SkillScripts(config);
        assertEquals(fixture.policy, grants.pythonPolicy(owner.principal()));
        assertEquals(fixture.policy, grants.approvedPolicy(owner.principal(), doc, hash));
        var api = new SkillPackagesApi(fixture.resources, runtime.storage, grants);
        assertFalse(JSON.valueToTree(api.policies(owner)).at("/items/0/draftExecution").asBoolean(true));
        var denied = runner(grants, spec -> fail("No draft grant"));
        assertEquals("SKILL_DRAFT_EXECUTION_NOT_AUTHORIZED", assertThrows(Failure.class,
                () -> denied.run(owner, key, request)).getMessage());
        assertEquals(404, assertThrows(Failure.class, () -> denied.result(owner, key)).status);
    }

    @Test
    void rejectsRuntimeOverridesSecretInputBadHashesAndNonScriptsBeforeDispatch() throws Exception {
        for (String field : List.of("fileAccess", "resourceVersionId", "tenantId", "policyVersionId", "image"))
            assertEquals(400, assertThrows(Failure.class,
                    () -> preview.run(owner, key, request.deepCopy().put(field, id()))).status);
        for (String field : List.of("packageHash", "expectedRevision", "basePublishedRevision", "network")) {
            var body = request.deepCopy();
            ((ObjectNode) body.get("document")).put(field, "1");
            assertEquals(400, assertThrows(Failure.class, () -> preview.run(owner, key, body)).status);
            body.remove("input");
            assertEquals(400, assertThrows(Failure.class, () -> workspace.validatePreview(owner, body)).status);
        }
        var secretInput = request.deepCopy();
        secretInput.putObject("input").putObject("nested").put("apiKey", id());
        assertEquals("USE_CREDENTIAL_REFERENCE", assertThrows(Failure.class,
                () -> preview.run(owner, key, secretInput)).getMessage());
        var oversized = request.deepCopy();
        oversized.putObject("input").put("data", "a".repeat(65536));
        assertEquals(413, assertThrows(Failure.class, () -> preview.run(owner, key, oversized)).status);
        assertEquals(400, assertThrows(Failure.class, () -> preview.run(owner, "bad", request)).status);
        var originalEntry = doc.remove("entrypoint");
        assertEquals("SKILL_SCRIPT_REQUIRED", assertThrows(Failure.class,
                () -> preview.run(owner, key, request)).getMessage());
        doc.set("entrypoint", originalEntry);
        ((ObjectNode) doc.at("/files/1")).put("sha256", "a".repeat(64));
        assertEquals("SKILL_FILE_HASH_MISMATCH", assertThrows(Failure.class,
                () -> preview.run(owner, key, request)).getMessage());
        assertEquals(0, calls.get());
    }

    @Test
    void staticValidationWorksWithoutANodeAndExecutionRequiresItToPass() throws Exception {
        var denied = new SkillWorkspaceApi(fixture.resources, null, new SkillWorkspaceChecks(null, Set.of()));
        var unchecked = doc.deepCopy();
        unchecked.remove("policyVersionId");
        var result = denied.validatePreview(owner, JSON.createObjectNode().set("document", unchecked));
        assertFalse(result.path("valid").asBoolean());
        assertTrue(result.path("issues").toString().contains("PYTHON_CHECK_UNAVAILABLE"));
        doc.put("entrypoint", "missing.py");
        assertTrue(workspace.validatePreview(owner, validationBody()).path("issues").toString()
                .contains("PYTHON_ENTRY_REQUIRED"));
        assertEquals("SKILL_VALIDATION_FAILED", assertThrows(Failure.class,
                () -> preview.run(owner, key, request)).getMessage());
        doc.put("entrypoint", "scripts/main.py");
        doc.withArray("files").set(1, fixture.file("scripts/main.py", "def broken(:\n"));
        assertFalse(workspace.validatePreview(owner, validationBody()).path("valid").asBoolean());
        assertEquals("SKILL_VALIDATION_FAILED", assertThrows(Failure.class,
                () -> preview.run(owner, key, request)).getMessage());
        assertEquals(404, assertThrows(Failure.class, () -> preview.result(owner, key)).status);
        assertEquals(0, calls.get());
    }

    @Test
    void editsRunWithoutSavingAndReceiptTracksTheExactSnapshotAndCurrentAccess() throws Exception {
        requireRuff();
        var validation = workspace.validatePreview(owner, validationBody());
        assertTrue(validation.path("valid").asBoolean());
        assertFalse(validation.path("runtimeVerified").asBoolean());
        var result = preview.run(owner, key, request);
        assertEquals(5, result.size());
        assertEquals("succeeded", result.path("status").asText());
        assertEquals(output, result.path("output").asText());
        assertEquals(key, result.path("operationId").asText());
        assertEquals(validation.path("contentDigest"), result.path("contentDigest"));
        assertEquals(validation.path("packageHash"), result.path("packageHash"));
        assertEquals(fixture.input().path("files"), sent.get().path("files"));
        assertEquals(fixture.policy.path("image"), sent.get().path("image"));
        assertEquals(owner.userId(), sent.get().path("ownerUserId").asText());
        assertEquals("deny", sent.get().at("/network/mode").asText());
        assertFalse(sent.get().has("attachments"));
        assertFalse(sent.get().has("collectArtifacts"));
        assertEquals(request.get("input"), sent.get().get("input"));
        var row = fixture.db.read(c -> one(c,
                "SELECT response_json FROM studio_biz_request_view WHERE request_key=?", key));
        var saved = text(row, "response_json");
        assertTrue(saved.contains("encryptedOutput"));
        for (String value : List.of(output, request.at("/input/sample").asText(),
                doc.at("/files/1/contentBase64").asText()))
            assertFalse(saved.contains(value));
        assertEquals(result, preview.run(owner, key, request));
        assertEquals(result, preview.result(owner, key));
        var changed = request.deepCopy();
        changed.putObject("input");
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(Failure.class,
                () -> preview.run(owner, key, changed)).getMessage());
        doc.withArray("files").set(1, fixture.file("scripts/main.py", "print(1)\n"));
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(Failure.class,
                () -> preview.run(owner, key, request)).getMessage());
        var edited = preview.run(owner, id(), request);
        assertNotEquals(result.get("contentDigest"), edited.get("contentDigest"));
        assertNotEquals(result.get("packageHash"), edited.get("packageHash"));
        assertEquals(0, fixture.resources.list(owner, SkillWorkspaceApi.KIND).size());
        assertEquals(0, fixture.resources.list(owner, "agent-resource").size());
        assertEquals(0, fixture.writes.get());
        assertEquals(0, runtime.reads.get());
        fixture.policy.put("timeoutSeconds", 11);
        var replaced = runner(new SkillScripts(config), spec -> fail("Changed policy"));
        assertEquals("SKILL_RESOURCE_HASH_MISMATCH", assertThrows(Failure.class,
                () -> replaced.result(owner, key)).getMessage());
        config.remove("draftGrants");
        var revoked = runner(new SkillScripts(config), spec -> fail("Revoked"));
        assertEquals(403, assertThrows(Failure.class, () -> revoked.result(owner, key)).status);
        fixture.db.tx(c -> update(c, "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE user_id=?",
                owner.userId()));
        assertEquals(403, assertThrows(Failure.class, () -> preview.result(owner, key)).status);
        assertEquals(403, assertThrows(Failure.class, () -> preview.run(owner, id(), request)).status);
        assertEquals(2, calls.get());
    }

    @Test
    void onlyBoundFailuresAreTerminalAndNeverDiscloseOutputOrRedispatch() throws Exception {
        requireRuff();
        var node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var mode = new AtomicReference<>("script");
        var seen = new AtomicReference<String>();
        node.createContext("/internal/sandbox/approved-executions", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                seen.set(exchange.getRequestHeaders().getFirst("X-Studio-Skill-Preview"));
                var spec = JSON.readTree(exchange.getRequestBody());
                String kind = mode.get();
                var body = JSON.createObjectNode()
                        .put("executionId", kind.equals("wrong-id") ? id() : spec.path("executionId").textValue())
                        .put("error", kind.equals("timeout") ? "SKILL_PREVIEW_TIMEOUT" : "SKILL_PREVIEW_SCRIPT_FAILED");
                if (kind.equals("extra")) body.put("stderr", id());
                if (kind.equals("unknown")) body.put("error", "UNRECOGNIZED");
                var bytes = JSON.writeValueAsBytes(body);
                exchange.getResponseHeaders().add("X-Sandbox-Runtime", kind.equals("runtime") ? "other" : "runsc");
                exchange.sendResponseHeaders(422, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        node.start();
        try {
            var client = InternalSkillAccess.client(URI.create("http://127.0.0.1:" + node.getAddress().getPort()),
                    id(), "runsc");
            var user = runner(scripts, client);
            for (var scenario : List.of("script", "timeout", "wrong-id", "extra", "runtime", "unknown")) {
                mode.set(scenario);
                int before = calls.get();
                var operation = id();
                var error = assertThrows(Failure.class, () -> user.run(owner, operation, request));
                var expected = switch (scenario) {
                    case "script" -> "SKILL_PREVIEW_SCRIPT_FAILED";
                    case "timeout" -> "SKILL_PREVIEW_TIMEOUT";
                    default -> "SKILL_EXECUTION_UNKNOWN";
                };
                assertEquals("1", seen.get());
                assertEquals(expected, error.getMessage());
                assertEquals(expected.equals("SKILL_EXECUTION_UNKNOWN") ? 502 : 422, error.status);
                assertEquals(expected, assertThrows(Failure.class, () -> user.result(owner, operation)).getMessage());
                assertEquals(expected, assertThrows(Failure.class, () -> user.run(owner, operation, request)).getMessage());
                assertEquals(before + 1, calls.get());
            }
            mode.set("script");
            assertEquals("SKILL_NODE_REJECTED", assertThrows(Failure.class, () -> client.execute(
                    JSON.createObjectNode().put("executionId", id()).put("timeoutSeconds", 1))).getMessage());
            assertNull(seen.get());
        } finally {
            node.stop(0);
        }
    }

    @Test
    void previewLookupReportsBusyWithoutDispatchAndAnExplicitRetryCanFinish() throws Exception {
        requireRuff();
        var busy = runner(scripts, spec -> {
            calls.incrementAndGet();
            throw new SkillExecution.AtCapacity();
        });
        assertEquals("SKILL_EXECUTION_BUSY", assertThrows(Failure.class,
                () -> busy.run(owner, key, request)).getMessage());
        assertEquals("SKILL_EXECUTION_BUSY", assertThrows(Failure.class,
                () -> preview.result(owner, key)).getMessage());
        assertEquals(1, calls.get());
        assertEquals(preview.run(owner, key, request), preview.result(owner, key));
        assertEquals(2, calls.get());
    }

    @Test
    void busyAndUnknownResultsNeverCauseAutomaticRedispatch() throws Exception {
        requireRuff();
        var lost = runner(scripts, spec -> {
            calls.incrementAndGet();
            throw new IOException();
        });
        slots.acquire();
        assertEquals("SKILL_EXECUTION_BUSY", assertThrows(Failure.class,
                () -> lost.run(owner, key, request)).getMessage());
        slots.release();
        assertEquals(502, assertThrows(Failure.class, () -> lost.run(owner, key, request)).status);
        assertEquals("SKILL_EXECUTION_UNKNOWN", assertThrows(Failure.class,
                () -> lost.result(owner, key)).getMessage());
        assertEquals("SKILL_EXECUTION_UNKNOWN", assertThrows(Failure.class,
                () -> preview.run(owner, key, request)).getMessage());
        assertEquals(1, slots.availablePermits());
        assertEquals(1, calls.get());
    }
}
