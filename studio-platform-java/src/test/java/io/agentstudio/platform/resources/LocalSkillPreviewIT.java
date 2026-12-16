package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Manual only. Supply an approved local script image ID and studio.test.ruff on Docker Desktop. */
@EnabledIfSystemProperty(named = "studio.test.localSkillPreviewImage", matches = ".+")
class LocalSkillPreviewIT {
    private final String session = Passwords.token();
    private final HttpClient client = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void debugEditsThroughAnIsolatedLocalNode(@TempDir Path temp) throws Exception {
        String image = System.getProperty("studio.test.localSkillPreviewImage");
        assertTrue(image.matches("sha256:[0-9a-f]{64}"), "Supply one full local image ID");
        assertEquals("Mac OS X", System.getProperty("os.name"));
        Path ruff = Path.of(System.getProperty("studio.test.ruff"));
        assertTrue(Files.isExecutable(ruff));
        String nodeKey = Passwords.token();
        var launch = new ProcessBuilder(".venv/bin/python", "-B", "../studio-deploy/run_backend.py",
                "sandbox", "--profile", "test", "--", ".venv/bin/python", "-B", "-m", "uvicorn",
                "studio_sandbox.app:app", "--host", "127.0.0.1", "--port", "0", "--workers", "1",
                "--lifespan", "on", "--no-use-colors", "--no-access-log", "--no-proxy-headers", "--no-server-header")
                .directory(Path.of("../studio-sandbox").toFile()).redirectErrorStream(true);
        var env = launch.environment();
        env.clear();
        env.put("PATH", System.getenv("PATH"));
        env.put("HOME", System.getProperty("user.home"));
        env.put("TMPDIR", Files.createDirectory(temp.resolve("node")).toRealPath().toString());
        env.put("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true");
        env.put("STUDIO_SKILL_SANDBOX_ENABLED", "true");
        env.put("SKILL_SANDBOX_APPROVED_IMAGES", image);
        env.put("SKILL_SANDBOX_AUTH_KEY", nodeKey);
        var runtime = new SkillRuntimeFilesTest();
        var node = launch.start();
        try {
            String endpoint = awaitLoopback(node);
            runtime.setup();
            exercise(runtime, temp, ruff, image, endpoint, nodeKey);
        } finally {
            node.destroy();
            if (!node.waitFor(20, TimeUnit.SECONDS)) node.destroyForcibly().waitFor();
            runtime.closeDatabase();
        }
    }

    private static String awaitLoopback(Process node) throws Exception {
        var address = Pattern.compile("Uvicorn running on (http://127[.]0[.]0[.]1:[0-9]+)");
        var reader = node.inputReader();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (node.isAlive() && System.nanoTime() < until) {
            if (!reader.ready()) {
                Thread.sleep(50);
                continue;
            }
            String line = reader.readLine();
            if (line == null) break;
            var match = address.matcher(line);
            if (match.find()) return match.group(1);
        }
        throw new IllegalStateException("Isolated test node did not bind to loopback");
    }

    private void exercise(SkillRuntimeFilesTest runtime, Path temp, Path ruff, String image,
            String endpoint, String nodeKey) throws Exception {
        var fixture = runtime.fixture;
        var owner = fixture.actor;
        var config = JSON.createObjectNode();
        config.putArray("policies").add(fixture.policy.put("image", image).put("timeoutSeconds", 30));
        config.putArray("approvals");
        config.putArray("draftGrants").addObject().put("userId", owner.userId())
                .set("policyVersionId", fixture.policy.get("id"));
        var policyFile = Files.writeString(temp.resolve("policy.json"), json(config));
        var platform = new PlatformConfiguration(Map.of("STUDIO_ENV", "test",
                "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true", "STUDIO_SKILL_SANDBOX_ENABLED", "true",
                "STUDIO_SKILL_SANDBOX_POLICY_FILE", policyFile.toString(), "SKILL_SANDBOX_URL", endpoint,
                "STUDIO_SKILL_EXECUTION_TOKEN", Passwords.token(), "SKILL_SANDBOX_AUTH_KEY", nodeKey));
        var scripts = SkillScripts.configured(platform);
        var packages = new SkillPackagesApi(fixture.resources, runtime.storage, scripts);
        assertTrue(JSON.valueToTree(packages.policies(owner)).at("/items/0/draftExecution").asBoolean());
        var checks = new SkillWorkspaceChecks(ruff, Set.of("STUDIO_INPUT"), true);
        var access = new InternalSkillAccess(platform, packages, scripts);
        long now = System.currentTimeMillis();
        fixture.db.tx(c -> update(c, """
                INSERT INTO studio_auth_session_view
                    (token_hash,user_id,space_id,expires_at,last_seen,revoked) VALUES (?,?,?,?,?,FALSE)
                """, Passwords.digest(session), owner.userId(), owner.spaceId(), now + 600000, now));
        try (var workbench = new WorkbenchFixture(new Accounts(fixture.db, true), fixture.resources,
                Set.of(WorkspaceHttpApiTest.ORIGIN), false)) {
            workbench.skillWorkspaces = new SkillWorkspaceApi(fixture.resources, runtime.storage, checks, scripts, access);
            try (var server = new PlatformServer(0, new ConfigurationStore(fixture.db.source),
                    Map.of(), null, workbench.build())) {
                server.start();
                var path = "http://127.0.0.1:" + server.port() + "/api/skill-workspaces/sandbox-preview";
                var doc = fixture.input();
                doc.remove(List.of("instructions", "packageHash", "idempotencyKey"));
                doc.put("skillType", "script").put("pythonTarget", "py312");
                // Docker Desktop can expose disabled tunnel devices even with --network=none.
                // Linux IFF_UP is bit 0. Only loopback may be up.
                String isolation = """
                        import os
                        from pathlib import Path

                        assert os.getuid() == 10001
                        interfaces = Path("/sys/class/net")
                        assert (interfaces / "lo").exists()
                        assert not any(int((dev / "flags").read_text(), 16) & 1
                                       for dev in interfaces.iterdir() if dev.is_dir() and dev.name != "lo")
                        assert os.statvfs("/skill").f_flag & os.ST_RDONLY
                        """;
                doc.withArray("files").set(1, fixture.file("scripts/main.py", isolation
                        + "print(STUDIO_INPUT['left'] + STUDIO_INPUT['right'])\n"));
                var first = run(path, doc, 2, 3, "5");
                // A Python runtime error must be terminal, and never lock the next edit.
                doc.withArray("files").set(1, fixture.file("scripts/main.py", isolation
                        + "raise ValueError('preview-error-example')\n"));
                var invalid = JSON.createObjectNode();
                invalid.set("document", doc);
                invalid.putObject("input");
                String failedKey = id();
                var failure = send(path, invalid, failedKey, 422);
                assertEquals("SKILL_PREVIEW_SCRIPT_FAILED", failure.path("error").textValue());
                assertFalse(failure.toString().contains("preview-error-example"));
                assertEquals(failure.path("error"), send(path + "/" + failedKey, null, null, 422).path("error"));
                assertEquals(failure.path("error"), send(path, invalid, failedKey, 422).path("error"));
                doc.withArray("files").set(1, fixture.file("scripts/main.py", isolation
                        + "print(STUDIO_INPUT['left'] * STUDIO_INPUT['right'])\n"));
                var edited = run(path, doc, 4, 7, "28");
                var changedInput = run(path, doc, 6, 7, "42");
                assertNotEquals(first.get("packageHash"), edited.get("packageHash"));
                assertNotEquals(first.get("contentDigest"), edited.get("contentDigest"));
                assertEquals(edited.get("packageHash"), changedInput.get("packageHash"));
                assertEquals(edited.get("contentDigest"), changedInput.get("contentDigest"));
                assertEquals("SKILL_SCRIPT_NOT_APPROVED", assertThrows(ConfigurationStore.Failure.class,
                        () -> scripts.publication(owner.principal(), doc, edited.get("packageHash").asText())).getMessage());
                assertEquals(0, fixture.resources.list(owner, SkillWorkspaceApi.KIND).size());
                assertEquals(0, fixture.resources.list(owner, "agent-resource").size());
                assertEquals(0, fixture.writes.get());
                assertEquals(0, runtime.reads.get());
            }
        }
    }

    private JsonNode run(String path, ObjectNode doc, int left, int right, String expected) throws Exception {
        var body = JSON.createObjectNode();
        body.set("document", doc);
        var check = send(path + "/validate", body, null);
        assertTrue(check.path("valid").asBoolean(), "Static checks failed");
        body.putObject("input").put("left", left).put("right", right);
        String key = id();
        var receipt = send(path, body, key);
        assertEquals("succeeded", receipt.path("status").asText());
        assertEquals(expected, receipt.path("output").asText().strip());
        assertEquals(check.path("contentDigest"), receipt.path("contentDigest"));
        assertEquals(check.path("packageHash"), receipt.path("packageHash"));
        assertEquals(receipt, send(path + "/" + key, null, null));
        assertEquals(receipt, send(path, body, key));
        return receipt;
    }

    private JsonNode send(String path, ObjectNode body, String key) throws Exception {
        return send(path, body, key, 200);
    }

    private JsonNode send(String path, ObjectNode body, String key, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(path)).timeout(Duration.ofSeconds(65))
                .header("Cookie", "studio_session=" + session);
        if (key != null) request.header("Idempotency-Key", key);
        if (body != null) request.header("Origin", WorkspaceHttpApiTest.ORIGIN)
                .header("X-Studio-Request", "1").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json(body)));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode());
        return JSON.readTree(response.body());
    }
}
