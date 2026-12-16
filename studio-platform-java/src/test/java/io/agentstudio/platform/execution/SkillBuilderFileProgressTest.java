package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.resources.SessionFileAccess;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.resources.SkillPackagesApi;
import io.agentstudio.platform.resources.SkillPackagesApiTest;

import org.junit.jupiter.api.Test;

import java.util.HashMap;

class SkillBuilderFileProgressTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void fileProgressIsBasedOnRealWritesAndReplayedPollsNeverDuplicateIt(boolean export) throws Exception {
        var fixture = new SkillPackagesApiTest();
        fixture.setup();
        try {
            var owner = fixture.actor.principal();
            String key = id(), official = "exec_" + id().replace("-", "");
            String scope = Passwords.digest("skill-builder/" + owner.tenantId() + "/" + owner.workspaceId());
            fixture.db.tx(c -> update(c, "INSERT INTO studio_biz_request_view"
                    + " (actor_id,scope_id,request_key,digest,response_json) VALUES (?,?,?,?,?)",
                    owner.userId(), scope, key, Passwords.digest(key),
                    document(c, json(JSON.createObjectNode().put("status", "pending")))));
            var blobs = new SkillPackagesApi.Blobs() {
                final HashMap<String, byte[]> data = new HashMap<>();
                public void put(String key, byte[] bytes) { data.put(key, bytes); }
                public byte[] get(String key) { return data.get(key); }
            };
            var links = new ExecutionLinks(fixture.db.source, new ConfigurationStore(fixture.db.source), null, null);
            links.sessionFiles(new SessionFiles(fixture.resources, blobs, false));
            var progress = JSON.createArrayNode();
            var records = new BuilderRunRecords(progress::add);
            if (export) {
                var context = new BuilderRuntime.Result("ok", official, id());
                records.scopedRuntime(false);
                records.submitted();
                records.reply();
                assertThrows(Failure.class, () -> records.skillExports(key, links.sessionFiles(), owner, context));
                records.sandboxClosed();
                records.skillExports(key, links.sessionFiles(), owner, context);
                assertFalse(records.fileAccess());
                var batch = SessionFiles.validate(JSON.createArrayNode().add(
                        JSON.createObjectNode().put("name", "examples.txt").put("contentBase64", "dGVzdA==")));
                assertThrows(Failure.class, () -> records.export(id(), batch));
                records.export(key, batch);
                assertThrows(Failure.class, () -> records.export(key, batch));
                var answer = JSON.createObjectNode().put("requestKey", key);
                records.validated(answer);
                assertEquals("examples.txt", answer.at("/generatedFiles/0/name").asText());
                assertEquals(4, answer.at("/generatedFiles/0/size").asInt());
                assertEquals(context.runId(), answer.path("runId").asText());
                assertTrue(answer.path("tools").isEmpty());
                assertEquals("exported", progress.at("/4/step").asText());
                assertEquals("validated", progress.at("/5/step").asText());
                assertFalse(answer.toString().contains("dGVzdA=="));
                return;
            }
            records.skillFiles(key);
            records.scopedRuntime(false);
            var turn = JSON.createObjectNode();
            records.prepareFiles(links, owner, official, turn);
            String run = turn.at("/fileContext/runId").asText();
            assertTrue(turn.at("/fileContext/attachments").isEmpty());
            records.submitted();
            var events = JSON.createArrayNode();
            events.addObject().put("seq", 1).put("type", "session.run_started").putObject("payload").put("run_id", run);
            events.addObject().put("seq", 2).put("type", "tool.call").putObject("payload")
                    .put("toolName", "studio_write_text").put("arguments", "private text");
            assertThrows(Failure.class, () -> records.observe(official, id(), events));
            records.observe(official, run, events);
            assertEquals("write_text", progress.at("/2/step").asText());
            var result = SessionFileAccess.execute(links.sessionFiles(), JSON.createObjectNode()
                    .put("tenantId", owner.tenantId()).put("workspaceId", owner.workspaceId())
                    .put("userId", owner.userId()).put("officialRuntimeSessionId", official)
                    .put("runId", run).put("operationId", id()).put("action", "write")
                    .put("name", "sample.md").put("text", "private text"));
            events.addObject().put("seq", 3).put("type", "tool.result").putObject("payload")
                    .put("toolName", "studio_write_text");
            events.addObject().put("seq", 4).put("type", "agent.message").putObject("payload")
                    .set("generatedFiles", result.get("artifacts"));
            records.observe(official, run, events);
            assertEquals(3, progress.size());
            records.reply();
            records.sandboxClosed();
            var answer = JSON.createObjectNode().put("requestKey", key);
            records.validated(answer);
            assertEquals(result.get("artifacts"), answer.get("generatedFiles"));
            assertEquals(run, answer.get("runId").asText());
            assertEquals("studio_write_text", answer.at("/tools/0").asText());
            assertFalse(answer.toString().contains("private text"));
            assertEquals(progress, answer.get("records"));
        } finally {
            fixture.db.read(c -> {
                c.createStatement().execute("SHUTDOWN");
                return null;
            });
        }
    }

    @Test
    void doesNotBroadenTheHomeAssistantOrGrantScriptExecution() {
        var progress = JSON.createArrayNode();
        var home = new BuilderRunRecords(progress::add);
        home.files(id(), JSON.createArrayNode());
        home.scopedRuntime(false);
        assertThrows(Failure.class, () -> home.skillFiles(id()));
        var events = JSON.createArrayNode();
        events.addObject().put("seq", 1).put("type", "session.run_started").putObject("payload").put("run_id", "run");
        var tool = events.addObject().put("seq", 2).put("type", "tool.call").putObject("payload");
        tool.put("toolName", "studio_read_text");
        home.observe("session", "run", events);
        assertEquals(1, progress.size());
        var skill = new BuilderRunRecords(progress::add);
        skill.skillFiles(id());
        skill.scopedRuntime(true);
        assertThrows(Failure.class, () -> skill.files(id(), JSON.createArrayNode()));
        tool.put("toolName", "python");
        assertThrows(Failure.class, () -> skill.observe("session", "run", events));
    }
}
