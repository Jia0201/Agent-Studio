package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.fail;
import static io.agentstudio.platform.persistence.Jdbc.update;

import com.fasterxml.jackson.databind.JsonNode;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/** Relational index of a frozen strategy. A missing policy on a historical revision stays absent. */
final class AgentStrategy {
    private AgentStrategy() {}

    private record Field(String key, String column) {
        Object value(JsonNode policy) {
            JsonNode v = policy.path(key);
            if (v.isBoolean()) return v.booleanValue() ? 1 : 0;
            if (v.isNumber()) return v.intValue();
            return v.asText().isEmpty() ? null : v.asText();
        }
    }

    // Identity, entry member and effective model budgets already belong to studio_agent_config.
    private static final List<Field> FIELDS =
            List.of(
                    new Field("mode", "execution_mode"),
                    new Field("collaboration", "collaboration_mode"),
                    new Field("replan", "is_replan_enabled"),
                    new Field("showProgress", "is_progress_visible"),
                    new Field("steps", "max_steps"),
                    new Field("replans", "max_replans"),
                    new Field("shareProgress", "is_progress_shared"),
                    new Field("discussion", "is_discussion_enabled"),
                    new Field("review", "is_review_enabled"),
                    new Field("reassign", "is_reassignment_enabled"),
                    new Field("parallelism", "max_parallelism"),
                    new Field("rounds", "max_rounds"));
    private static final String INSERT =
            "INSERT INTO studio_agent_strategy (tenant_id,space_id,agent_id,revision,"
                    + FIELDS.stream().map(Field::column).collect(Collectors.joining(","))
                    + ") VALUES ("
                    + String.join(",", Collections.nCopies(4 + FIELDS.size(), "?"))
                    + ")";
    static final String COLUMNS =
            ",s.id AS strategy_id,"
                    + FIELDS.stream().map(f -> "s." + f.column).collect(Collectors.joining(","));
    static final String JOIN =
            " LEFT JOIN studio_agent_strategy s ON s.tenant_id=r.tenant_id"
                    + " AND s.space_id=r.workspace_id AND s.agent_id=r.agent_id AND s.revision=r.revision";

    static void write(Connection c, String tenant, String space, String agent, long revision,
            JsonNode definition) throws SQLException {
        if (!definition.has("execution")) return;
        JsonNode policy = definition.get("execution");
        var args = new ArrayList<Object>(List.of(tenant, space, agent, revision));
        for (Field field : FIELDS) args.add(field.value(policy));
        if (update(c, INSERT, args.toArray()) != 1) throw fail(409, "STRATEGY_WRITE_FAILED");
    }

    // Compare in the same SELECT as the immutable revision, including on the migration readback.
    static void verify(ResultSet row, JsonNode definition) throws SQLException {
        var policy = definition.get("execution");
        if ((row.getObject("strategy_id") == null) != (policy == null))
            throw fail(409, "STRATEGY_REVISION_MISMATCH");
        if (policy == null) return;
        for (Field field : FIELDS) {
            var expected = field.value(policy);
            String actual = row.getString(field.column);
            if (!java.util.Objects.equals(actual, expected == null ? null : expected.toString()))
                throw fail(409, "STRATEGY_REVISION_MISMATCH");
        }
    }

    /** Raw configuration endpoints must enforce the same invariants as the workbench. */
    static void validate(JsonNode definition) {
        if (!definition.has("execution")) return;
        var policy = definition.get("execution");
        var limits = definition.path("limits");
        if (policy.path("maxIterations").asInt(8) != limits.path("maxIterations").asInt()
                || policy.path("timeoutSeconds").asInt(120) * 1000 != limits.path("timeoutMs").asInt()
                || policy.path("maxTokens").asLong(-1) != limits.path("maxTokens").asLong(-1))
            throw fail(400, "STRATEGY_LIMITS_MISMATCH");
        String kind = policy.path("collaboration").asText();
        String leader = policy.path("leader").asText();
        String entry = definition.path("entryMemberKey").asText();
        var members = definition.path("members");
        if (("single".equals(kind) && members.size() != 1)
                || (!"teams".equals(kind) && !leader.isEmpty())
                || ("teams".equals(kind) && members.size() < 2)
                || (!leader.isEmpty() && !entry.equals("member_" + leader))
                || (!"single".equals(kind) && leader.isEmpty() && !entry.equals("main")))
            throw fail(400, "STRATEGY_MEMBERS_MISMATCH");
        for (var member : members)
            if (!member.path("allowTargets").isEmpty() && !entry.equals(member.path("key").asText()))
                throw fail(400, "INVALID_DELEGATION_TARGET");
    }
}
