package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.io.IOException;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;

/** The synthetic node captures an execution spec. It never runs the generated program. */
class PythonAnalysisTest {
    final SkillRuntimeFilesTest runtime = new SkillRuntimeFilesTest();
    final String session = id(), key = "one_turn";
    String official = "exec_" + "1".repeat(32);
    final AtomicInteger attempts = new AtomicInteger();
    final String source = "print(sum([2, 3]))";
    WorkspacePrincipal owner;
    SkillPackagesApiTest fixture;
    PythonAnalysis python;
    SessionFiles files;
    JsonNode saved;
    ObjectNode config;
    JsonNode captured;
    boolean offline, scriptFailed, busy;
    String export = "summary.txt";

    final SkillExecution.Sandbox node = new SkillExecution.Sandbox() {
        public String execute(JsonNode spec) throws Exception {
            attempts.incrementAndGet();
            captured = spec;
            if (busy) throw new SkillExecution.AtCapacity();
            if (offline) throw new IOException();
            return "controlled-private-output";
        }

        public JsonNode program(JsonNode spec) throws Exception {
            if (scriptFailed) {
                execute(spec);
                return JSON.createObjectNode().put("error", "FILE_NOT_FOUND").put("line", 4);
            }
            return SkillExecution.Sandbox.super.program(spec);
        }

        public JsonNode executeWithFiles(JsonNode spec) throws Exception {
            var result = JSON.createObjectNode().put("output", execute(spec));
            var item = result.putArray("artifacts").addObject();
            item.put("name", export).put("size", 1).put("contentBase64", "NQ==")
                    .put("sha256", hash("5"));
            return result;
        }
    };

    @BeforeEach
    void init() throws Exception {
        runtime.setup();
        fixture = runtime.fixture;
        owner = fixture.actor.principal();
        config = JSON.createObjectNode();
        config.putArray("policies").add(fixture.policy);
        config.putArray("approvals");
        config.putArray("pythonGrants").addObject().put("userId", owner.userId())
                .set("policyVersionId", fixture.policy.get("id"));
        files = new SessionFiles(fixture.resources, runtime.storage, true);
        python = new PythonAnalysis(fixture.resources, new SkillScripts(config), node);
        python.sessionFiles(files);
        saved = new ConfigurationStore(fixture.db.source).save(owner, null, null, "test_python",
                JSON.readTree(ConfigurationApiTest.DEFINITION));
        fixture.db.tx(c -> update(c, """
                INSERT INTO studio_agent_session_view
                 (tenant_id,workspace_id,user_id,session_id,official_session_id,official_runtime_session_id,
                  agent_id,configuration_revision,engine,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), session, official, official,
                saved.get("id").asText(), 1L, "pi-agent-java-0.1.0", Instant.now().toString()));
        fixture.db.tx(c -> update(c, """
                INSERT INTO studio_agent_delivery_view
                 (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                 VALUES (?,?,?,?,'origin:python_debug',?,'acknowledged',NULL)
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), session, hash("python-debug/v1/" + session)));
    }

    @AfterEach void finish() throws Exception { runtime.closeDatabase(); }

    private void record(String requestKey, String digest, JsonNode receipt) throws Exception {
        fixture.db.tx(c -> update(c, """
                INSERT INTO studio_agent_delivery_view
                 (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                 VALUES (?,?,?,?,?,?,?,?)
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), session, requestKey, digest,
                "dispatching", document(c, json(receipt))));
    }

    private ObjectNode fullGrant() throws Exception {
        config.put("maxScriptMode", "full");
        python = new PythonAnalysis(fixture.resources, new SkillScripts(config), node);
        python.sessionFiles(files);
        return grant("full", false);
    }

    private ObjectNode grant(String mode, boolean attach) throws Exception {
        var turn = JSON.createObjectNode();
        if (attach) {
            var input = JSON.createArrayNode();
            input.addObject().put("name", "rows.csv").put("contentBase64", "Miwz");
            String run = id();
            turn.putObject("fileContext").put("runId", run)
                    .set("attachments", files.begin(owner, official, run, SessionFiles.validate(input)));
        }
        var stored = JSON.createObjectNode();
        var link = JSON.createObjectNode().put("configurationRevision", "1").set("agentId", saved.get("id"));
        var permit = python.permit(owner, saved, node(mode), ManagedTurn.runtime(official));
        permit.bind(link, key, turn, stored.putObject("studio"));
        record(key, permit.requestHash(hash("controlled")), stored);
        String run = turn.at("/scriptContext/grantId").asText();
        return JSON.createObjectNode().put("tenantId", owner.tenantId()).put("workspaceId", owner.workspaceId())
                .put("userId", owner.userId()).put("officialRuntimeSessionId", official).put("requestKey", key)
                .put("runId", run).put("grantId", run).put("operationId", run).put("code", source);
    }

    private void decision(ObjectNode req, boolean allow) throws Exception {
        String id = id();
        req.put("approvalId", id);
        record("decision:" + id, hash("tool:" + req.get("runId").asText() + ":" + id + ":" + allow),
                JSON.createObjectNode().put("inputSha256", hash(source))
                        .put("expiresAt", System.currentTimeMillis() + 60000));
    }

    private void denied(JsonNode request) {
        assertThrows(ConfigurationStore.Failure.class, () -> python.execute(request));
        assertEquals(0, attempts.get());
    }

    @Test void publishedGrantPinsRevisionLanguageAndSessionButNotTheDebugOrigin() throws Exception {
        var definition = (ObjectNode) saved.path("definition").deepCopy();
        definition.putObject("sandbox").put("workspace",true).put("read",true).put("write",true)
                .put("skills",false).put("mode","full").putArray("languages").add("shell").add("java");
        saved = new ConfigurationStore(fixture.db.source).save(owner, null, null, "published_code", definition);
        fixture.db.tx(c -> update(c, "UPDATE studio_agent_session_view SET agent_id=? WHERE session_id=?",
                saved.path("id").asText(), session));
        fixture.db.tx(c -> update(c, "DELETE FROM studio_agent_delivery_view WHERE session_id=?", session));
        config.putObject("languagePolicies").set("shell", fixture.policy.get("id"));
        config.put("maxScriptMode","confirm");
        python = new PythonAnalysis(fixture.resources, new SkillScripts(config), node);
        var permit = python.published(owner, saved);
        assertNotNull(permit);
        permit.requireCurrent(owner, fixture.db);
        var turn = JSON.createObjectNode();
        var stored = JSON.createObjectNode();
        var link = JSON.createObjectNode().put("configurationRevision","1").set("agentId",saved.get("id"));
        permit.bind(link, key, turn, stored.putObject("studio"));
        assertEquals("confirm", turn.at("/scriptContext/mode").asText());
        assertEquals(JSON.readTree("[\"shell\"]"), turn.at("/scriptContext/languages"));
        record(key, permit.requestHash(hash("published")), stored);
        String run = turn.at("/scriptContext/grantId").asText();
        var request = JSON.createObjectNode().put("tenantId", owner.tenantId()).put("workspaceId", owner.workspaceId())
                .put("userId", owner.userId()).put("officialRuntimeSessionId", official).put("requestKey", key)
                .put("runId", run).put("grantId", run).put("operationId", run).put("code","echo ok").put("language","shell");
        denied(request);
        String approval = id();
        request.put("approvalId", approval);
        record("decision:" + approval, hash("tool:" + run + ":" + approval + ":true"),
                JSON.createObjectNode().put("inputSha256", hash("studio_shell\0echo ok"))
                        .put("expiresAt", System.currentTimeMillis() + 60000));
        denied(request.deepCopy().put("language","java"));
        denied(request.deepCopy().put("code","echo changed"));
        python.execute(request);
        assertEquals("main.sh", captured.path("entrypoint").asText());
        assertTrue(captured.path("workspaceKey").asText().matches("[a-f0-9]{64}"));
        assertEquals(1, attempts.get());
    }

    private void saveTeam() throws Exception {
        var definition = (ObjectNode) saved.path("definition").deepCopy();
        var entry = (ObjectNode) definition.at("/members/0");
        var reviewer = entry.deepCopy().put("key", "review");
        entry.withArray("allowTargets").add("review");
        definition.withArray("members").insert(0, reviewer);
        saved = new ConfigurationStore(fixture.db.source).save(owner, null, null, "native_team", definition);
    }

    @Test void gatewayTeamUsesOnlyEntryGrantWithUploadedFiles() throws Exception {
        saveTeam();
        fixture.db.tx(c -> update(c, "UPDATE studio_agent_session_view SET agent_id=? WHERE session_id=?",
                saved.path("id").asText(), session));
        python.execute(grant("auto", true));
        assertEquals("main", captured.path("memberKey").asText());
        assertEquals("Miwz", captured.at("/attachments/0/contentBase64").asText());
    }

    private void nativeSession() throws Exception {
        saveTeam();
        official = "official_runtime_1";
        fixture.db.tx(c -> update(c, """
                UPDATE studio_agent_session_view SET official_session_id=?,official_runtime_session_id=?,
                       engine=?,agent_id=? WHERE session_id=?
                """, "official_control_1", official, "agentscope-service-java-2.0.5", saved.path("id").asText(), session));
        assertThrows(ConfigurationStore.Failure.class,
                () -> files.begin(owner, official, id(), JSON.createArrayNode()));
        files.enableManaged();
        assertThrows(ConfigurationStore.Failure.class,
                () -> files.begin(owner, official, id(), JSON.createArrayNode()));
        fixture.db.tx(c -> update(c, """
                INSERT INTO studio_agent_delivery_view
                 (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                 VALUES (?,?,?,?,'origin:managed',?,'acknowledged',NULL)
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), session, hash("managed-fixture")));
    }

    private ObjectNode acknowledge(ObjectNode request, boolean access, long expiry) throws Exception {
        return fixture.db.tx(c -> {
            var row = one(c, "SELECT receipt_json FROM studio_agent_delivery_view WHERE session_id=? AND request_key=?",
                    session, key);
            var receipt = (ObjectNode) JSON.readTree(text(row, "receipt_json"));
            receipt.put("runId", "official_run_1");
            ((ObjectNode) receipt.get("studio")).put("requestKey", key).putObject("nativeTurn")
                    .put("runId", "official_run_1").put("memberKey", "main")
                    .put("grantId", request.path("grantId").asText()).put("fileAccess", access)
                    .put("expiresAt", expiry);
            update(c, """
                    UPDATE studio_agent_delivery_view SET delivery_status='acknowledged',receipt_json=?
                    WHERE session_id=? AND request_key=?
                    """, document(c, json(receipt)), session, key);
            return request.put("memberKey", "main");
        });
    }

    @Test void emptyNativeFileGrantChecksUniqueSessionAndMembershipInOneRead() throws Exception {
        nativeSession();
        var grant = id();
        try (var timing = JdbcTiming.begin()) {
            assertTrue(files.begin(owner, official, grant, JSON.createArrayNode()).isEmpty());
            assertEquals(1, timing.borrows());
            // Session and IAM, idempotency check, value batch and receipt.
            assertEquals(4, timing.statements());
        }
        assertTrue(files.begin(owner, official, grant, JSON.createArrayNode()).isEmpty());
        var duplicate = id();
        fixture.db.tx(c -> update(c, """
                INSERT INTO studio_agent_session_view
                 (tenant_id,workspace_id,user_id,session_id,official_session_id,official_runtime_session_id,
                  agent_id,configuration_revision,engine,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), duplicate, "other_control", official,
                saved.path("id").asText(), 1L, "agentscope-service-java-2.0.5", Instant.now().toString()));
        assertEquals("SESSION_FILE_NOT_FOUND", assertThrows(ConfigurationStore.Failure.class,
                () -> files.begin(owner, official, grant, JSON.createArrayNode())).getMessage());
        fixture.db.tx(c -> {
            update(c, "DELETE FROM studio_agent_session_view WHERE session_id=?", duplicate);
            return update(c, "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE space_id=? AND user_id=?",
                    owner.workspaceId(), owner.userId());
        });
        assertEquals("MANAGED_SESSION_FORBIDDEN", assertThrows(ConfigurationStore.Failure.class,
                () -> files.begin(owner, official, grant, JSON.createArrayNode())).getMessage());
    }

    @Test void nativeTeamChecksReceiptOwnerEntryFilesAndActualRunApproval() throws Exception {
        nativeSession();
        assertTrue(python.enabled(owner, saved));
        assertTrue(python.enabled(owner, saved, true));
        for (String field : new String[]{"mcpBindings", "memoryBindings"}) {
            var incompatible = saved.deepCopy();
            ((ObjectNode) incompatible.at("/definition/members/0")).withArray(field).addObject();
            assertFalse(python.enabled(owner, incompatible, true));
        }
        var request = grant("confirm", true).put("memberKey", "main");
        String grant = request.get("grantId").asText();
        denied(request);
        assertThrows(ConfigurationStore.Failure.class, () -> python.executeManaged(request));
        acknowledge(request, true, System.currentTimeMillis() + 60000);
        assertThrows(ConfigurationStore.Failure.class, () -> files.inputs(owner, official, grant));
        var read = request.deepCopy().without(java.util.List.of("grantId", "code"));
        var file = (ObjectNode) read;
        file.put("action", "media").put("operationId", id());
        assertTrue(SessionFileAccess.executeManaged(files, file).get("media").isEmpty());
        var write = file.deepCopy().put("action", "write").put("operationId", id())
                .put("name", "notes.txt").put("text", "controlled");
        var written = SessionFileAccess.executeManaged(files, write);
        assertEquals(written, SessionFileAccess.executeManaged(files, write));
        assertArrayEquals("controlled".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                files.download(owner, session, "official_run_1", written.at("/artifacts/0/id").asText()));
        assertThrows(ConfigurationStore.Failure.class, () -> SessionFileAccess.execute(files, file));
        var ordinary = file.deepCopy();
        ordinary.remove(java.util.List.of("memberKey", "requestKey"));
        assertThrows(ConfigurationStore.Failure.class, () -> SessionFileAccess.execute(files, ordinary));
        for (String field : new String[]{"tenantId", "workspaceId", "userId", "requestKey",
                "memberKey", "officialRuntimeSessionId"}) {
            assertThrows(ConfigurationStore.Failure.class,
                    () -> SessionFileAccess.executeManaged(files, file.deepCopy().put(field, id())));
        }
        decision(request, true);
        assertThrows(ConfigurationStore.Failure.class, () -> python.executeManaged(request));
        String approval = id();
        request.put("approvalId", approval);
        record("decision:" + approval, hash("tool:official_run_1:" + approval + ":true"),
                JSON.createObjectNode().put("inputSha256", hash(source))
                        .put("expiresAt", System.currentTimeMillis() + 60000));
        assertThrows(ConfigurationStore.Failure.class, () -> python.executeManaged(request));
        fixture.db.tx(c -> update(c, """
                UPDATE studio_agent_delivery_view SET delivery_status='acknowledged'
                WHERE session_id=? AND request_key=?
                """, session, "decision:" + approval));
        for (String field : new String[]{"memberKey", "requestKey", "code", "userId", "workspaceId", "tenantId"})
            assertThrows(ConfigurationStore.Failure.class, () -> python.executeManaged(request.deepCopy().put(field, id())));
        assertEquals(0, attempts.get());
        var result = python.executeManaged(request);
        assertEquals(result, python.executeManaged(request));
        assertEquals(1, attempts.get());
        assertEquals("main", captured.path("memberKey").asText());
        assertEquals(grant, captured.get("runId").textValue());
        assertEquals("Miwz", captured.at("/attachments/0/contentBase64").textValue());
        String artifact = result.at("/artifacts/0/id").asText();
        assertThrows(ConfigurationStore.Failure.class, () -> files.download(owner, session, grant, artifact));
        assertThrows(ConfigurationStore.Failure.class, () -> files.download(owner, session, "wrong_run", artifact));
        acknowledge(request, true, System.currentTimeMillis() - 1);
        assertThrows(ConfigurationStore.Failure.class, () -> SessionFileAccess.executeManaged(files, file));
        assertArrayEquals(new byte[]{53}, files.download(owner, session, "official_run_1", artifact));
    }

    @Test void nativeGrantMustMatchServerPolicyAndBothAcknowledgedOrigins() throws Exception {
        nativeSession();
        var request = fullGrant();
        acknowledge(request, true, System.currentTimeMillis() + 60000);
        assertThrows(ConfigurationStore.Failure.class, () -> python.executeManaged(request));
        acknowledge(request, false, System.currentTimeMillis() - 1);
        assertThrows(ConfigurationStore.Failure.class, () -> python.executeManaged(request));
        acknowledge(request, false, System.currentTimeMillis() + 60000);
        fixture.db.tx(c -> update(c, """
                UPDATE studio_agent_delivery_view SET delivery_status='not_dispatched'
                WHERE session_id=? AND request_key='origin:python_debug'
                """, session));
        assertThrows(ConfigurationStore.Failure.class, () -> python.executeManaged(request));
        assertEquals(0, attempts.get());
    }

    @Test void autoWithAttachmentScopesInputAndOutputAndEncryptsReceipt() throws Exception {
        var request = grant("auto", true);
        var receipt = python.execute(request);
        assertEquals(receipt, python.execute(request));
        assertEquals(1, attempts.get());
        assertEquals("Miwz", captured.at("/attachments/0/contentBase64").asText());
        assertEquals("main", captured.path("memberKey").asText());
        assertEquals("deny", captured.at("/network/mode").asText());
        assertEquals("summary.txt", receipt.at("/artifacts/0/name").asText());
        assertFalse(receipt.at("/artifacts/0").has("contentBase64"));
        assertArrayEquals(new byte[]{53}, files.download(owner, session, request.path("runId").asText(),
                receipt.at("/artifacts/0/id").asText()));
        var logged = fixture.db.read(c -> rows(c, "SELECT response_json FROM studio_biz_request_view WHERE request_key=?",
                request.path("runId").asText()));
        assertEquals(1, logged.size());
        assertFalse(logged.toString().contains("controlled-private-output"));
        assertFalse(logged.toString().contains(source));
        assertThrows(ConfigurationStore.Failure.class, () -> python.execute(request.put("code", "print(0)")));
        assertEquals(1, attempts.get());
    }

    @Test void confirmNeedsSameCodeAndPermissionEvenWithAttachments() throws Exception {
        var request = grant("confirm", true);
        denied(request);
        decision(request, false);
        denied(request);
        decision(request, true);
        denied(request.deepCopy().put("code", "print(123)"));
        assertEquals("controlled-private-output", python.execute(request).get("output").asText());
        assertEquals(1, attempts.get());
    }

    @Test void noFileAutoRequiresApprovalAndCannotBorrowAnotherScopeOrTurn() throws Exception {
        var req = grant("auto", false);
        denied(req);
        decision(req, true);
        for (String f : new String[]{"tenantId", "userId", "workspaceId", "requestKey", "approvalId"})
            denied(req.deepCopy().put(f, id()));
        denied(req.deepCopy().put("officialRuntimeSessionId", "sbx_" + "2".repeat(32)));
        String other = id();
        denied(req.deepCopy().put("runId", other).put("grantId", other).put("operationId", other));
        denied(req.deepCopy().put("fileAccess", true));
        var result = python.execute(req);
        assertFalse(result.has("artifacts"));
        assertFalse(captured.has("attachments"));
        assertEquals(1, attempts.get());
    }

    @Test void sharedSandboxNeedsNoUserListButCannotBorrowIdentityOrWorkspace() throws Exception {
        config.remove(java.util.List.of("pythonGrants", "approvals"));
        String policyId = fixture.policy.path("id").asText();
        config.put("defaultSandboxPolicyId", policyId);
        var scripts = new SkillScripts(config);
        python = new PythonAnalysis(fixture.resources, scripts, node);
        var other = new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), id());
        var space = new WorkspacePrincipal(owner.tenantId(), id(), id());
        var tenant = new WorkspacePrincipal(id(), space.workspaceId(), id());
        assertEquals(fixture.policy, scripts.pythonPolicy(other));
        assertEquals(1, scripts.policies(owner).size());
        for (var user : java.util.List.of(owner, other, space, tenant)) {
            assertTrue(python.enabled(user, saved));
            var environment = scripts.pythonPolicy(user);
            assertEquals(user.workspaceId(), environment.path("workspaceId").asText());
            assertEquals(user.tenantId(), environment.path("tenantId").asText());
            assertEquals("deny", environment.at("/network/mode").asText());
            assertEquals(environment, scripts.draftPolicy(user, environment.path("id").asText()));
            assertEquals(java.util.List.of(environment), scripts.policies(user));
        }
        assertNotEquals(scripts.pythonPolicy(space).get("id"), scripts.pythonPolicy(tenant).get("id"));
        assertThrows(ConfigurationStore.Failure.class, () -> scripts.draftPolicy(space, policyId));
        var supervisor = saved.deepCopy();
        ((ObjectNode) supervisor.get("definition")).withObject("/execution").put("collaboration", "supervisor");
        assertTrue(python.enabled(owner, supervisor));
        var request = fullGrant();
        denied(request.deepCopy().put("userId", other.userId()));
        denied(request.deepCopy().put("workspaceId", space.workspaceId()));
        assertEquals("controlled-private-output", python.execute(request).path("output").asText());
        assertEquals(1, attempts.get());
        assertThrows(ConfigurationStore.Failure.class,
                () -> new SkillScripts(config.deepCopy().put("defaultSandboxPolicyId", id())));
        fixture.policy.withObject("/network").put("maxRequests", 1);
        assertThrows(ConfigurationStore.Failure.class, () -> new SkillScripts(config));
    }

    @Test void noGrantMcpOrChangedPolicyBlocksPython() throws Exception {
        var req = fullGrant();
        var other = new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), id());
        assertFalse(python.enabled(other, saved));
        ObjectNode order = saved.deepCopy();
        ((ObjectNode) order.at("/definition/members/0")).withArray("mcpBindings").addObject().put("id", id());
        assertFalse(python.enabled(owner, order));
        ObjectNode memory = saved.deepCopy();
        ((ObjectNode)memory.get("definition")).putObject("presentation").putObject("members")
                .putObject("main").put("memoryWrite","auto");
        assertFalse(python.enabled(owner,memory));
        assertThrows(ConfigurationStore.Failure.class, () -> python.permit(owner, order, node("full")));
        assertThrows(ConfigurationStore.Failure.class, () -> python.permit(owner, saved, node("ALL")));
        fixture.policy.put("timeoutSeconds", 20);
        python = new PythonAnalysis(fixture.resources, new SkillScripts(config), node);
        denied(req);
        config.remove("pythonGrants");
        python = new PythonAnalysis(fixture.resources, new SkillScripts(config), node);
        assertFalse(python.enabled(owner, saved));
        denied(req);
    }

    @Test void deliveryWithoutServerSessionGrantCannotRun() throws Exception {
        var request = fullGrant();
        fixture.db.tx(c -> update(c, """
                UPDATE studio_agent_delivery_view SET delivery_status='not_dispatched'
                 WHERE session_id=? AND request_key='origin:python_debug'
                """,session));
        denied(request);
    }

    @Test void orderedStepsHaveIndependentReceiptsAndKeepEarlierDownloads() throws Exception {
        var first = grant("auto", true).put("step", 1);
        var second = first.deepCopy().put("step", 2).put("operationId", id()).put("code", "print(42)");
        denied(second);
        denied(first.deepCopy().put("step", 0));
        denied(first.deepCopy().put("step", 7));
        denied(first.deepCopy().put("step", 1.5));
        var result = python.execute(first);
        assertEquals(result, python.execute(first));
        assertEquals("summary.txt", result.at("/artifacts/0/name").textValue());
        export = "later.txt";
        var next = python.execute(second);
        assertEquals(second.get("operationId"), next.get("operationId"));
        assertEquals("later.txt", next.at("/artifacts/0/name").textValue());
        assertEquals(next, python.execute(second));
        assertEquals(result, python.execute(first));
        assertThrows(ConfigurationStore.Failure.class, () -> python.execute(second.deepCopy().put("operationId",id())));
        assertThrows(ConfigurationStore.Failure.class, () -> python.execute(second.deepCopy().put("step",3)));
        assertThrows(ConfigurationStore.Failure.class, () -> python.execute(second.deepCopy().put("code","print(2)")));
        assertEquals(2, attempts.get());
    }

    @Test void eachStepRequiresFreshApprovalEvenForIdenticalSource() throws Exception {
        var first = grant("confirm", false).put("step", 1);
        decision(first, true);
        scriptFailed = true;
        var failure = python.execute(first);
        assertEquals("FILE_NOT_FOUND", failure.path("error").textValue());
        assertEquals(failure, python.execute(first));
        var next = first.deepCopy().put("step", 2).put("operationId", id());
        assertThrows(ConfigurationStore.Failure.class, () -> python.execute(next));
        decision(next, true);
        scriptFailed = false;
        assertEquals("controlled-private-output", python.execute(next).path("output").textValue());
        assertEquals(2, attempts.get());
    }

    @Test void busyStepRequiresAnExplicitMatchingRetryBeforeAdvancing() throws Exception {
        var first = grant("confirm", false).put("step", 1);
        decision(first, true);
        busy = true;
        var failure = assertThrows(ConfigurationStore.Failure.class, () -> python.execute(first));
        assertEquals(503, failure.status);
        assertEquals("SKILL_EXECUTION_BUSY", failure.getMessage());
        var execution = captured.get("executionId");
        busy = false;
        var next = first.deepCopy().put("operationId", id()).put("step", 2);
        decision(next, true);
        assertEquals("SCRIPT_STEP_CONFLICT", assertThrows(ConfigurationStore.Failure.class,
                () -> python.execute(next)).getMessage());
        var changed = first.deepCopy();
        decision(changed, true);
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(ConfigurationStore.Failure.class,
                () -> python.execute(changed)).getMessage());
        assertEquals(1, attempts.get());
        assertEquals(python.execute(first), python.execute(first));
        assertNotEquals(execution, captured.get("executionId"));
        assertEquals(python.execute(next), python.execute(next));
        assertEquals(3, attempts.get());
    }

    @Test void unknownStepCannotBeSkippedOrReplayed() throws Exception {
        var first = fullGrant().put("step", 1);
        offline = true;
        assertThrows(ConfigurationStore.Failure.class, () -> python.execute(first));
        offline = false;
        assertThrows(ConfigurationStore.Failure.class, () -> python.execute(first));
        assertThrows(ConfigurationStore.Failure.class, () -> python.execute(first.deepCopy()
                .put("step",2).put("operationId",id())));
        assertEquals(1, attempts.get());
    }

    @Test void fullIsStillSandboxedAndTransportFailureNeverReplays() throws Exception {
        var req = fullGrant();
        offline = true;
        assertEquals("PYTHON_EXECUTION_UNKNOWN", assertThrows(ConfigurationStore.Failure.class,
                () -> python.execute(req)).getMessage());
        offline = false;
        assertEquals("PYTHON_EXECUTION_UNKNOWN", assertThrows(ConfigurationStore.Failure.class,
                () -> python.execute(req)).getMessage());
        assertEquals(1, attempts.get());
        assertEquals("deny", captured.at("/network/mode").asText());
    }
}
