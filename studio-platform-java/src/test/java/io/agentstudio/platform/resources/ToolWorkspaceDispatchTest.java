package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;

class ToolWorkspaceDispatchTest {
    @Test void draftTestsAndPinnedCallsUseImmutableSourceAndNeverRetryUnknownResults() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db = new Jdbc(source, PlatformSchema.CURRENT);
        db.read(c -> {
            ProjectionFixture.install(c);
            return null;
        });
        var identity = new Accounts(db, true).bootstrap("19900000003", UUID.randomUUID() + "Ab9!", "工具测试");
        var actor = db.read(c -> Accounts.actor(Jdbc.one(c, Accounts.CONTEXT + " AND u.id=? AND s.id=?",
                identity.get("userId"), identity.get("workspaceId")), ""));
        var resources = new Resources(db, new byte[32], Set.of());
        var tools = new ToolWorkspace(resources);
        var calls = new ArrayList<JsonNode>();
        ToolTestSandbox.install(resources, actor, job -> {
            calls.add(job);
            if (job.at("/input/toolArguments/timeout").asBoolean()) throw new IOException();
            return "{\"answer\":42}";
        });
        var body = JSON.createObjectNode().put("kind", "python").put("name", "Answer")
                .put("functionName", "answer").put("description", "Controlled test")
                .put("source", "def main(input):\n    return {'answer': 42}");
        body.putObject("inputSchema").put("type", "object");
        String id = tools.save(actor, null, null, body, "create").get("id").asText();
        var test = JSON.createObjectNode().put("expectedRevision", "1");
        test.putObject("arguments");
        var output = tools.test(actor, id, test, "run");
        assertEquals(42, output.at("/result/answer").intValue());
        assertEquals(output.toString(), tools.test(actor, id, test, "run").toString());
        assertEquals(1, calls.size());
        var timeout = test.deepCopy();
        timeout.withObject("/arguments").put("timeout", true);
        for (int i = 0; i < 2; i++) {
            var error = assertThrows(Failure.class, () -> tools.test(actor, id, timeout, "lost"));
            assertEquals("TOOL_RESULT_UNKNOWN", error.getMessage());
        }
        assertEquals(2, calls.size());

        var revision = JSON.createObjectNode().put("expectedRevision", "1");
        String first = tools.publish(actor, id, revision, "release").get("publishedVersionId").asText();
        body.put("source", "def main(input):\n    return {'answer': 99}");
        tools.save(actor, id, 2L, body, "edit");
        revision.put("expectedRevision", "3");
        String next = tools.publish(actor, id, revision, "release2").get("publishedVersionId").asText();
        tools.runPublished(actor.principal(), first, test.get("arguments"));
        tools.runPublished(actor.principal(), next, test.get("arguments"));
        assertEquals(first, calls.get(2).get("resourceVersionId").asText());
        assertEquals(next, calls.get(3).get("resourceVersionId").asText());
        assertEquals(calls.get(0).get("packageHash"), calls.get(2).get("packageHash"));
        assertNotEquals(calls.get(2).get("packageHash"), calls.get(3).get("packageHash"));

        ToolTestSandbox.install(resources, actor, job -> {
            calls.add(job);
            if (calls.size() == 5) throw new SkillExecution.AtCapacity();
            return "{\"answer\":99}";
        });
        var latest = test.deepCopy().put("expectedRevision", "4");
        assertEquals("TOOL_SANDBOX_BUSY",
                assertThrows(Failure.class, () -> tools.test(actor, id, latest, "capacity")).getMessage());
        assertEquals("IDEMPOTENCY_CONFLICT",
                assertThrows(Failure.class, () -> tools.test(actor, id, test, "capacity")).getMessage());
        assertEquals(5, calls.size());
        var retried = tools.test(actor, id, latest, "capacity");
        assertEquals(99, retried.at("/result/answer").intValue());
        assertEquals(retried.toString(), tools.test(actor, id, latest, "capacity").toString());
        assertEquals(6, calls.size());
    }
}
