package io.agentstudio.eval.persistence;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.persistence.entity.EvalSkillRunEntity;
import io.agentstudio.eval.persistence.entity.EvalSkillSuiteEntity;
import io.agentstudio.eval.persistence.mapper.EvalSkillRunMapper;
import io.agentstudio.eval.persistence.mapper.EvalSkillSuiteMapper;
import io.agentstudio.eval.security.SecretScrubber;

import org.apache.ibatis.session.SqlSession;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

/** Multi-tenant MyBatis-Plus store for Skills Evaluation Suites and Runs. */
final class EvalSkillRepository {
    private final EvalOrm orm;
    private final EvalValues values;

    EvalSkillRepository(EvalOrm orm, EvalValues values) {
        this.orm = orm;
        this.values = values;
    }

    List<ObjectNode> listSkillSuites(EvalScope scope) {
        return orm.read(
                session -> {
                    List<EvalSkillSuiteEntity> rows =
                            session.getMapper(EvalSkillSuiteMapper.class)
                                    .selectPage(
                                            new Page<>(1, orm.maxPageSize(), false),
                                            new LambdaQueryWrapper<EvalSkillSuiteEntity>()
                                                    .eq(
                                                            EvalSkillSuiteEntity::getTenantId,
                                                            scope.tenantId())
                                                    .eq(
                                                            EvalSkillSuiteEntity::getSpaceId,
                                                            scope.spaceId())
                                                    .orderByDesc(
                                                            EvalSkillSuiteEntity::getUpdatedAtMs)
                                                    .orderByDesc(EvalSkillSuiteEntity::getId))
                                    .getRecords();
                    return values.readMany(
                            session,
                            scope,
                            rows.stream().map(EvalSkillSuiteEntity::getBodyRootId).toList());
                });
    }

    ObjectNode getSkillSuite(EvalScope scope, String suiteId) {
        return orm.read(
                session -> {
                    EvalSkillSuiteEntity row = findSkillSuiteRow(session, scope, suiteId);
                    return row == null
                            ? null
                            : values.read(session, scope, row.getBodyRootId());
                });
    }

    ObjectNode createSkillSuite(
            EvalScope scope, ObjectNode rawPayload, Collection<String> runtimeSecrets) {
        ObjectNode clean = EvalSuiteNormalizer.normalizeSkillSuiteInput(rawPayload, runtimeSecrets);
        long nowMs = System.currentTimeMillis();
        String nowIso = Instant.ofEpochMilli(nowMs).toString();
        String suiteId = "sksuite-" + EvalSuiteNormalizer.shortUuid();
        ObjectNode record =
                EvalSuiteNormalizer.buildSkillSuiteRecord(suiteId, 1, clean, nowIso, nowIso);
        EvalSkillSuiteEntity entity = new EvalSkillSuiteEntity();
        entity.setId(EvalIds.next());
        entity.setSuiteId(suiteId);
        entity.setTenantId(scope.tenantId());
        entity.setSpaceId(scope.spaceId());
        entity.setUserId(scope.userId());
        String skillId = record.path("skill").path("skill_id").asText("");
        entity.setSkillId(skillId.isBlank() ? null : skillId);
        entity.setSkillName(
                EvalSuiteNormalizer.truncate(
                        record.path("skill").path("name").asText("unnamed-skill"), 120));
        entity.setName(
                EvalSuiteNormalizer.truncate(
                        record.path("name").asText("Skill Eval Suite"), 120));
        entity.setRevision(1);
        entity.setCreatedAtMs(nowMs);
        entity.setUpdatedAtMs(nowMs);

        orm.inTransaction(
                session -> {
                    entity.setBodyRootId(
                            values.save(session, scope, record, runtimeSecrets, null));
                    session.getMapper(EvalSkillSuiteMapper.class).insert(entity);
                    return null;
                });
        return record;
    }

    ObjectNode updateSkillSuite(
            EvalScope scope,
            String suiteId,
            ObjectNode rawPayload,
            Collection<String> runtimeSecrets) {
        ObjectNode clean = EvalSuiteNormalizer.normalizeSkillSuiteInput(rawPayload, runtimeSecrets);
        return orm.inTransaction(
                session -> {
                    EvalSkillSuiteEntity existing = findSkillSuiteRow(session, scope, suiteId);
                    if (existing == null) {
                        throw new EvalApiException(404, "Skill evaluation suite not found");
                    }
                    long nowMs = System.currentTimeMillis();
                    String createdIso = Instant.ofEpochMilli(existing.getCreatedAtMs()).toString();
                    String updatedIso = Instant.ofEpochMilli(nowMs).toString();
                    int nextRev = existing.getRevision() + 1;
                    ObjectNode record =
                            EvalSuiteNormalizer.buildSkillSuiteRecord(
                                    suiteId, nextRev, clean, createdIso, updatedIso);
                    long bodyRootId =
                            values.save(
                                    session,
                                    scope,
                                    record,
                                    runtimeSecrets,
                                    existing.getBodyRootId());

                    String skillId = record.path("skill").path("skill_id").asText("");
                    existing.setSkillId(skillId.isBlank() ? null : skillId);
                    existing.setSkillName(
                            EvalSuiteNormalizer.truncate(
                                    record.path("skill").path("name").asText("unnamed-skill"),
                                    120));
                    existing.setName(
                            EvalSuiteNormalizer.truncate(
                                    record.path("name").asText("Skill Eval Suite"), 120));
                    existing.setRevision(nextRev);
                    existing.setBodyRootId(bodyRootId);
                    existing.setUpdatedAtMs(nowMs);
                    int changed =
                            session.getMapper(EvalSkillSuiteMapper.class)
                                    .update(
                                            existing,
                                            new LambdaUpdateWrapper<EvalSkillSuiteEntity>()
                                                    .eq(
                                                            EvalSkillSuiteEntity::getTenantId,
                                                            scope.tenantId())
                                                    .eq(
                                                            EvalSkillSuiteEntity::getSpaceId,
                                                            scope.spaceId())
                                                    .eq(
                                                            EvalSkillSuiteEntity::getId,
                                                            existing.getId())
                                                    .eq(
                                                            EvalSkillSuiteEntity::getRevision,
                                                            nextRev - 1));
                    if (changed != 1) throw new EvalApiException(412, "Suite revision changed");
                    return record;
                });
    }

    ObjectNode saveSkillRun(
            EvalScope scope, ObjectNode runNode, Collection<String> runtimeSecrets) {
        ObjectNode clean = (ObjectNode) SecretScrubber.scrubJson(runNode, runtimeSecrets);
        long nowMs = System.currentTimeMillis();

        EvalSkillRunEntity entity = new EvalSkillRunEntity();
        entity.setId(EvalIds.next());
        entity.setRunId(clean.path("id").asText());
        entity.setTenantId(scope.tenantId());
        entity.setSpaceId(scope.spaceId());
        entity.setUserId(scope.userId());
        String suiteId = clean.path("suite_id").asText("");
        entity.setSuiteId(suiteId.isBlank() ? null : suiteId);
        String skillId = clean.path("skill_id").asText("");
        entity.setSkillId(skillId.isBlank() ? null : skillId);
        entity.setSkillName(
                EvalSuiteNormalizer.truncate(
                        clean.path("skill_name").asText("unnamed-skill"), 120));
        entity.setReleaseGate(clean.path("release_gate").asText("review_required"));
        entity.setOverallScore(clean.path("overall_score").asDouble(0.0));
        entity.setTraceId(clean.path("trace_id").asText(""));
        entity.setCreatedAtMs(nowMs);

        orm.inTransaction(
                session -> {
                    entity.setBodyRootId(
                            values.save(session, scope, clean, runtimeSecrets, null));
                    session.getMapper(EvalSkillRunMapper.class).insert(entity);
                    return null;
                });
        return clean;
    }

    List<ObjectNode> listSkillRuns(EvalScope scope, String suiteId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return orm.read(
                session -> {
                    LambdaQueryWrapper<EvalSkillRunEntity> q =
                            new LambdaQueryWrapper<EvalSkillRunEntity>()
                                    .eq(EvalSkillRunEntity::getTenantId, scope.tenantId())
                                    .eq(EvalSkillRunEntity::getSpaceId, scope.spaceId())
                                    .orderByDesc(EvalSkillRunEntity::getCreatedAtMs)
                                    .orderByDesc(EvalSkillRunEntity::getId);
                    if (suiteId != null && !suiteId.isBlank()) {
                        q.eq(EvalSkillRunEntity::getSuiteId, suiteId.trim());
                    }
                    List<EvalSkillRunEntity> rows =
                            session.getMapper(EvalSkillRunMapper.class)
                                    .selectPage(new Page<>(1, safeLimit, false), q).getRecords();
                    return values.readMany(
                            session,
                            scope,
                            rows.stream().map(EvalSkillRunEntity::getBodyRootId).toList());
                });
    }

    ObjectNode getSkillRun(EvalScope scope, String runId) {
        return orm.read(
                session -> {
                    EvalSkillRunEntity row =
                            session.getMapper(EvalSkillRunMapper.class)
                                    .selectOne(
                                            new LambdaQueryWrapper<EvalSkillRunEntity>()
                                                    .eq(
                                                            EvalSkillRunEntity::getTenantId,
                                                            scope.tenantId())
                                                    .eq(
                                                            EvalSkillRunEntity::getSpaceId,
                                                            scope.spaceId())
                                                    .eq(EvalSkillRunEntity::getRunId, runId));
                    return row == null
                            ? null
                            : values.read(session, scope, row.getBodyRootId());
                });
    }

    private EvalSkillSuiteEntity findSkillSuiteRow(
            SqlSession session, EvalScope scope, String suiteId) {
        return session.getMapper(EvalSkillSuiteMapper.class)
                .selectOne(
                        new LambdaQueryWrapper<EvalSkillSuiteEntity>()
                                .eq(EvalSkillSuiteEntity::getTenantId, scope.tenantId())
                                .eq(EvalSkillSuiteEntity::getSpaceId, scope.spaceId())
                                .eq(EvalSkillSuiteEntity::getSuiteId, suiteId));
    }
}
