package io.agentstudio.eval.persistence;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.persistence.entity.EvalSkillRunEntity;
import io.agentstudio.eval.persistence.mapper.EvalSkillRunMapper;
import io.agentstudio.eval.security.SecretScrubber;

import java.util.List;

/** Seed historical rows in isolated databases without keeping a production writer for retired runs. */
public final class LegacySkillRunFixture {
    private LegacySkillRunFixture() {}

    public static ObjectNode insert(EvalOrm orm, EvalScope scope, ObjectNode record) {
        var clean = (ObjectNode) SecretScrubber.scrubJson(record, List.of());
        var row = new EvalSkillRunEntity();
        row.setId(EvalIds.next());
        row.setRunId(clean.get("id").asText());
        row.setTenantId(scope.tenantId());
        row.setSpaceId(scope.spaceId());
        row.setUserId(scope.userId());
        row.setSuiteId(clean.get("suite_id").asText());
        row.setSkillName(clean.path("skill_name").asText("legacy-skill"));
        row.setReleaseGate(clean.path("release_gate").asText("review_required"));
        row.setOverallScore(clean.path("overall_score").asDouble(0.0));
        row.setTraceId(clean.path("trace_id").asText(""));
        row.setCreatedAtMs(System.currentTimeMillis());
        return orm.inTransaction(session -> {
            row.setBodyRootId(orm.values().save(session, scope, clean, List.of(), null));
            session.getMapper(EvalSkillRunMapper.class).insert(row);
            return clean;
        });
    }
}
