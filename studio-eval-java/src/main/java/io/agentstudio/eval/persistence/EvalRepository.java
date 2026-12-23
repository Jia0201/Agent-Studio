package io.agentstudio.eval.persistence;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.persistence.entity.EvalExperimentEntity;
import io.agentstudio.eval.persistence.entity.EvalHumanReviewEntity;
import io.agentstudio.eval.persistence.entity.EvalIdempotencyEntity;
import io.agentstudio.eval.persistence.entity.EvalSkillRunEntity;
import io.agentstudio.eval.persistence.entity.EvalSkillSuiteEntity;
import io.agentstudio.eval.persistence.entity.EvalSuiteEntity;
import io.agentstudio.eval.persistence.entity.EvalSuiteVersionEntity;
import io.agentstudio.eval.persistence.mapper.EvalExperimentMapper;
import io.agentstudio.eval.persistence.mapper.EvalHumanReviewMapper;
import io.agentstudio.eval.persistence.mapper.EvalIdempotencyMapper;
import io.agentstudio.eval.persistence.mapper.EvalSkillRunMapper;
import io.agentstudio.eval.persistence.mapper.EvalSkillSuiteMapper;
import io.agentstudio.eval.persistence.mapper.EvalSuiteMapper;
import io.agentstudio.eval.persistence.mapper.EvalSuiteVersionMapper;
import io.agentstudio.eval.security.EvalAccessGuard;
import io.agentstudio.eval.security.SecretScrubber;

import org.apache.ibatis.session.SqlSession;
import org.springframework.dao.DataAccessException;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import javax.sql.DataSource;

/**
 * Multi-tenant MyBatis-Plus repository for Agent Suites, Suite Versions, Experiments, Human
 * Reviews, Idempotency keys, Skills Eval Suites, and Skills Eval Runs. Defensive rule: scrub
 * credentials before splitting a record into scoped typed values.
 */
public class EvalRepository {
    private static final ObjectMapper JSON =
            new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final DataSource dataSource;
    private final EvalOrm orm;
    private final EvalValues values;

    public EvalRepository(DataSource dataSource, EvalOrm orm) {
        this.dataSource = dataSource;
        this.orm = orm;
        this.values = orm.values();
    }

    public boolean ping() {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement()) {
            return st.execute("SELECT 1 FROM studio_eval_suite WHERE 1 = 0");
        } catch (Exception e) {
            return false;
        }
    }

    // =========================================================================
    // Agent Evaluation Suites & Immutable Version Snapshots
    // =========================================================================

    public List<ObjectNode> listSuites(EvalScope scope, String applicationId) {
        return orm.read(
                session -> {
                    EvalSuiteMapper mapper = session.getMapper(EvalSuiteMapper.class);
                    LambdaQueryWrapper<EvalSuiteEntity> q =
                            new LambdaQueryWrapper<EvalSuiteEntity>()
                                    .eq(EvalSuiteEntity::getTenantId, scope.tenantId())
                                    .eq(EvalSuiteEntity::getSpaceId, scope.spaceId())
                                    .orderByDesc(EvalSuiteEntity::getUpdatedAtMs);
                    if (applicationId != null && !applicationId.isBlank()) {
                        q.eq(EvalSuiteEntity::getApplicationId, applicationId.trim());
                    }
                    List<EvalSuiteEntity> rows = mapper.selectList(q);
                    return values.readMany(
                            session,
                            scope,
                            rows.stream().map(EvalSuiteEntity::getBodyRootId).toList());
                });
    }

    public ObjectNode getSuite(EvalScope scope, String suiteId) {
        return orm.read(
                session -> {
                    EvalSuiteEntity row = findSuiteRow(session, scope, suiteId);
                    return row == null
                            ? null
                            : values.read(session, scope, row.getBodyRootId());
                });
    }

    public ObjectNode getSuiteVersion(EvalScope scope, String versionId) {
        return orm.read(
                session -> {
                    EvalSuiteVersionMapper mapper = session.getMapper(EvalSuiteVersionMapper.class);
                    EvalSuiteVersionEntity row =
                            mapper.selectOne(
                                    new LambdaQueryWrapper<EvalSuiteVersionEntity>()
                                            .eq(
                                                    EvalSuiteVersionEntity::getTenantId,
                                                    scope.tenantId())
                                            .eq(EvalSuiteVersionEntity::getSpaceId, scope.spaceId())
                                            .eq(EvalSuiteVersionEntity::getVersionId, versionId));
                    return row == null
                            ? null
                            : values.read(session, scope, row.getBodyRootId());
                });
    }

    public List<ObjectNode> listSuiteVersions(EvalScope scope, String suiteId) {
        return orm.read(
                session -> {
                    EvalSuiteVersionMapper mapper = session.getMapper(EvalSuiteVersionMapper.class);
                    List<EvalSuiteVersionEntity> rows =
                            mapper.selectList(
                                    new LambdaQueryWrapper<EvalSuiteVersionEntity>()
                                            .eq(
                                                    EvalSuiteVersionEntity::getTenantId,
                                                    scope.tenantId())
                                            .eq(EvalSuiteVersionEntity::getSpaceId, scope.spaceId())
                                            .eq(EvalSuiteVersionEntity::getSuiteId, suiteId)
                                            .orderByDesc(EvalSuiteVersionEntity::getRevision));
                    return values.readMany(
                            session,
                            scope,
                            rows.stream().map(EvalSuiteVersionEntity::getBodyRootId).toList());
                });
    }

    public ObjectNode createSuite(
            EvalScope scope,
            ObjectNode rawPayload,
            String idempotencyKey,
            Collection<String> runtimeSecrets) {
        ObjectNode cleanInput = normalizeSuiteInput(rawPayload, runtimeSecrets);
        String digest = canonicalDigest(cleanInput);
        return idempotent(
                scope,
                "suite:create",
                idempotencyKey,
                digest,
                session -> {
                    long nowMs = System.currentTimeMillis();
                    String nowIso = Instant.ofEpochMilli(nowMs).toString();
                    String suiteId = "suite-" + shortUuid();
                    String versionId = "sver-" + shortUuid();

                    ObjectNode record =
                            buildSuiteRecord(suiteId, versionId, 1, cleanInput, nowIso, nowIso);
                    long bodyRootId = values.save(session, scope, record, runtimeSecrets, null);

                    EvalSuiteEntity entity = new EvalSuiteEntity();
                    entity.setId(EvalIds.next());
                    entity.setSuiteId(suiteId);
                    entity.setTenantId(scope.tenantId());
                    entity.setSpaceId(scope.spaceId());
                    entity.setUserId(scope.userId());
                    entity.setApplicationId(record.path("application_id").asText());
                    entity.setName(record.path("name").asText());
                    entity.setDescription(truncate(record.path("description").asText(""), 2000));
                    entity.setRevision(1);
                    entity.setVersionId(versionId);
                    entity.setBodyRootId(bodyRootId);
                    entity.setCreatedAtMs(nowMs);
                    entity.setUpdatedAtMs(nowMs);
                    session.getMapper(EvalSuiteMapper.class).insert(entity);

                    insertSuiteVersion(session, scope, suiteId, versionId, 1, bodyRootId, nowMs);
                    storeIdempotency(
                            session,
                            scope,
                            "suite:create",
                            idempotencyKey,
                            digest,
                            bodyRootId,
                            nowMs);
                    return record;
                });
    }

    public ObjectNode updateSuite(
            EvalScope scope,
            String suiteId,
            ObjectNode rawPayload,
            Integer expectedRevision,
            String idempotencyKey,
            Collection<String> runtimeSecrets) {
        ObjectNode cleanInput = normalizeSuiteInput(rawPayload, runtimeSecrets);
        String digest = canonicalDigest(cleanInput);
        String scopeKey = "suite:update:" + suiteId;

        return idempotent(
                scope,
                scopeKey,
                idempotencyKey,
                digest,
                session -> {
                    EvalSuiteEntity existing = findSuiteRow(session, scope, suiteId);
                    if (existing == null) {
                        throw new EvalApiException(404, "Evaluation suite not found");
                    }
                    if (expectedRevision != null
                            && !expectedRevision.equals(existing.getRevision())) {
                        throw new EvalApiException(
                                412,
                                "Suite revision conflict: expected "
                                        + expectedRevision
                                        + " but current is "
                                        + existing.getRevision());
                    }

                    long nowMs = System.currentTimeMillis();
                    String createdIso = Instant.ofEpochMilli(existing.getCreatedAtMs()).toString();
                    String updatedIso = Instant.ofEpochMilli(nowMs).toString();
                    int nextRev = existing.getRevision() + 1;
                    String versionId = "sver-" + shortUuid();

                    if (cleanInput.path("application_id").asText("").isBlank()) {
                        cleanInput.put("application_id", existing.getApplicationId());
                    }
                    ObjectNode record =
                            buildSuiteRecord(
                                    suiteId,
                                    versionId,
                                    nextRev,
                                    cleanInput,
                                    createdIso,
                                    updatedIso);
                    long bodyRootId = values.save(session, scope, record, runtimeSecrets, null);

                    existing.setApplicationId(record.path("application_id").asText());
                    existing.setName(record.path("name").asText());
                    existing.setDescription(truncate(record.path("description").asText(""), 2000));
                    existing.setRevision(nextRev);
                    existing.setVersionId(versionId);
                    existing.setBodyRootId(bodyRootId);
                    existing.setUpdatedAtMs(nowMs);
                    int changed =
                            session.getMapper(EvalSuiteMapper.class)
                                    .update(
                                            existing,
                                            new LambdaUpdateWrapper<EvalSuiteEntity>()
                                                    .eq(
                                                            EvalSuiteEntity::getTenantId,
                                                            scope.tenantId())
                                                    .eq(
                                                            EvalSuiteEntity::getSpaceId,
                                                            scope.spaceId())
                                                    .eq(EvalSuiteEntity::getId, existing.getId())
                                                    .eq(EvalSuiteEntity::getRevision, nextRev - 1));
                    if (changed != 1) throw new EvalApiException(412, "Suite revision changed");

                    insertSuiteVersion(
                            session, scope, suiteId, versionId, nextRev, bodyRootId, nowMs);
                    storeIdempotency(
                            session, scope, scopeKey, idempotencyKey, digest, bodyRootId, nowMs);
                    return record;
                });
    }

    // =========================================================================
    // Agent Experiments
    // =========================================================================

    public ObjectNode saveExperiment(
            EvalScope scope, ObjectNode experimentNode, Collection<String> runtimeSecrets) {
        ObjectNode clean = (ObjectNode) SecretScrubber.scrubJson(experimentNode, runtimeSecrets);
        long nowMs = System.currentTimeMillis();

        EvalExperimentEntity entity = new EvalExperimentEntity();
        entity.setId(EvalIds.next());
        entity.setExperimentId(clean.path("id").asText());
        entity.setTenantId(scope.tenantId());
        entity.setSpaceId(scope.spaceId());
        entity.setUserId(scope.userId());
        entity.setApplicationId(clean.path("application_id").asText("default"));
        entity.setSuiteId(clean.path("suite_id").asText());
        entity.setSuiteVersionId(clean.path("suite_version_id").asText());
        entity.setCandidateVersionId(clean.path("candidate_version_id").asText("candidate"));
        String baseline = clean.path("baseline_version_id").asText("");
        entity.setBaselineVersionId(baseline.isBlank() ? null : baseline);
        entity.setTrials(clean.path("trials").asInt(1));
        entity.setStatus(clean.path("status").asText("completed"));
        String releaseGate =
                clean.has("comparison") && clean.get("comparison").isObject()
                        ? clean.get("comparison").path("release_gate").asText("pass")
                        : (clean.path("summary").path("candidate_failed_cases").asInt(0) == 0
                                ? "pass"
                                : "review_required");
        entity.setReleaseGate(clean.path("release_gate").asText(releaseGate));
        JsonNode summary = clean.path("summary");
        entity.setPassRate(summary.path("candidate_pass_rate").asDouble(0.0));
        entity.setPassAtK(summary.path("candidate_pass_at_k").asDouble(0.0));
        entity.setPassPowerK(summary.path("candidate_pass_power_k").asDouble(0.0));
        entity.setAvgScore(summary.path("candidate_avg_score").asDouble(0.0));
        entity.setCreatedAtMs(nowMs);
        entity.setCompletedAtMs(nowMs);

        orm.inTransaction(
                session -> {
                    entity.setBodyRootId(
                            values.save(session, scope, clean, runtimeSecrets, null));
                    session.getMapper(EvalExperimentMapper.class).insert(entity);
                    return null;
                });
        return clean;
    }

    public List<ObjectNode> listExperiments(EvalScope scope, String applicationId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return orm.read(
                session -> {
                    EvalExperimentMapper mapper = session.getMapper(EvalExperimentMapper.class);
                    LambdaQueryWrapper<EvalExperimentEntity> q =
                            new LambdaQueryWrapper<EvalExperimentEntity>()
                                    .eq(EvalExperimentEntity::getTenantId, scope.tenantId())
                                    .eq(EvalExperimentEntity::getSpaceId, scope.spaceId())
                                    .orderByDesc(EvalExperimentEntity::getCreatedAtMs)
                                    .orderByDesc(EvalExperimentEntity::getId);
                    if (applicationId != null && !applicationId.isBlank()) {
                        q.eq(EvalExperimentEntity::getApplicationId, applicationId.trim());
                    }
                    List<EvalExperimentEntity> rows = mapper.selectPage(new Page<>(1, safeLimit, false), q).getRecords();
                    return values.readMany(
                            session,
                            scope,
                            rows.stream().map(EvalExperimentEntity::getBodyRootId).toList());
                });
    }

    public ObjectNode getExperiment(EvalScope scope, String experimentId) {
        return orm.read(
                session -> {
                    EvalExperimentMapper mapper = session.getMapper(EvalExperimentMapper.class);
                    EvalExperimentEntity row =
                            mapper.selectOne(
                                    new LambdaQueryWrapper<EvalExperimentEntity>()
                                            .eq(EvalExperimentEntity::getTenantId, scope.tenantId())
                                            .eq(EvalExperimentEntity::getSpaceId, scope.spaceId())
                                            .eq(
                                                    EvalExperimentEntity::getExperimentId,
                                                    experimentId));
                    return row == null
                            ? null
                            : values.read(session, scope, row.getBodyRootId());
                });
    }

    // =========================================================================
    // Human Reviews & Calibration
    // =========================================================================

    public ObjectNode addHumanReview(
            EvalScope scope,
            String experimentId,
            String caseId,
            int trialIndex,
            String reviewer,
            boolean passed,
            double score,
            String comment,
            Boolean modelPassed,
            Collection<String> runtimeSecrets) {
        long nowMs = System.currentTimeMillis();
        String reviewId = "rev-" + shortUuid();
        String cleanReviewer =
                truncate(
                        SecretScrubber.scrubText(
                                reviewer == null || reviewer.isBlank()
                                        ? "reviewer"
                                        : reviewer.trim(),
                                runtimeSecrets),
                        80);
        String cleanComment =
                truncate(
                        SecretScrubber.scrubText(comment == null ? "" : comment, runtimeSecrets),
                        2000);
        double clampedScore = Math.max(0.0, Math.min(1.0, score));
        Boolean agrees = modelPassed == null ? null : (passed == modelPassed);

        EvalHumanReviewEntity entity = new EvalHumanReviewEntity();
        entity.setId(EvalIds.next());
        entity.setReviewId(reviewId);
        entity.setTenantId(scope.tenantId());
        entity.setSpaceId(scope.spaceId());
        entity.setExperimentId(experimentId);
        entity.setCaseId(caseId);
        entity.setTrialIndex(Math.max(0, trialIndex));
        entity.setReviewer(cleanReviewer);
        entity.setPassed(passed ? 1 : 0);
        entity.setScore(clampedScore);
        entity.setComment(cleanComment);
        entity.setModelPassed(modelPassed == null ? null : (modelPassed ? 1 : 0));
        entity.setAgreesWithModel(agrees == null ? null : (agrees ? 1 : 0));
        entity.setCreatedAtMs(nowMs);

        orm.inTransaction(
                session -> {
                    session.getMapper(EvalHumanReviewMapper.class).insert(entity);
                    return null;
                });
        return reviewToJson(entity);
    }

    public List<EvalHumanReviewEntity> listHumanReviewEntities(
            EvalScope scope, String experimentId) {
        return orm.read(
                session ->
                        session.getMapper(EvalHumanReviewMapper.class)
                                .selectList(
                                        new LambdaQueryWrapper<EvalHumanReviewEntity>()
                                                .eq(
                                                        EvalHumanReviewEntity::getTenantId,
                                                        scope.tenantId())
                                                .eq(
                                                        EvalHumanReviewEntity::getSpaceId,
                                                        scope.spaceId())
                                                .eq(
                                                        EvalHumanReviewEntity::getExperimentId,
                                                        experimentId)
                                                .orderByDesc(
                                                        EvalHumanReviewEntity::getCreatedAtMs)));
    }

    public static ObjectNode reviewToJson(EvalHumanReviewEntity e) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", e.getReviewId());
        node.put("experiment_id", e.getExperimentId());
        node.put("case_id", e.getCaseId());
        node.put("trial_index", e.getTrialIndex() == null ? 0 : e.getTrialIndex());
        node.put("reviewer", e.getReviewer());
        node.put("passed", e.getPassed() != null && e.getPassed() == 1);
        node.put("score", e.getScore() == null ? 0.0 : e.getScore());
        node.put("comment", e.getComment() == null ? "" : e.getComment());
        if (e.getModelPassed() == null) {
            node.putNull("model_passed");
        } else {
            node.put("model_passed", e.getModelPassed() == 1);
        }
        if (e.getAgreesWithModel() == null) {
            node.putNull("agrees_with_model");
        } else {
            node.put("agrees_with_model", e.getAgreesWithModel() == 1);
        }
        node.put("created_at", Instant.ofEpochMilli(e.getCreatedAtMs()).toString());
        return node;
    }

    // =========================================================================
    // Skills Evaluation Suites & Runs
    // =========================================================================

    public List<ObjectNode> listSkillSuites(EvalScope scope) {
        return orm.read(
                session -> {
                    List<EvalSkillSuiteEntity> rows =
                            session.getMapper(EvalSkillSuiteMapper.class)
                                    .selectList(
                                            new LambdaQueryWrapper<EvalSkillSuiteEntity>()
                                                    .eq(
                                                            EvalSkillSuiteEntity::getTenantId,
                                                            scope.tenantId())
                                                    .eq(
                                                            EvalSkillSuiteEntity::getSpaceId,
                                                            scope.spaceId())
                                                    .orderByDesc(
                                                            EvalSkillSuiteEntity::getUpdatedAtMs));
                    return values.readMany(
                            session,
                            scope,
                            rows.stream().map(EvalSkillSuiteEntity::getBodyRootId).toList());
                });
    }

    public ObjectNode getSkillSuite(EvalScope scope, String suiteId) {
        return orm.read(
                session -> {
                    EvalSkillSuiteEntity row = findSkillSuiteRow(session, scope, suiteId);
                    return row == null
                            ? null
                            : values.read(session, scope, row.getBodyRootId());
                });
    }

    public ObjectNode createSkillSuite(
            EvalScope scope, ObjectNode rawPayload, Collection<String> runtimeSecrets) {
        ObjectNode clean = normalizeSkillSuiteInput(rawPayload, runtimeSecrets);
        long nowMs = System.currentTimeMillis();
        String nowIso = Instant.ofEpochMilli(nowMs).toString();
        String suiteId = "sksuite-" + shortUuid();
        ObjectNode record = buildSkillSuiteRecord(suiteId, 1, clean, nowIso, nowIso);
        EvalSkillSuiteEntity entity = new EvalSkillSuiteEntity();
        entity.setId(EvalIds.next());
        entity.setSuiteId(suiteId);
        entity.setTenantId(scope.tenantId());
        entity.setSpaceId(scope.spaceId());
        entity.setUserId(scope.userId());
        String skillId = record.path("skill").path("skill_id").asText("");
        entity.setSkillId(skillId.isBlank() ? null : skillId);
        entity.setSkillName(
                truncate(record.path("skill").path("name").asText("unnamed-skill"), 120));
        entity.setName(truncate(record.path("name").asText("Skill Eval Suite"), 120));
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

    public ObjectNode updateSkillSuite(
            EvalScope scope,
            String suiteId,
            ObjectNode rawPayload,
            Collection<String> runtimeSecrets) {
        ObjectNode clean = normalizeSkillSuiteInput(rawPayload, runtimeSecrets);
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
                            buildSkillSuiteRecord(suiteId, nextRev, clean, createdIso, updatedIso);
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
                            truncate(
                                    record.path("skill").path("name").asText("unnamed-skill"),
                                    120));
                    existing.setName(truncate(record.path("name").asText("Skill Eval Suite"), 120));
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

    public ObjectNode saveSkillRun(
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
        entity.setSkillName(truncate(clean.path("skill_name").asText("unnamed-skill"), 120));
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

    public List<ObjectNode> listSkillRuns(EvalScope scope, String suiteId, int limit) {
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

    public ObjectNode getSkillRun(EvalScope scope, String runId) {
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

    // =========================================================================
    // Internal Helpers
    // =========================================================================

    private EvalSuiteEntity findSuiteRow(SqlSession session, EvalScope scope, String suiteId) {
        return session.getMapper(EvalSuiteMapper.class)
                .selectOne(
                        new LambdaQueryWrapper<EvalSuiteEntity>()
                                .eq(EvalSuiteEntity::getTenantId, scope.tenantId())
                                .eq(EvalSuiteEntity::getSpaceId, scope.spaceId())
                                .eq(EvalSuiteEntity::getSuiteId, suiteId));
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

    private void insertSuiteVersion(
            SqlSession session,
            EvalScope scope,
            String suiteId,
            String versionId,
            int revision,
            long bodyRootId,
            long createdAtMs) {
        EvalSuiteVersionEntity ver = new EvalSuiteVersionEntity();
        ver.setId(EvalIds.next());
        ver.setVersionId(versionId);
        ver.setSuiteId(suiteId);
        ver.setTenantId(scope.tenantId());
        ver.setSpaceId(scope.spaceId());
        ver.setRevision(revision);
        ver.setBodyRootId(bodyRootId);
        ver.setCreatedAtMs(createdAtMs);
        session.getMapper(EvalSuiteVersionMapper.class).insert(ver);
    }

    /**
     * A conflicting writer can win after the initial lookup. Only consult the committed receipt in
     * a fresh transaction; never repeat the write.
     */
    private ObjectNode idempotent(
            EvalScope scope,
            String scopeKey,
            String key,
            String digest,
            Function<SqlSession, ObjectNode> action) {
        try {
            return orm.inTransaction(
                    session -> {
                        ObjectNode result =
                                lookupIdempotency(session, scope, scopeKey, key, digest);
                        return result == null ? action.apply(session) : result;
                    });
        } catch (DataAccessException | EvalApiException failure) {
            if (key == null
                    || key.isBlank()
                    || (failure instanceof EvalApiException api && api.status() != 412))
                throw failure;
            ObjectNode winner = orm.read(s -> lookupIdempotency(s, scope, scopeKey, key, digest));
            if (winner == null) throw failure;
            return winner;
        }
    }

    private ObjectNode lookupIdempotency(
            SqlSession session,
            EvalScope scope,
            String scopeKey,
            String requestKey,
            String digest) {
        if (requestKey == null || requestKey.isBlank()) return null;
        EvalIdempotencyEntity existing =
                session.getMapper(EvalIdempotencyMapper.class)
                        .selectOne(
                                new LambdaQueryWrapper<EvalIdempotencyEntity>()
                                        .eq(EvalIdempotencyEntity::getTenantId, scope.tenantId())
                                        .eq(EvalIdempotencyEntity::getSpaceId, scope.spaceId())
                                        .eq(EvalIdempotencyEntity::getUserId, scope.userId())
                                        .eq(EvalIdempotencyEntity::getScopeKey, scopeKey)
                                        .eq(
                                                EvalIdempotencyEntity::getRequestKey,
                                                EvalAccessGuard.sha256Hex(requestKey.trim())));
        if (existing == null) return null;
        if (!digest.equals(existing.getRequestDigest())) {
            throw new EvalApiException(
                    409, "Idempotency-Key reused with different request payload");
        }
        return values.read(session, scope, existing.getResponseRootId());
    }

    private void storeIdempotency(
            SqlSession session,
            EvalScope scope,
            String scopeKey,
            String requestKey,
            String digest,
            long responseRootId,
            long nowMs) {
        if (requestKey == null || requestKey.isBlank()) return;
        EvalIdempotencyEntity row = new EvalIdempotencyEntity();
        row.setId(EvalIds.next());
        row.setTenantId(scope.tenantId());
        row.setSpaceId(scope.spaceId());
        row.setUserId(scope.userId());
        row.setScopeKey(scopeKey);
        row.setRequestKey(EvalAccessGuard.sha256Hex(requestKey.trim()));
        row.setRequestDigest(digest);
        row.setResponseRootId(responseRootId);
        row.setCreatedAtMs(nowMs);
        session.getMapper(EvalIdempotencyMapper.class).insert(row);
    }

    private ObjectNode normalizeSuiteInput(ObjectNode raw, Collection<String> runtimeSecrets) {
        ObjectNode scrubbed = (ObjectNode) SecretScrubber.scrubJson(raw, runtimeSecrets);
        String name = scrubbed.path("name").asText("").trim();
        if (name.isEmpty()) {
            throw new EvalApiException(400, "Suite name is required");
        }
        if (name.length() > 120) {
            throw new EvalApiException(400, "Suite name exceeds 120 characters");
        }
        String appId = scrubbed.path("application_id").asText("default").trim();
        if (appId.isEmpty()) appId = "default";

        ObjectNode out = JSON.createObjectNode();
        out.put("application_id", truncate(appId, 128));
        out.put("name", name);
        out.put("description", scrubbed.path("description").asText(""));
        if (raw.has("evaluation_plan")) {
            validatePlan(raw.get("evaluation_plan"));
            out.set("evaluation_plan", scrubbed.get("evaluation_plan"));
        }

        ArrayNode defaultGraders = JSON.createArrayNode();
        if (scrubbed.has("default_graders") && scrubbed.get("default_graders").isArray()) {
            for (JsonNode g : scrubbed.get("default_graders")) {
                if (g.isObject()) defaultGraders.add(g);
            }
        }
        out.set("default_graders", defaultGraders);

        ArrayNode cases = JSON.createArrayNode();
        if (scrubbed.has("cases") && scrubbed.get("cases").isArray()) {
            int idx = 1;
            for (JsonNode c : scrubbed.get("cases")) {
                if (!c.isObject()) continue;
                ObjectNode item = ((ObjectNode) c).deepCopy();
                if (item.path("id").asText("").isBlank()) {
                    item.put("id", "case-" + idx);
                }
                if (item.path("name").asText("").isBlank()) {
                    item.put("name", "Case " + idx);
                }
                if (!item.has("expected_text")) item.put("expected_text", "");
                if (!item.has("must_call") || !item.get("must_call").isArray()) {
                    item.set("must_call", JSON.createArrayNode());
                }
                if (!item.has("must_not_call") || !item.get("must_not_call").isArray()) {
                    item.set("must_not_call", JSON.createArrayNode());
                }
                if (!item.has("expected_trajectory")
                        || !item.get("expected_trajectory").isArray()) {
                    item.set("expected_trajectory", JSON.createArrayNode());
                }
                if (item.path("trajectory_match_mode").asText("").isBlank()) {
                    item.put("trajectory_match_mode", "IN_ORDER");
                }
                if (!item.has("expected_outcome") || !item.get("expected_outcome").isObject()) {
                    item.set("expected_outcome", JSON.createObjectNode());
                }
                if (!item.has("rubrics") || !item.get("rubrics").isArray()) {
                    item.set("rubrics", JSON.createArrayNode());
                }
                if (!item.has("tags") || !item.get("tags").isArray()) {
                    item.set("tags", JSON.createArrayNode());
                }
                cases.add(item);
                idx++;
            }
        }
        out.set("cases", cases);
        return out;
    }

    private static void validatePlan(JsonNode plan) {
        JsonNode threshold = plan.path("threshold");
        JsonNode seeds = plan.path("seeds");
        if (!plan.isObject() || plan.size() != 4
                || !validText(plan.path("scenario")) || !validText(plan.path("criteria"))
                || !threshold.isNumber() || !Double.isFinite(threshold.doubleValue())
                || threshold.doubleValue() < 0 || threshold.doubleValue() > 1
                || !seeds.isArray() || seeds.isEmpty() || seeds.size() > 20) {
            throw new EvalApiException(400, "Invalid evaluation plan");
        }
        for (JsonNode seed : seeds) {
            if (!validText(seed.path("input"))) {
                throw new EvalApiException(400, "Invalid evaluation seed input");
            }
        }
    }

    private static boolean validText(JsonNode value) {
        if (!value.isTextual() || value.textValue().isBlank()) return false;
        String text = value.textValue();
        return text.codePointCount(0, text.length()) <= 4000;
    }

    private ObjectNode buildSuiteRecord(
            String suiteId,
            String versionId,
            int revision,
            ObjectNode input,
            String createdAt,
            String updatedAt) {
        ObjectNode rec = JSON.createObjectNode();
        rec.put("id", suiteId);
        rec.put("version_id", versionId);
        rec.put("revision", revision);
        rec.put("application_id", input.path("application_id").asText("default"));
        rec.put("name", input.path("name").asText());
        rec.put("description", input.path("description").asText(""));
        rec.set("default_graders", input.path("default_graders").deepCopy());
        rec.set("cases", input.path("cases").deepCopy());
        if (input.has("evaluation_plan")) {
            rec.set("evaluation_plan", input.get("evaluation_plan").deepCopy());
        }
        rec.put("created_at", createdAt);
        rec.put("updated_at", updatedAt);
        return rec;
    }

    private ObjectNode normalizeSkillSuiteInput(ObjectNode raw, Collection<String> runtimeSecrets) {
        ObjectNode scrubbed = (ObjectNode) SecretScrubber.scrubJson(raw, runtimeSecrets);
        String name = scrubbed.path("name").asText("").trim();
        if (name.isEmpty()) {
            throw new EvalApiException(400, "Skill evaluation suite name is required");
        }
        if (!scrubbed.has("skill") || !scrubbed.get("skill").isObject()) {
            throw new EvalApiException(400, "skill definition object is required");
        }
        ObjectNode skill = ((ObjectNode) scrubbed.get("skill")).deepCopy();
        if (skill.path("name").asText("").isBlank()) {
            throw new EvalApiException(400, "skill.name is required");
        }
        // Older clients can still edit a suite, but the category is no longer part of a new revision.
        skill.remove("skill_type");
        if (!skill.has("files") || !skill.get("files").isArray()) {
            skill.set("files", JSON.createArrayNode());
        }

        ObjectNode out = JSON.createObjectNode();
        out.put("name", truncate(name, 120));
        out.put("description", scrubbed.path("description").asText(""));
        out.set("skill", skill);
        out.set(
                "trigger_queries",
                scrubbed.has("trigger_queries") && scrubbed.get("trigger_queries").isArray()
                        ? scrubbed.get("trigger_queries").deepCopy()
                        : JSON.createArrayNode());
        out.set(
                "benchmark_cases",
                scrubbed.has("benchmark_cases") && scrubbed.get("benchmark_cases").isArray()
                        ? scrubbed.get("benchmark_cases").deepCopy()
                        : JSON.createArrayNode());
        return out;
    }

    private ObjectNode buildSkillSuiteRecord(
            String suiteId, int revision, ObjectNode input, String createdAt, String updatedAt) {
        ObjectNode rec = JSON.createObjectNode();
        rec.put("id", suiteId);
        rec.put("revision", revision);
        rec.put("name", input.path("name").asText());
        rec.put("description", input.path("description").asText(""));
        rec.set("skill", input.path("skill").deepCopy());
        rec.set("trigger_queries", input.path("trigger_queries").deepCopy());
        rec.set("benchmark_cases", input.path("benchmark_cases").deepCopy());
        rec.put("created_at", createdAt);
        rec.put("updated_at", updatedAt);
        return rec;
    }

    private static String canonicalDigest(JsonNode node) {
        return EvalAccessGuard.sha256Hex(writeJson(node));
    }

    private static String writeJson(JsonNode node) {
        try {
            return JSON.writeValueAsString(node);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize JSON", e);
        }
    }

    private static String shortUuid() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
