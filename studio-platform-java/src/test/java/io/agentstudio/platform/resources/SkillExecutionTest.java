package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** A private H2 fixture, in-memory packages and a synthetic node. No script or container runs. */
class SkillExecutionTest {
    private final SkillRuntimeFilesTest runtime = new SkillRuntimeFilesTest();
    private SkillPackagesApiTest fixture;
    private SkillPackagesApi packages;
    private SkillScripts scripts;
    private ObjectNode policyFile, input, request;
    private JsonNode saved;
    private final AtomicInteger calls = new AtomicInteger();

    @BeforeEach
    void setup() throws Exception {
        runtime.setup();
        fixture = runtime.fixture;
        input = fixture.input();
        policyFile = JSON.createObjectNode();
        policyFile.putArray("policies").add(fixture.policy);
        policyFile.putArray("approvals").addObject().put("userId", fixture.actor.userId())
                .put("policyVersionId", fixture.policy.path("id").asText())
                .put("entrypoint", input.path("entrypoint").asText())
                .put("packageHash", input.path("packageHash").asText());
        scripts = new SkillScripts(policyFile);
        packages = new SkillPackagesApi(fixture.resources, runtime.storage, scripts);
        var released = (ObjectNode) packages.create(fixture.actor, input);
        released.put("version", "1");
        saved = runtime.configuration(released, "bound");
        var owner = fixture.actor.principal();
        request = JSON.createObjectNode().put("tenantId", owner.tenantId())
                .put("workspaceId", owner.workspaceId()).put("userId", owner.userId())
                .put("officialRuntimeSessionId", "exec_" + "a".repeat(32))
                .put("runId", "run_1").put("operationId", id()).put("memberKey", "main")
                .put("resourceVersionId", released.path("versionId").asText());
        request.putObject("input").put("sample", "test");
        fixture.db.tx(c -> update(c, """
                INSERT INTO studio_agent_session_view
                    (tenant_id,workspace_id,user_id,session_id,official_session_id,official_runtime_session_id,
                     agent_id,configuration_revision,engine,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), id(),
                request.path("officialRuntimeSessionId").asText(), request.path("officialRuntimeSessionId").asText(),
                saved.path("id").asText(), 1L, "pi-agent-java-0.1.0", Instant.now().toString()));
    }

    @AfterEach
    void close() throws Exception {
        runtime.closeDatabase();
    }

    @Test
    void frozenDefinitionCarriesOnlyToolMetadataAndCannotOutliveAnApproval() throws Exception {
        var owner = fixture.actor.principal();
        var definition = saved.path("definition");
        assertThrows(ConfigurationStore.Failure.class,
                () -> new ExecutionResources(fixture.resources).freezeDefinition(owner, definition));
        var enabled = new ExecutionResources(fixture.resources, scripts);
        assertEquals(definition, enabled.freezeDefinition(owner, definition));
        var team = (ObjectNode) definition.deepCopy();
        team.withArray("members").add(team.at("/members/0").deepCopy());
        assertThrows(ConfigurationStore.Failure.class, () -> enabled.freezeDefinition(owner, team));
        var compiler = runtime.compiler().skillScripts(scripts);
        var compiled = compiler.compile(owner, saved);
        assertTrue(compiled.path("definitionFiles").has("skills/order_policy/SKILL.md"));
        var bindings = JSON.readTree(compiled.path("definitionFiles").path(SkillScripts.FILE).asText());
        assertEquals(1, bindings.size());
        assertEquals(5, bindings.get(0).size());
        assertEquals(request.path("resourceVersionId"), bindings.at("/0/resourceVersionId"));
        assertEquals(input.path("packageHash"), bindings.at("/0/packageHash"));
        assertEquals("order_policy", bindings.at("/0/name").asText());
        assertEquals(1, compiled.path("skills").size());
        for (var tool : compiled.at("/tools/0/configs"))
            assertEquals("load_skill_through_path".equals(tool.path("name").asText()), tool.path("enabled").asBoolean());
        assertEquals(compiled, compiler.compile(owner, saved));
        assertThrows(ConfigurationStore.Failure.class, () -> runtime.compiler().compile(owner, saved));
        fixture.policy.put("timeoutSeconds", 20);
        var changed = new SkillScripts(policyFile);
        assertThrows(ConfigurationStore.Failure.class,
                () -> runtime.compiler().skillScripts(changed).compile(owner, saved));
        assertTrue(runtime.compiler().catalog(owner, null).path("skills").isEmpty());
        assertEquals(1, compiler.catalog(owner, null).path("skills").size());
    }

    @Test
    void nativeTeamOnlyExposesTheReviewedEntryToolAndChecksEachTurn() throws Exception {
        var owner = fixture.actor.principal();
        var definition = (ObjectNode) saved.path("definition").deepCopy();
        var entry = (ObjectNode) definition.at("/members/0");
        var reviewer = entry.deepCopy().put("key", "review").put("name", "review");
        entry.withArray("allowTargets").add("review");
        definition.withArray("members").insert(0, reviewer);
        var resources = new ExecutionResources(fixture.resources, scripts);
        assertThrows(ConfigurationStore.Failure.class, () -> resources.freezeDefinition(owner, definition));
        reviewer.putArray("skills");
        assertEquals(definition, resources.freezeDefinition(owner, definition));
        var config = new ConfigurationStore(fixture.db.source).save(owner, null, null, "native_skill", definition);
        var compiler = runtime.compiler().skillScripts(scripts).fixedTeams(true);
        var compiled = compiler.compile(owner, config);
        var files = compiled.path("definitionFiles");
        var bindings = JSON.readTree(files.path(SkillScripts.FILE).asText());
        assertEquals(1, bindings.size());
        assertEquals("main", bindings.at("/0/memberKey").asText());
        var team = JSON.readTree(files.path("studio/fixed-team.json").asText());
        assertEquals(2, team.path("members").size());
        for (var member : team.path("members"))
            assertFalse(member.at("/definition/definitionFiles").has(SkillScripts.FILE));
        assertEquals(compiled, compiler.compile(owner, config));
        assertThrows(ConfigurationStore.Failure.class, () -> runtime.compiler().fixedTeams(true).compile(owner, config));

        String session = id(), grant = id(), key = "one_turn";
        var receipt = JSON.createObjectNode().put("runId", "official_run_1");
        receipt.putObject("studio").put("requestKey", key).putObject("nativeTurn")
                .put("runId", "official_run_1").put("grantId", grant).put("memberKey", "main")
                .put("expiresAt", System.currentTimeMillis() + 60_000).put("fileAccess", false);
        fixture.db.tx(c -> {
            update(c, """
                    UPDATE studio_agent_session_view SET session_id=?,official_session_id=?,official_runtime_session_id=?,
                           engine=?,agent_id=? WHERE official_runtime_session_id=?
                    """, session, "official_control_1", "official_runtime_1", "agentscope-service-java-2.0.5",
                    config.path("id").asText(), request.path("officialRuntimeSessionId").asText());
            for (String k : List.of("origin:python_debug", "origin:managed", key))
                update(c, """
                        INSERT INTO studio_agent_delivery_view
                         (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                         VALUES (?,?,?,?,?,?,'acknowledged',?)
                        """, owner.tenantId(), owner.workspaceId(), owner.userId(), session, k,
                        ConfigurationStore.hash("origin:python_debug".equals(k) ? "python-debug/v1/" + session : k),
                        key.equals(k) ? document(c, json(receipt)) : null);
            return null;
        });
        var execution = new SkillExecution(packages, scripts, spec -> {
            calls.incrementAndGet();
            return "ok";
        });
        request.put("runId", grant).put("officialRuntimeSessionId", "official_runtime_1");
        assertThrows(ConfigurationStore.Failure.class, () -> execution.execute(request));
        request.put("requestKey", key);
        for (var invalid : List.of(request.deepCopy().put("memberKey", "review"),
                request.deepCopy().put("requestKey", "wrong"), request.deepCopy().put("runId", id()),
                request.deepCopy().put("fileAccess", true), request.deepCopy().put("resourceVersionId", id())))
            assertThrows(ConfigurationStore.Failure.class, () -> execution.executeManaged(invalid));
        assertEquals(0, calls.get());
        assertEquals("ok", execution.executeManaged(request).path("output").asText());
        assertEquals("ok", execution.executeManaged(request).path("output").asText());
        request.putObject("input").put("sample", "different");
        assertThrows(ConfigurationStore.Failure.class, () -> execution.executeManaged(request));
        assertEquals(1, calls.get());
    }

    @Test
    void sharedSandboxPublishesWithoutPackageApprovalsAndStillChecksTheBinding() throws Exception {
        policyFile.remove("approvals");
        policyFile.put("defaultSandboxPolicyId", fixture.policy.path("id").asText());
        var shared = new SkillScripts(policyFile);
        var api = new SkillPackagesApi(fixture.resources, runtime.storage, shared);
        var owner = fixture.actor.principal();
        var listed = JSON.valueToTree(api.policies(fixture.actor));
        assertTrue(listed.at("/items/0/draftExecution").asBoolean());
        assertEquals(1, listed.path("items").size());
        assertFalse(listed.at("/items/0").has("tenantId"));
        var changed = input.deepCopy().put("idempotencyKey", id());
        changed.withArray("files").set(1, fixture.file("scripts/main.py", "print(1)\n"));
        changed.put("packageHash", SkillPackagesApi.packageHash(changed.path("files")));
        var savedPackage = (JsonNode) api.create(fixture.actor, changed);
        assertNotEquals(input.path("packageHash"), savedPackage.path("packageHash"));
        assertEquals(savedPackage, api.create(fixture.actor, changed));
        var execution = new SkillExecution(api, shared, spec -> {
            calls.incrementAndGet();
            assertEquals(input.path("packageHash"), spec.path("packageHash"));
            return "ok";
        });
        var unbound = request.deepCopy();
        unbound.set("resourceVersionId", savedPackage.get("versionId"));
        assertThrows(ConfigurationStore.Failure.class, () -> execution.execute(unbound));
        assertEquals("ok", execution.execute(request));
        assertEquals(1, calls.get());
    }

    @Test
    void agentChoosesPathAtExecutionAndOnlyApprovedBytesReachSandbox() throws Exception {
        String tool = System.getProperty("studio.test.ruff", "");
        Assumptions.assumeFalse(tool.isBlank(), "Pinned Ruff path required for workspace publication");
        var checks = new SkillWorkspaceChecks(Path.of(tool), Set.of("STUDIO_INPUT"), true);
        var workspace = new SkillWorkspaceApi(fixture.resources, runtime.storage, checks, scripts);
        var doc = input.deepCopy();
        doc.remove(List.of("instructions", "packageHash", "idempotencyKey"));
        doc.remove(List.of("entrypoint", "policyVersionId"));
        var draft = workspace.save(fixture.actor, null, doc, "draft");
        String skill = draft.path("id").asText();
        var state = workspace.detail(fixture.actor, skill);
        assertEquals(input.path("packageHash"), state.path("packageHash"));
        var publish = JSON.createObjectNode().put("expectedRevision", "1")
                .put("contentDigest", state.path("contentDigest").asText());
        var result = workspace.publish(fixture.actor, skill, publish, "publish");
        assertFalse(result.has("executionMode"));
        assertEquals(result, workspace.publish(fixture.actor, skill, publish, "publish"));
        var version = workspace.history(fixture.actor, skill, 1L);
        assertFalse(version.has("skillType"));
        assertFalse(version.has("entrypoint"));
        assertEquals(state.path("files"), version.path("files"));
        var owner = fixture.actor.principal();
        var config = runtime.configuration(result, "workspace");
        var compiled = runtime.compiler().skillScripts(scripts).compile(owner, config);
        var files = compiled.path("definitionFiles");
        var bindings = JSON.readTree(files.path(SkillScripts.FILE).asText());
        assertTrue(bindings.at("/0/selectPath").booleanValue());
        assertEquals(input.path("packageHash"), bindings.at("/0/packageHash"));
        assertTrue(files.path("skills/order_policy/SKILL.md").asText().contains("scripts/main.py"));
        assertFalse(files.toString().contains("not executed"));
        assertEquals(compiled, runtime.compiler().skillScripts(scripts).compile(owner, config));
        fixture.db.tx(c -> update(c, """
                UPDATE studio_agent_session_view SET agent_id=?
                 WHERE official_runtime_session_id=?
                """, config.path("id").asText(), request.path("officialRuntimeSessionId").asText()));
        request.set("resourceVersionId", result.get("versionId"));
        var execution = new SkillExecution(packages, scripts, spec -> {
            calls.incrementAndGet();
            assertEquals("scripts/main.py", spec.path("entrypoint").asText());
            assertEquals(input.path("files"), spec.path("files"));
            assertEquals("test", spec.at("/input/sample").asText());
            return "ok";
        });
        var args = request.putObject("input");
        args.putObject("input").put("sample", "test");
        for (String invalid : List.of("../outside.py", "SKILL.md", "missing.py")) {
            args.put("path", invalid);
            assertThrows(ConfigurationStore.Failure.class, () -> execution.execute(request));
        }
        assertEquals(0, calls.get());
        args.put("path", "scripts/main.py");
        assertEquals("ok", execution.execute(request));
        assertEquals("ok", execution.execute(request));
        assertEquals(1, calls.get());
        policyFile.withArray("approvals").removeAll();
        var revoked = new SkillScripts(policyFile);
        assertThrows(ConfigurationStore.Failure.class, () -> new SkillExecution(packages, revoked,
                spec -> fail("revoked")).execute(request));
        assertThrows(ConfigurationStore.Failure.class, () -> runtime.compiler().skillScripts(revoked)
                .compile(owner, config));
    }

    @Test
    void workspaceWithTwoScriptsHasNoDefaultPathAndAcceptsEitherOnlyWhenGranted() throws Exception {
        var policy = policyFile.deepCopy();
        policy.remove("approvals");
        policy.put("defaultSandboxPolicyId", fixture.policy.path("id").asText());
        var shared = new SkillScripts(policy);
        var owner = fixture.actor.principal();
        var skill = JSON.createObjectNode().put("type", "skill").put("name", "numbers");
        var manifest = skill.putObject("manifest").put("name", "numbers")
                .put("description", "Example").put("workspaceArchiveHash", "a".repeat(64));
        var files = input.withArray("files").deepCopy();
        files.add(fixture.file("scripts/second.py", "print(2)\n"));
        manifest.set("files", SkillWorkspaceFiles.index(SkillWorkspaceFiles.normalize(files)));
        shared.freezeEnvironment(owner, manifest);
        assertFalse(manifest.has("entrypoint"));
        assertFalse(manifest.has("executionMode"));
        String digest = io.agentstudio.platform.identity.Passwords.digest(json(skill));
        skill.put("contentHash", digest).put("versionId", id());
        var args = JSON.createObjectNode();
        args.putObject("input");
        assertThrows(ConfigurationStore.Failure.class, () -> shared.selectedPolicy(owner, skill, args));
        for (String path : List.of("scripts/main.py", "scripts/second.py")) {
            args.put("path", path);
            assertEquals(fixture.policy, shared.selectedPolicy(owner, skill, args));
            assertThrows(ConfigurationStore.Failure.class, () -> scripts.selectedPolicy(owner, skill, args));
        }
        args.put("path", "scripts/missing.py");
        assertThrows(ConfigurationStore.Failure.class, () -> shared.selectedPolicy(owner, skill, args));
    }

    @Test
    void rechecksScopeVersionAndEntryBeforeDispatchAndAfterRevocation() throws Exception {
        var execution = new SkillExecution(packages, scripts, spec -> {
            calls.incrementAndGet();
            return "ok";
        });
        for (String field : List.of("tenantId", "workspaceId", "userId", "officialRuntimeSessionId",
                "memberKey", "resourceVersionId", "image")) {
            var other = request.deepCopy().put(field, id());
            assertThrows(ConfigurationStore.Failure.class, () -> execution.execute(other));
        }
        var strict = new SkillScripts(policyFile, false, SessionMode.REQUIRED);
        assertEquals("SKILL_SESSION_FORBIDDEN", assertThrows(ConfigurationStore.Failure.class,
                () -> new SkillExecution(packages, strict, spec -> fail("mode mismatch")).execute(request)).getMessage());
        var other = request.deepCopy();
        other.putObject("input").put("apiKey", id());
        assertThrows(ConfigurationStore.Failure.class, () -> execution.execute(other));
        var changed = input.deepCopy().put("idempotencyKey", id());
        changed.withArray("files").set(1, fixture.file("scripts/main.py", "print(42)\n"));
        changed.put("packageHash", SkillPackagesApi.packageHash(changed.path("files")));
        assertThrows(ConfigurationStore.Failure.class, () -> packages.create(fixture.actor, changed));
        assertEquals(0, calls.get());
        assertEquals("ok", execution.execute(request));
        fixture.resources.delete(fixture.actor, "agent-resource",
                saved.at("/definition/members/0/skills/0/id").asText());
        assertThrows(ConfigurationStore.Failure.class, () -> execution.execute(request));
        assertEquals(1, calls.get());
    }

    @Test
    void idempotencySurvivesRestartAndUnknownDispatchIsNeverRetried() throws Exception {
        var seen = new AtomicReference<JsonNode>();
        String marker = id();
        SkillExecution.Sandbox node = spec -> {
            seen.set(spec);
            calls.incrementAndGet();
            return marker;
        };
        assertEquals(marker, new SkillExecution(packages, scripts, node).execute(request));
        int reads = runtime.reads.get();
        assertEquals(marker, new SkillExecution(packages, scripts, node).execute(request));
        assertEquals(reads, runtime.reads.get());
        assertEquals(1, calls.get());
        assertEquals(input.path("files"), seen.get().path("files"));
        assertEquals(fixture.policy.path("image"), seen.get().path("image"));
        assertEquals("deny", seen.get().at("/network/mode").asText());
        assertEquals(request.path("input"), seen.get().path("input"));
        UUID.fromString(seen.get().path("runId").asText());
        var receipt = fixture.db.read(c -> one(c, "SELECT response_json FROM studio_biz_request_view"
                + " WHERE request_key=?", request.path("operationId").asText()));
        assertFalse(text(receipt, "response_json").contains(marker));
        var conflict = request.deepCopy();
        conflict.putObject("input");
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(ConfigurationStore.Failure.class,
                () -> new SkillExecution(packages, scripts, node).execute(conflict)).getMessage());
        var unknown = request.deepCopy().put("operationId", id());
        var failing = new SkillExecution(packages, scripts, spec -> {
            calls.incrementAndGet();
            throw new java.io.IOException();
        });
        assertEquals("SKILL_EXECUTION_UNKNOWN", assertThrows(ConfigurationStore.Failure.class,
                () -> failing.execute(unknown)).getMessage());
        assertEquals("SKILL_EXECUTION_UNKNOWN", assertThrows(ConfigurationStore.Failure.class,
                () -> new SkillExecution(packages, scripts, node).execute(unknown)).getMessage());
        assertEquals(2, calls.get());
    }

    @Test
    void onlyAnExactCapacityReceiptAllowsAnExplicitRetryOfTheSameOperation() throws Exception {
        var node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var mode = new AtomicReference<>("busy");
        var executions = ConcurrentHashMap.<String>newKeySet();
        node.createContext("/internal/sandbox/approved-executions", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                String scenario = mode.get();
                String execution = JSON.readTree(exchange.getRequestBody()).get("executionId").asText();
                executions.add(execution);
                var result = JSON.createObjectNode().put("executionId", execution).put("error", "SANDBOX_AT_CAPACITY");
                if ("other".equals(scenario)) result.put("executionId", id());
                if ("extra".equals(scenario)) result.put("detail", id());
                if ("code".equals(scenario)) result.put("error", "BUSY");
                if ("missing".equals(scenario)) result.remove("executionId");
                if ("success".equals(scenario))
                    result = JSON.createObjectNode().put("status", "succeeded").put("exitCode", 0).put("stdout", "ok");
                String body = switch (scenario) {
                    case "duplicate" -> "{\"error\":\"other\"," + result.toString().substring(1);
                    case "trailing" -> result + "{}";
                    case "large" -> result + " ".repeat(1024);
                    default -> result.toString();
                };
                var headers = exchange.getResponseHeaders();
                if (!"no-runtime".equals(scenario))
                    headers.set("X-Sandbox-Runtime", "runtime".equals(scenario) ? "runc" : "runsc");
                if ("headers".equals(scenario)) headers.add("X-Sandbox-Runtime", "runsc");
                headers.set("Retry-After", "0");
                byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders("success".equals(scenario) ? 200 : "status".equals(scenario) ? 503 : 429,
                        bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        node.start();
        try {
            var client = InternalSkillAccess.client(URI.create("http://127.0.0.1:" + node.getAddress().getPort()),
                    id(), "runsc");
            var execution = new SkillExecution(packages, scripts, client);
            var busy = assertThrows(ConfigurationStore.Failure.class, () -> execution.execute(request));
            assertEquals(503, busy.status);
            assertEquals("SKILL_EXECUTION_BUSY", busy.getMessage());
            var changed = request.deepCopy();
            changed.putObject("input").put("sample", "changed");
            assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(ConfigurationStore.Failure.class,
                    () -> execution.execute(changed)).getMessage());
            assertEquals(1, calls.get());
            mode.set("success");
            assertEquals("ok", new SkillExecution(packages, scripts, client).execute(request));
            assertEquals("ok", execution.execute(request));
            assertEquals(2, calls.get());
            assertEquals(2, executions.size());
            mode.set("busy");
            var spec = JSON.createObjectNode().put("executionId", id()).put("timeoutSeconds", 1);
            assertThrows(SkillExecution.AtCapacity.class, () -> client.preview(spec));
            spec.put("collectArtifacts", true).putArray("attachments");
            assertThrows(SkillExecution.AtCapacity.class, () -> client.executeWithFiles(spec));
            assertThrows(SkillExecution.AtCapacity.class, () -> client.program(spec));
            assertEquals(5, calls.get());
            for (var scenario : List.of("other", "missing", "extra", "code", "runtime", "no-runtime", "headers",
                    "duplicate", "trailing", "large", "status")) {
                int before = calls.get();
                mode.set(scenario);
                request.put("operationId", id());
                for (int status : List.of(502, 409)) {
                    var unknown = assertThrows(ConfigurationStore.Failure.class, () -> execution.execute(request));
                    assertEquals("SKILL_EXECUTION_UNKNOWN", unknown.getMessage(), scenario);
                    assertEquals(status, unknown.status, scenario);
                }
                assertEquals(before + 1, calls.get(), scenario);
            }
        } finally {
            node.stop(0);
        }
    }

    @Test
    void concurrentReplayCannotClaimAnInFlightOperation() throws Exception {
        verifyInFlightOperation();
    }

    @Test
    void concurrentRetryCannotClaimAnOperationAlreadyReadmittedAfterCapacityRejection() throws Exception {
        var busy = new SkillExecution(packages, scripts, spec -> { throw new SkillExecution.AtCapacity(); });
        assertThrows(InternalSkillAccess.Busy.class, () -> busy.execute(request));
        verifyInFlightOperation();
    }

    private void verifyInFlightOperation() throws Exception {
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var execution = new SkillExecution(packages, scripts, spec -> {
            calls.incrementAndGet();
            started.countDown();
            if (!finish.await(15, TimeUnit.SECONDS)) throw new TimeoutException();
            return "done";
        });
        var pool = Executors.newSingleThreadExecutor();
        try {
            var first = pool.submit(() -> execution.execute(request));
            assertTrue(started.await(10, TimeUnit.SECONDS));
            assertEquals("SKILL_EXECUTION_UNKNOWN", assertThrows(ConfigurationStore.Failure.class,
                    () -> execution.execute(request)).getMessage());
            finish.countDown();
            assertEquals("done", first.get(10, TimeUnit.SECONDS));
            assertEquals("done", execution.execute(request));
            assertEquals(1, calls.get());
        } finally {
            finish.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void acceptsOnlyTheSharedWireContract() throws Exception {
        var examples = JSON.readTree(Files.readString(
                Path.of("../studio-contracts/fixtures/skill-sandbox-execute-v1.json")));
        for (var example : examples) {
            var body = example.path("request");
            if (example.path("valid").asBoolean()) SkillExecution.validate(body);
            else assertThrows(ConfigurationStore.Failure.class, () -> SkillExecution.validate(body));
        }
    }

    @Test
    void onlyAuthenticatedGatewayCanDispatchOnceAndNoNodeErrorIsForwarded() throws Exception {
        var node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String gatewayToken = id(), nodeToken = id(), privateError = id();
        var authenticated = new AtomicBoolean();
        node.createContext("/internal/sandbox/approved-executions", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                var spec = JSON.readTree(exchange.getRequestBody());
                authenticated.set(("Bearer " + nodeToken).equals(headers.getFirst("Authorization"))
                        && "runsc".equals(headers.getFirst("X-Required-Runtime"))
                        && spec.path("packageHash").equals(input.path("packageHash"))
                        && !spec.toString().contains(gatewayToken) && !spec.toString().contains(nodeToken));
                int attempt = calls.incrementAndGet();
                var reply = JSON.createObjectNode().put("status", "succeeded").put("exitCode", 0)
                        .put("stdout", "ok");
                if (attempt == 2 || attempt == 3) reply.put("stderr", privateError);
                if (attempt == 4) reply = JSON.createObjectNode().put("error", "SANDBOX_AT_CAPACITY")
                        .set("executionId", spec.get("executionId"));
                if (attempt == 2) exchange.getResponseHeaders().set("Retry-After", "0");
                exchange.getResponseHeaders().set("X-Sandbox-Runtime", "runsc");
                byte[] bytes = JSON.writeValueAsBytes(reply);
                exchange.sendResponseHeaders(attempt == 2 ? 503 : attempt == 4 ? 429 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        node.start();
        try (var platform = new PlatformServer(0, new ConfigurationStore(fixture.db.source), Map.of())) {
            var config = new PlatformConfiguration(Map.of("STUDIO_SKILL_SANDBOX_ENABLED", "true",
                    "STUDIO_SKILL_EXECUTION_TOKEN", gatewayToken, "SKILL_SANDBOX_AUTH_KEY", nodeToken,
                    "SKILL_SANDBOX_URL", "http://127.0.0.1:" + node.getAddress().getPort()));
            platform.skillExecution(new InternalSkillAccess(config, packages, scripts));
            platform.start();
            var endpoint = URI.create("http://127.0.0.1:" + platform.port() + InternalSkillAccess.PATH);
            assertEquals(401, send(endpoint, nodeToken).statusCode());
            assertEquals(0, calls.get());
            var result = send(endpoint, gatewayToken);
            assertEquals(200, result.statusCode());
            assertEquals(node(Map.of("output", "ok")), JSON.readTree(result.body()));
            assertTrue(authenticated.get());
            assertEquals(200, send(endpoint, gatewayToken).statusCode());
            assertEquals(1, calls.get());
            request.put("operationId", id());
            assertEquals(502, send(endpoint, gatewayToken).statusCode());
            assertEquals(409, send(endpoint, gatewayToken).statusCode());
            assertEquals(2, calls.get());
            request.put("operationId", id());
            var rejected = send(endpoint, gatewayToken);
            assertEquals(502, rejected.statusCode());
            assertFalse(rejected.body().contains(privateError));
            assertEquals(3, calls.get());
            request.put("operationId", id());
            var busy = send(endpoint, gatewayToken);
            assertEquals(503, busy.statusCode());
            assertEquals(node(Map.of("error", "SKILL_EXECUTION_BUSY")), JSON.readTree(busy.body()));
            assertEquals(4, calls.get());
            assertEquals(200, send(endpoint, gatewayToken).statusCode());
            assertEquals(200, send(endpoint, gatewayToken).statusCode());
            assertEquals(5, calls.get());
        } finally {
            node.stop(0);
        }
    }

    private HttpResponse<String> send(URI endpoint, String caller) throws Exception {
        var http = HttpRequest.newBuilder(endpoint).header("Authorization", "Bearer " + caller)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json(request))).build();
        return HttpClient.newHttpClient().send(http, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void nodeOriginsAndTokensAreServiceSpecific() throws Exception {
        for (String origin : List.of("http://node.invalid", "https://user@node.invalid",
                "https://node.invalid/path", "https://node.invalid?q=x", "https://node.invalid:0")) {
            var origins = new PlatformConfiguration(Map.of("SKILL_SANDBOX_URL", origin)).origins();
            assertThrows(IllegalArgumentException.class, origins::skillSandbox);
        }
        var peer = java.net.InetAddress.getByName("192.0.2.11");
        var origins = new PlatformConfiguration(Map.of("STUDIO_TRUSTED_GATEWAY_ORIGIN",
                "https://192.0.2.11")).origins();
        assertTrue(origins.acceptsSkillCaller(peer));
        assertFalse(origins.acceptsModelCaller(peer));
        var shared = id();
        var config = new PlatformConfiguration(Map.of("STUDIO_SKILL_SANDBOX_ENABLED", "true",
                "STUDIO_SKILL_EXECUTION_TOKEN", shared,
                "SKILL_SANDBOX_AUTH_KEY", shared, "SKILL_SANDBOX_URL", "http://127.0.0.1:8000"));
        assertThrows(IllegalArgumentException.class, () -> new InternalSkillAccess(config, packages, scripts));
    }

    @Test
    void policyActivationRequiresScopedSessionsAndImmutableImages(@TempDir Path temp) throws Exception {
        var env = new HashMap<String,String>();
        assertNull(SkillScripts.configured(new PlatformConfiguration(env)));
        env.put("STUDIO_SKILL_SANDBOX_ENABLED", "true");
        assertThrows(IllegalArgumentException.class, () -> SkillScripts.configured(new PlatformConfiguration(env)));
        var file = temp.resolve("policies.json");
        Files.writeString(file, json(policyFile));
        env.put("STUDIO_SKILL_SANDBOX_POLICY_FILE", file.toString());
        assertEquals(SessionMode.EXECUTION, SkillScripts.configured(new PlatformConfiguration(env)).mode);
        env.put("STUDIO_SESSION_SANDBOX_MODE", "off");
        assertThrows(IllegalArgumentException.class, () -> SkillScripts.configured(new PlatformConfiguration(env)));
        env.put("STUDIO_SESSION_SANDBOX_MODE", "required");
        assertEquals(SessionMode.REQUIRED, SkillScripts.configured(new PlatformConfiguration(env)).mode);
        ((ObjectNode) fixture.policy.path("network")).put("mode", "approved_https");
        Files.writeString(file, json(policyFile));
        assertThrows(IllegalArgumentException.class, () -> SkillScripts.configured(new PlatformConfiguration(env)));
        ((ObjectNode) fixture.policy.path("network")).put("mode", "deny");
        fixture.policy.put("image", "sha256:" + "a".repeat(64));
        Files.writeString(file, json(policyFile));
        assertThrows(IllegalArgumentException.class, () -> SkillScripts.configured(new PlatformConfiguration(env)));
        env.put("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true");
        env.put("STUDIO_ENV", "test");
        env.put("SKILL_SANDBOX_URL", "http://127.0.0.1:8000");
        assertTrue(SkillScripts.configured(new PlatformConfiguration(env)).local());
        env.put("STUDIO_ENV", "production");
        assertThrows(IllegalArgumentException.class, () -> SkillScripts.configured(new PlatformConfiguration(env)));
    }
}
