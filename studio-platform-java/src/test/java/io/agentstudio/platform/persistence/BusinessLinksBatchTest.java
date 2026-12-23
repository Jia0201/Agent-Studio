package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.fixtures.ProjectionFixture;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

class BusinessLinksBatchTest {
    private static ObjectNode definition(int size) {
        var agent = ConfigurationStore.JSON.createObjectNode().put("name", "客服").put("entryMemberKey", "m0");
        var roles = agent.putObject("presentation").putObject("members");
        var members = agent.putArray("members");
        for (int i = 0; i < size; i++) {
            String key = "m" + i;
            roles.putObject(key).put("role", "岗位" + i);
            var member = members.addObject().put("key", key).put("name", "成员" + i).put("systemPrompt", "指令" + i);
            member.putObject("parameters").put("temperature", 0).put("max_tokens", 100 + i);
            var targets = member.putArray("allowTargets");
            if (i == 0) for (int j = 1; j < size; j++) targets.add("m" + j);
            var skills = member.putArray("skills");
            for (int j = 0; j < 2; j++) skills.addObject().put("id", key + "-s" + j).put("revision", "3");
        }
        return agent;
    }

    private static int saveLinks(Jdbc db, ObjectNode definition, int revision) throws Exception {
        try (var timing = JdbcTiming.begin()) {
            return db.tx(c -> {
                update(c, "INSERT INTO studio_agent_config"
                                + " (tenant_id,space_id,agent_id,revision,definition_root_id,content_digest,created_at,created_by)"
                                + " VALUES (?,?,?,?,?,?,?,?)",
                        "t", "s", "a", revision, document(c, json(definition)), "hash", "now", "user");
                int before = timing.statements();
                BusinessLinks.agent(c, "t", "s", "a", revision, definition);
                return timing.statements() - before;
            });
        }
    }

    @Test
    void projectionCallsStayConstantAndPreserveMemberOrderAndParameterRoots() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        try (var c = source.getConnection()) {
            ProjectionFixture.install(c);
            var db = new Jdbc(source);
            int small = saveLinks(db, definition(2), 1);
            assertEquals(6, small, "one config update and five JDBC batches");
            assertEquals(small, saveLinks(db, definition(16), 2));

            var members = rows(c, "SELECT * FROM studio_agent_member WHERE revision=2 ORDER BY id");
            var targets = rows(c, "SELECT * FROM studio_agent_delegation WHERE revision=2 ORDER BY id");
            var params = rows(c, "SELECT *,value_node_id AS value_json FROM studio_agent_parameter WHERE revision=2 ORDER BY id");
            var pins = rows(c, "SELECT * FROM studio_agent_binding WHERE revision=2 ORDER BY id");
            assertEquals(16, members.size());
            assertEquals(15, targets.size());
            assertEquals(32, params.size());
            assertEquals(32, pins.size());
            var ids = new HashSet<Long>();
            for (var group : List.of(members, targets, params, pins))
                for (var row : group) {
                    assertEquals("t", text(row, "tenant_id"));
                    assertEquals("s", text(row, "space_id"));
                    assertEquals("a", text(row, "agent_id"));
                    assertTrue(number(row, "id") > 0 && ids.add(number(row, "id")));
                }
            for (int i = 0; i < members.size(); i++) {
                var member = members.get(i);
                String key = "m" + i;
                assertEquals(key, text(member, "member_key"));
                assertEquals("成员" + i, text(member, "member_name"));
                assertEquals("岗位" + i, text(member, "member_role"));
                assertEquals("指令" + i, text(member, "system_prompt"));
                assertEquals(i == 0, yes(member, "is_entry"));
                if (i > 0) {
                    assertEquals("m0", text(targets.get(i - 1), "member_key"));
                    assertEquals(key, text(targets.get(i - 1), "target_key"));
                }
                for (int j = 0; j < 2; j++) {
                    var param = params.get(2 * i + j);
                    assertEquals(key, text(param, "member_key"));
                    assertEquals(j == 0 ? "temperature" : "max_tokens", text(param, "parameter_key"));
                    assertEquals("custom", text(param, "setting_mode"));
                    assertTrue(ids.add(number(param, "value_node_id")));
                    assertEquals(j == 0 ? "0" : String.valueOf(100 + i), text(param, "value_json"));
                    var pin = pins.get(2 * i + j);
                    assertEquals(key, text(pin, "member_key"));
                    assertEquals(key + "-s" + j, text(pin, "resource_id"));
                    assertEquals(j, number(pin, "ordinal_no"));
                }
            }
        }
    }

    @Test
    void nodeFlushInsideOneParameterPreservesSiblingRootsAndValidation() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        try (var c = source.getConnection()) {
            ProjectionFixture.install(c);
            assertThrows(SQLException.class, () -> new RelationalValues.Batch(c));
            var db = new Jdbc(source);
            String nested = "{\"data\":[" + "0,".repeat(127) + "false,null,\"\"]}";
            var roots = db.tx(tx -> {
                try (var batch = new RelationalValues.Batch(tx)) {
                    var ids = List.of(batch.add("true"), batch.add(nested), batch.add("null"));
                    batch.flush();
                    return ids;
                }
            });
            var stored = RelationalValues.load(c, roots);
            assertEquals("true", stored.get(roots.get(0)));
            assertEquals(nested, stored.get(roots.get(1)));
            assertEquals("null", stored.get(roots.get(2)));
            for (String invalid : List.of("{\"a\":0,\"a\":1}", "true false", "[ 0 ]")) {
                assertThrows(SQLException.class, () -> db.tx(tx -> {
                    try (var batch = new RelationalValues.Batch(tx)) {
                        batch.add(nested);
                        return batch.add(invalid);
                    }
                }));
            }
            assertEquals(3, number(one(c, "SELECT COUNT(DISTINCT root_id) AS n FROM studio_value_node"), "n"));
        }
    }

    @Test
    void invalidTargetRollsBackPreviouslyFlushedMembersAndValues() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        try (var c = source.getConnection()) {
            ProjectionFixture.install(c);
            var invalid = definition(16);
            ((ObjectNode) invalid.at("/members/15")).putArray("allowTargets").add("m15");
            var failure = assertThrows(ConfigurationStore.Failure.class, () -> saveLinks(new Jdbc(source), invalid, 1));
            assertEquals("INVALID_DELEGATION_TARGET", failure.getMessage());
            for (String table : List.of("studio_agent_config", "studio_agent_member", "studio_agent_delegation",
                    "studio_agent_binding", "studio_agent_parameter", "studio_value_node"))
                assertEquals(0, number(one(c, "SELECT COUNT(*) AS n FROM " + table), "n"), table);
        }
    }
}
