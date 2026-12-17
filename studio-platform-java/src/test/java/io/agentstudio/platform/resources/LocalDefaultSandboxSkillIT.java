package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Opt-in. Only the loopback Docker script node is real. Synthetic users, resources and sessions use private H2 data. */
@EnabledIfSystemProperty(named = "studio.test.localSkillNode", matches = ".+")
class LocalDefaultSandboxSkillIT {
    @Test
    void spaceDefaultRunsFrozenPackageWithNoPersonalOrPackageApprovals() throws Exception {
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
        var template = fixture.policy.deepCopy().put("tenantId", id()).put("workspaceId", id())
                .put("image", image).put("timeoutSeconds", 60);
        var config = JSON.createObjectNode().put("defaultSandboxPolicyId", template.path("id").asText());
        config.putArray("policies").add(template);
        var scripts = new SkillScripts(config, true, SessionMode.EXECUTION);
        var selected = scripts.policies(owner).get(0);
        String selectedId = selected.path("id").asText();
        assertNotEquals(template.path("id").asText(), selectedId);
        assertEquals(owner.tenantId(), selected.path("tenantId").asText());
        assertEquals(owner.workspaceId(), selected.path("workspaceId").asText());
        assertTrue(scripts.draftAllowed(owner, selectedId));
        assertEquals(selected, scripts.pythonPolicy(owner));
        var packages = new SkillPackagesApi(fixture.resources, runtime.storage, scripts);
        var input = fixture.input().put("policyVersionId", selectedId).put("name", "offline_sum");
        String script = "print('SUM=' + str(sum(STUDIO_INPUT['values'])))\n";
        input.withArray("files").set(1, fixture.file("scripts/main.py", script));
        input.put("packageHash", SkillPackagesApi.packageHash(input.path("files")));
        var foreign = input.deepCopy().put("policyVersionId", template.path("id").asText());
        assertThrows(ConfigurationStore.Failure.class, () -> packages.create(fixture.actor, foreign));
        var released = (ObjectNode) packages.create(fixture.actor, input);
        assertEquals("ready", released.path("status").asText());
        released.put("version", "1");
        var saved = runtime.configuration(released, "default_skill");
        var definition = saved.path("definition");
        assertEquals(definition, new ExecutionResources(fixture.resources, scripts)
                .freezeDefinition(owner, definition));
        var compiler = runtime.compiler().skillScripts(scripts);
        var compiled = compiler.compile(owner, saved);
        var bindings = JSON.readTree(compiled.path("definitionFiles").path(SkillScripts.FILE).asText());
        assertEquals(1, bindings.size());
        assertEquals(input.get("packageHash"), bindings.at("/0/packageHash"));
        assertEquals(released.get("versionId"), bindings.at("/0/resourceVersionId"));
        assertEquals(compiled, compiler.compile(owner, saved));

        String session = "exec_" + id().replace("-", "");
        fixture.db.tx(c -> update(c, """
                INSERT INTO studio_agent_session_view
                    (tenant_id,workspace_id,user_id,session_id,official_session_id,official_runtime_session_id,
                     agent_id,configuration_revision,engine,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), id(), session, session,
                saved.path("id").asText(), 1L, "agentscope-service-java-2.0.5", Instant.now().toString()));
        var request = JSON.createObjectNode().put("tenantId", owner.tenantId())
                .put("workspaceId", owner.workspaceId()).put("userId", owner.userId())
                .put("officialRuntimeSessionId", session).put("runId", id()).put("operationId", id())
                .put("memberKey", "main").put("resourceVersionId", released.path("versionId").asText());
        request.putObject("input").putArray("values").add(6).add(7);
        var attempts = new AtomicInteger();
        var execution = new SkillExecution(packages, scripts, spec -> {
            assertEquals(1, attempts.incrementAndGet());
            assertTrue(image.equals(spec.path("image").textValue()));
            assertEquals(selectedId, spec.path("environmentVersionId").asText());
            assertEquals(input.get("packageHash"), spec.get("packageHash"));
            assertEquals("deny", spec.at("/network/mode").asText());
            assertEquals(0, spec.at("/network/maxRequests").asInt(-1));
            try {
                return client.execute(spec);
            } catch (Exception failure) {
                return fail("Local node call failed (" + failure.getClass().getSimpleName() + ")");
            }
        });
        for (String field : List.of("tenantId", "workspaceId", "userId", "resourceVersionId", "memberKey"))
            assertThrows(ConfigurationStore.Failure.class,
                    () -> execution.execute(request.deepCopy().put(field, id())));
        assertEquals(0, attempts.get());
        String result = execution.execute(request);
        assertTrue("SUM=13".equals(result.strip()));
        assertTrue(result.equals(execution.execute(request)));
        var conflict = request.deepCopy();
        conflict.putObject("input").put("different", true);
        assertThrows(ConfigurationStore.Failure.class, () -> execution.execute(conflict));
        assertEquals(1, attempts.get());
    }
}
