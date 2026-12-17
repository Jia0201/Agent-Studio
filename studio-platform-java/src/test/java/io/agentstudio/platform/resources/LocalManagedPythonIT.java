package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Opt-in. Only the loopback Docker script node is real. Session and approvals use private H2 data. */
@EnabledIfSystemProperty(named = "studio.test.localSkillNode", matches = ".+")
class LocalManagedPythonIT {
    @Test
    void nativeEntryReadsCsvAndReturnsDownloadableArtifact() throws Exception {
        var settings = new HashMap<String, String>();
        var keys = Set.of("SKILL_SANDBOX_AUTH_KEY", "SKILL_SANDBOX_APPROVED_IMAGES", "STUDIO_ENV",
                "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER");
        for (String line : Files.readAllLines(Path.of(System.getProperty("studio.test.localSkillNode")))) {
            String[] pair = line.split("=", 2);
            if (keys.contains(pair[0]))
                assertTrue(pair.length == 2 && settings.putIfAbsent(pair[0], pair[1]) == null);
        }
        assertTrue(settings.keySet().containsAll(keys));
        assertTrue(Set.of("test", "development").contains(settings.get("STUDIO_ENV")));
        assertTrue("true".equals(settings.get("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER")));
        String image = settings.get("SKILL_SANDBOX_APPROVED_IMAGES");
        assertTrue(image.matches("sha256:[0-9a-f]{64}"));
        String token = settings.get("SKILL_SANDBOX_AUTH_KEY");
        assertTrue(token.matches("[!-~]{32,4096}"));
        int port = Integer.parseInt(System.getProperty("studio.test.nodePort"));
        assertTrue(port > 0 && port <= 65535);
        var client = InternalSkillAccess.client(URI.create("http://127.0.0.1:" + port), token, "runc");
        var runtime = new SkillRuntimeFilesTest();
        try {
            runtime.setup();
            verify(runtime, client, image);
        } finally {
            runtime.closeDatabase();
        }
    }

    private void verify(SkillRuntimeFilesTest runtime, SkillExecution.Sandbox client, String image)
            throws Exception {
        var fixture = runtime.fixture;
        var owner = fixture.actor.principal();
        var policy = JSON.createObjectNode();
        policy.putArray("policies").add(fixture.policy.put("image", image));
        policy.putArray("approvals");
        policy.putArray("pythonGrants").addObject().put("userId", owner.userId())
                .set("policyVersionId", fixture.policy.get("id"));
        var scripts = new SkillScripts(policy, true, SessionMode.EXECUTION);
        var files = new SessionFiles(fixture.resources, runtime.storage, true);
        files.enableManaged();
        var attempts = new AtomicInteger();
        var python = new PythonAnalysis(fixture.resources, scripts, new SkillExecution.Sandbox() {
            public String execute(JsonNode spec) { return fail("Attachment transfer required"); }
            public JsonNode executeWithFiles(JsonNode spec) throws Exception {
                assertEquals(1, attempts.incrementAndGet());
                assertTrue(image.equals(spec.path("image").textValue()));
                assertEquals("deny", spec.at("/network/mode").textValue());
                assertEquals("main", spec.path("memberKey").textValue());
                return client.executeWithFiles(spec);
            }
        });
        python.sessionFiles(files);
        var definition = (ObjectNode) JSON.readTree(ConfigurationApiTest.DEFINITION);
        var entry = (ObjectNode) definition.at("/members/0");
        var review = entry.deepCopy().put("key", "review");
        entry.withArray("allowTargets").add("review");
        definition.withArray("members").insert(0, review);
        var saved = new ConfigurationStore(fixture.db.source).save(owner, null, null, id(), definition);
        String session = id(), runtimeId = id(), run = id(), grant = id(), key = id(), approval = id();
        fixture.db.tx(c -> {
            update(c, """
                    INSERT INTO studio_agent_session_view
                    (tenant_id,workspace_id,user_id,session_id,official_session_id,official_runtime_session_id,
                     agent_id,configuration_revision,engine,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)
                    """, owner.tenantId(), owner.workspaceId(), owner.userId(), session, id(), runtimeId,
                    saved.get("id").asText(), 1L, "agentscope-service-java-2.0.5", Instant.now().toString());
            for (String origin : Set.of("origin:managed", "origin:python_debug"))
                update(c, """
                        INSERT INTO studio_agent_delivery_view
                        (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                        VALUES (?,?,?,?,?,?,'acknowledged',NULL)
                        """, owner.tenantId(), owner.workspaceId(), owner.userId(), session, origin,
                        hash(("origin:managed".equals(origin) ? "managed-fixture/" : "python-debug/v1/") + session));
            return null;
        });
        var input = JSON.createArrayNode();
        input.addObject().put("name", "rows.csv")
                .put("contentBase64", Base64.getEncoder().encodeToString("2,3".getBytes(UTF_8)));
        var turn = JSON.createObjectNode();
        turn.putObject("fileContext").put("runId", grant)
                .set("attachments", files.begin(owner, runtimeId, grant, SessionFiles.validate(input)));
        var permit = python.permit(owner, saved, node("confirm"), true);
        var link = JSON.createObjectNode().put("configurationRevision", "1");
        link.set("agentId", saved.get("id"));
        var receipt = JSON.createObjectNode().put("runId", run);
        var studio = receipt.putObject("studio").put("requestKey", key);
        permit.bind(link, key, turn, studio);
        long expires = System.currentTimeMillis() + 90_000;
        studio.putObject("nativeTurn").put("runId", run).put("grantId", grant).put("memberKey", "main")
                .put("expiresAt", expires).put("fileAccess", true);
        String script = LocalPythonGatewayIT.SCRIPT;
        var decision = JSON.createObjectNode().put("accepted", true).put("confirmationId", approval)
                .put("expiresAt", expires).put("inputSha256", hash(script));
        fixture.db.tx(c -> {
            for (boolean confirm : new boolean[] {false, true})
                update(c, """
                        INSERT INTO studio_agent_delivery_view
                        (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                        VALUES (?,?,?,?,?,?,'acknowledged',?)
                        """, owner.tenantId(), owner.workspaceId(), owner.userId(), session,
                        confirm ? "decision:" + approval : key,
                        confirm ? hash("tool:" + run + ":" + approval + ":true") : permit.requestHash(hash("sum")),
                        document(c, json(confirm ? decision : receipt)));
            return null;
        });
        var request = JSON.createObjectNode().put("tenantId", owner.tenantId()).put("workspaceId", owner.workspaceId())
                .put("userId", owner.userId()).put("officialRuntimeSessionId", runtimeId).put("requestKey", key)
                .put("memberKey", "main").put("runId", grant).put("grantId", grant).put("operationId", grant)
                .put("code", script).put("approvalId", approval);
        assertThrows(ConfigurationStore.Failure.class,
                () -> python.executeManaged(request.deepCopy().put("memberKey", "review")));
        assertThrows(ConfigurationStore.Failure.class,
                () -> python.executeManaged(request.deepCopy().put("code", script + "\n")));
        assertEquals(0, attempts.get());
        var result = python.executeManaged(request);
        assertTrue("SUM=5".equals(result.path("output").asText().strip()));
        assertEquals(1, result.path("artifacts").size());
        var file = result.at("/artifacts/0");
        assertEquals("sum.txt", file.get("name").asText());
        assertEquals(hash("5"), file.get("sha256").asText());
        String artifact = file.get("id").asText();
        assertArrayEquals("5".getBytes(UTF_8), files.download(owner, session, run, artifact));
        assertThrows(ConfigurationStore.Failure.class, () -> files.download(owner, session, grant, artifact));
        assertTrue(result.equals(python.executeManaged(request)));
        assertEquals(1, attempts.get());
    }
}
