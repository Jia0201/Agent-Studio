package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Manual loopback Docker test. Supply the test node's private env file and a pinned Ruff path. */
@EnabledIfSystemProperty(named = "studio.test.localSkillNode", matches = ".+")
class LocalSkillNodeIT {
    @Test
    void publishApproveFreezeAndExecute(@TempDir Path temp) throws Exception {
        var file = Path.of(System.getProperty("studio.test.localSkillNode"));
        var settings = new HashMap<String, String>();
        for (String line : Files.readAllLines(file)) {
            String[] pair = line.split("=", 2);
            if (Set.of("SKILL_SANDBOX_AUTH_KEY", "SKILL_SANDBOX_APPROVED_IMAGES",
                    "STUDIO_SESSION_SANDBOX_TOKEN", "STUDIO_ENV", "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER").contains(pair[0])) {
                assertTrue(pair.length == 2 && settings.putIfAbsent(pair[0], pair[1]) == null);
            }
        }
        var image = settings.getOrDefault("SKILL_SANDBOX_APPROVED_IMAGES", "");
        assertEquals("true", settings.get("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER"));
        assertTrue(Set.of("test", "development").contains(settings.get("STUDIO_ENV")));
        assertTrue(image.matches("sha256:[0-9a-f]{64}"), "Expected one local test image");
        var runtime = new SkillRuntimeFilesTest();
        try {
            runtime.setup();
            var fixture = runtime.fixture;
            var owner = fixture.actor.principal();
            String marker = id();
            var draft = fixture.input();
            draft.remove(List.of("instructions", "packageHash", "idempotencyKey"));
            draft.put("skillType", "script").put("pythonTarget", "py311");
            String script = "print('" + marker + "')\n";
            if (Boolean.getBoolean("studio.test.files")) script = """
                    from pathlib import Path
                    from studio_egress import save_artifact

                    data = Path(STUDIO_ATTACHMENTS[0]['path']).read_bytes()
                    assert data == b'abc'
                    save_artifact('reverse.bin', data[::-1])
                    """ + script;
            draft.withArray("files").set(1, fixture.file("scripts/main.py", script));
            var policy = JSON.createObjectNode();
            policy.putArray("policies").add(fixture.policy.put("image", image));
            var approvals = policy.putArray("approvals");
            var policyFile = temp.resolve("policies.json");
            Files.writeString(policyFile, json(policy));
            String caller = id();
            boolean execution = Boolean.getBoolean("studio.test.executionOnly");
            var environment = new HashMap<>(Map.of(
                    "STUDIO_ENV", "test",
                    "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true", "STUDIO_SKILL_SANDBOX_ENABLED", "true",
                    "STUDIO_SKILL_SANDBOX_POLICY_FILE", policyFile.toString(),
                    "SKILL_SANDBOX_URL", "http://127.0.0.1:" + Integer.getInteger("studio.test.nodePort", 8092),
                    "STUDIO_SKILL_EXECUTION_TOKEN", caller,
                    "SKILL_SANDBOX_AUTH_KEY", settings.get("SKILL_SANDBOX_AUTH_KEY")));
            if (!execution) environment.put("STUDIO_SESSION_SANDBOX_MODE", "required");
            var config = new PlatformConfiguration(environment);
            var checks = new SkillWorkspaceChecks(Path.of(System.getProperty("studio.test.ruff")),
                    Set.of("STUDIO_INPUT", "STUDIO_ATTACHMENTS"), true);
            runtime.workspace = new SkillWorkspaceApi(fixture.resources, runtime.storage, checks,
                    SkillScripts.configured(config));
            var saved = runtime.workspace.save(fixture.actor, null, draft, id());
            String skill = saved.path("id").asText();
            var detail = runtime.workspace.detail(fixture.actor, skill);
            assertThrows(ConfigurationStore.Failure.class, () -> runtime.release(skill, id()));
            String hash = SkillPackagesApi.packageHash(draft.path("files"));
            assertEquals(hash, detail.path("packageHash").asText());
            approvals.addObject().put("policyVersionId", fixture.policy.path("id").asText())
                    .put("userId", owner.userId()).put("entrypoint", "scripts/main.py").put("packageHash", hash);
            Files.writeString(policyFile, json(policy));
            var scripts = SkillScripts.configured(config);
            runtime.workspace = new SkillWorkspaceApi(fixture.resources, runtime.storage, checks, scripts);
            var released = runtime.release(skill, id());
            assertEquals("sandbox", released.path("executionMode").asText());
            if (System.getProperty("studio.test.sessionGateway") != null) {
                LocalSessionGateway.exercise(runtime, scripts, released, config, caller,
                        settings.get("STUDIO_SESSION_SANDBOX_TOKEN"), marker, temp);
                return;
            }
            var agent = runtime.configuration(released, id());
            var compiled = runtime.compiler().skillScripts(scripts).compile(owner, agent);
            assertTrue(compiled.path("definitionFiles").has(SkillScripts.FILE));
            String session = (execution ? "exec_" : "sbx_") + id().replace("-", "");
            fixture.db.tx(c -> update(c, """
                    INSERT INTO studio_agent_session_view
                        (tenant_id,workspace_id,user_id,session_id,official_session_id,official_runtime_session_id,
                         agent_id,configuration_revision,engine,created_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?)
                    """, owner.tenantId(), owner.workspaceId(), owner.userId(), id(), session, session,
                    agent.path("id").asText(), 1L, "pi-agent-java-0.1.0", Instant.now().toString()));
            var request = JSON.createObjectNode().put("tenantId", owner.tenantId())
                    .put("workspaceId", owner.workspaceId()).put("userId", owner.userId())
                    .put("officialRuntimeSessionId", session).put("runId", id())
                    .put("operationId", id()).put("memberKey", "main")
                    .put("resourceVersionId", released.path("versionId").asText());
            request.putObject("input");
            var packages = new SkillPackagesApi(fixture.resources, runtime.storage, scripts);
            try (var platform = new PlatformServer(0, new ConfigurationStore(fixture.db.source), Map.of())) {
                platform.skillExecution(new InternalSkillAccess(config, packages, scripts));
                platform.start();
                var endpoint = URI.create("http://127.0.0.1:" + platform.port() + InternalSkillAccess.PATH);
                var post = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(40))
                        .header("Authorization", "Bearer " + caller).header("Content-Type", "application/json")
                        .header("X-Required-Runtime", "runc")
                        .POST(HttpRequest.BodyPublishers.ofString(json(request))).build();
                var http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build();
                var result = http.send(post, HttpResponse.BodyHandlers.ofString());
                assertEquals(200, result.statusCode());
                assertEquals(marker, JSON.readTree(result.body()).path("output").asText().strip());
                var receipt = fixture.db.read(c -> one(c, "SELECT response_json FROM studio_biz_request_view"
                        + " WHERE request_key=?", request.path("operationId").asText()));
                assertFalse(text(receipt, "response_json").contains(marker));
            }
        } finally {
            runtime.closeDatabase();
        }
    }
}
