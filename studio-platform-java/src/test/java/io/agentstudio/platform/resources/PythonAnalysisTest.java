package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
    final String session = id(), official = "exec_" + "1".repeat(32), key = "one_turn";
    final AtomicInteger attempts = new AtomicInteger();
    final String source = "print(sum([2, 3]))";
    WorkspacePrincipal owner;
    SkillPackagesApiTest fixture;
    PythonAnalysis python;
    SessionFiles files;
    JsonNode saved;
    ObjectNode config;
    JsonNode captured;
    boolean offline;

    final SkillExecution.Sandbox node = new SkillExecution.Sandbox() {
        public String execute(JsonNode spec) throws Exception {
            attempts.incrementAndGet();
            captured = spec;
            if (offline) throw new IOException();
            return "controlled-private-output";
        }

        public JsonNode executeWithFiles(JsonNode spec) throws Exception {
            var result = JSON.createObjectNode().put("output", execute(spec));
            var item = result.putArray("artifacts").addObject();
            item.put("name", "summary.txt").put("size", 1).put("contentBase64", "NQ==")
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
        var permit = python.permit(owner, saved, node(mode));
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

    @Test void noGrantMcpOrChangedPolicyBlocksPython() throws Exception {
        var req = grant("full", false);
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
        var request = grant("full",false);
        fixture.db.tx(c -> update(c, """
                UPDATE studio_agent_delivery_view SET delivery_status='not_dispatched'
                 WHERE session_id=? AND request_key='origin:python_debug'
                """,session));
        denied(request);
    }

    @Test void fullIsStillSandboxedAndTransportFailureNeverReplays() throws Exception {
        var req = grant("full", false);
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
