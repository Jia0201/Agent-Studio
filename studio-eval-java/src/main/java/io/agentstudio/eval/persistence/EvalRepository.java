package io.agentstudio.eval.persistence;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.persistence.entity.EvalExperimentEntity;
import io.agentstudio.eval.persistence.entity.EvalHumanReviewEntity;
import io.agentstudio.eval.persistence.entity.EvalSuiteEntity;
import io.agentstudio.eval.persistence.entity.EvalSuiteVersionEntity;
import io.agentstudio.eval.persistence.mapper.EvalExperimentMapper;
import io.agentstudio.eval.persistence.mapper.EvalHumanReviewMapper;
import io.agentstudio.eval.persistence.mapper.EvalSuiteMapper;
import io.agentstudio.eval.persistence.mapper.EvalSuiteVersionMapper;
import io.agentstudio.eval.security.EvalAccessGuard;
import io.agentstudio.eval.security.SecretScrubber;

import org.apache.ibatis.session.SqlSession;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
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

    private final EvalOrm orm;
    private final EvalValues values;
    private final EvalSkillRepository skillRepository;
    private final EvalIdempotencyStore idempotencyStore;

    public EvalRepository(DataSource dataSource, EvalOrm orm) {
        this.orm = orm;
        this.values = orm.values();
        this.skillRepository = new EvalSkillRepository(orm, values);
        this.idempotencyStore = new EvalIdempotencyStore(orm, values);
    }

    public boolean ping() {
        try {
            return orm.read(session -> {
                session.getMapper(EvalSuiteMapper.class).ping();
                return true;
            });
        } catch (Exception e) {
            return false;
        }
    }

    // =========================================================================
    // Agent Evaluation Suites & Immutable Version Snapshots
    // =========================================================================

    public List<ObjectNode> listSuites(EvalScope scope, String applicationId) {
        return listSuites(scope, applicationId, false);
    }

    public List<ObjectNode> listSuites(EvalScope scope, String applicationId, boolean knowledge) {
        return orm.read(
                session -> {
                    EvalSuiteMapper mapper = session.getMapper(EvalSuiteMapper.class);
                    LambdaQueryWrapper<EvalSuiteEntity> q =
                            new LambdaQueryWrapper<EvalSuiteEntity>()
                                    .eq(EvalSuiteEntity::getTenantId, scope.tenantId())
                                    .eq(EvalSuiteEntity::getSpaceId, scope.spaceId())
                                    .likeRight(knowledge, EvalSuiteEntity::getApplicationId, "knowledge:")
                                    .notLikeRight(!knowledge, EvalSuiteEntity::getApplicationId, "knowledge:")
                                    .orderByDesc(EvalSuiteEntity::getUpdatedAtMs)
                                    .orderByDesc(EvalSuiteEntity::getId);
                    if (applicationId != null && !applicationId.isBlank()) {
                        q.eq(EvalSuiteEntity::getApplicationId, applicationId.trim());
                    }
                    List<EvalSuiteEntity> rows =
                            mapper.selectPage(new Page<>(1, orm.maxPageSize(), false), q).getRecords();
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
                            mapper.selectPage(
                                            new Page<>(1, orm.maxPageSize(), false),
                                            new LambdaQueryWrapper<EvalSuiteVersionEntity>()
                                                    .eq(
                                                            EvalSuiteVersionEntity::getTenantId,
                                                            scope.tenantId())
                                                    .eq(
                                                            EvalSuiteVersionEntity::getSpaceId,
                                                            scope.spaceId())
                                                    .eq(EvalSuiteVersionEntity::getSuiteId, suiteId)
                                                    .orderByDesc(
                                                            EvalSuiteVersionEntity::getRevision))
                                    .getRecords();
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
        return createSuite(scope, rawPayload, idempotencyKey, runtimeSecrets, false);
    }

    public ObjectNode createSuite(EvalScope scope, ObjectNode rawPayload, String idempotencyKey,
            Collection<String> runtimeSecrets, boolean knowledge) {
        ObjectNode cleanInput = EvalSuiteNormalizer.normalizeSuiteInput(rawPayload, runtimeSecrets);
        if (knowledge != cleanInput.path("application_id").asText().startsWith("knowledge:"))
            throw new EvalApiException(400, "Invalid evaluation owner");
        String digest = EvalSuiteNormalizer.canonicalDigest(cleanInput);
        return idempotent(
                scope,
                "suite:create",
                idempotencyKey,
                digest,
                session -> {
                    long nowMs = System.currentTimeMillis();
                    String nowIso = Instant.ofEpochMilli(nowMs).toString();
                    String suiteId = "suite-" + EvalSuiteNormalizer.shortUuid();
                    String versionId = "sver-" + EvalSuiteNormalizer.shortUuid();

                    ObjectNode record =
                            EvalSuiteNormalizer.buildSuiteRecord(
                                    suiteId, versionId, 1, cleanInput, nowIso, nowIso);
                    long bodyRootId = values.save(session, scope, record, runtimeSecrets, null);

                    EvalSuiteEntity entity = new EvalSuiteEntity();
                    entity.setId(EvalIds.next());
                    entity.setSuiteId(suiteId);
                    entity.setTenantId(scope.tenantId());
                    entity.setSpaceId(scope.spaceId());
                    entity.setUserId(scope.userId());
                    entity.setApplicationId(record.path("application_id").asText());
                    entity.setName(record.path("name").asText());
                    entity.setDescription(
                            EvalSuiteNormalizer.truncate(record.path("description").asText(""), 2000));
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
        ObjectNode cleanInput = EvalSuiteNormalizer.normalizeSuiteInput(rawPayload, runtimeSecrets);
        String digest = EvalSuiteNormalizer.canonicalDigest(cleanInput);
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
                    if (existing.getApplicationId().startsWith("knowledge:") ||
                            cleanInput.path("application_id").asText().startsWith("knowledge:"))
                        throw new EvalApiException(400, "Invalid evaluation owner");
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
                    String versionId = "sver-" + EvalSuiteNormalizer.shortUuid();

                    if (cleanInput.path("application_id").asText("").isBlank()) {
                        cleanInput.put("application_id", existing.getApplicationId());
                    }
                    ObjectNode record =
                            EvalSuiteNormalizer.buildSuiteRecord(
                                    suiteId,
                                    versionId,
                                    nextRev,
                                    cleanInput,
                                    createdIso,
                                    updatedIso);
                    long bodyRootId = values.save(session, scope, record, runtimeSecrets, null);

                    existing.setApplicationId(record.path("application_id").asText());
                    existing.setName(record.path("name").asText());
                    existing.setDescription(
                            EvalSuiteNormalizer.truncate(record.path("description").asText(""), 2000));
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
        return listExperiments(scope, applicationId, limit, null);
    }

    public List<ObjectNode> listExperiments(EvalScope scope, String applicationId, int limit, String checkSuite) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return orm.read(
                session -> {
                    EvalExperimentMapper mapper = session.getMapper(EvalExperimentMapper.class);
                    LambdaQueryWrapper<EvalExperimentEntity> q =
                            new LambdaQueryWrapper<EvalExperimentEntity>()
                                    .eq(EvalExperimentEntity::getTenantId, scope.tenantId())
                                    .eq(EvalExperimentEntity::getSpaceId, scope.spaceId())
                                    .notLikeRight(EvalExperimentEntity::getExperimentId, "part-")
                                    .notLikeRight(checkSuite == null, EvalExperimentEntity::getExperimentId, "check-")
                                    .likeRight(checkSuite != null, EvalExperimentEntity::getExperimentId, "check-")
                                    .eq(checkSuite != null, EvalExperimentEntity::getSuiteId, checkSuite)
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
        String reviewId = "rev-" + EvalSuiteNormalizer.shortUuid();
        String cleanReviewer =
                EvalSuiteNormalizer.truncate(
                        SecretScrubber.scrubText(
                                reviewer == null || reviewer.isBlank()
                                        ? "reviewer"
                                        : reviewer.trim(),
                                runtimeSecrets),
                        80);
        String cleanComment =
                EvalSuiteNormalizer.truncate(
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
                                .selectPage(
                                        new Page<>(1, orm.maxPageSize(), false),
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
                                                        EvalHumanReviewEntity::getCreatedAtMs)
                                                .orderByDesc(EvalHumanReviewEntity::getId))
                                .getRecords());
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
    // Skills Evaluation Suites & Runs (delegated to EvalSkillRepository)
    // =========================================================================

    public List<ObjectNode> listSkillSuites(EvalScope scope) {
        return skillRepository.listSkillSuites(scope);
    }

    public ObjectNode getSkillSuite(EvalScope scope, String suiteId) {
        return skillRepository.getSkillSuite(scope, suiteId);
    }

    public ObjectNode createSkillSuite(
            EvalScope scope, ObjectNode rawPayload, Collection<String> runtimeSecrets) {
        return skillRepository.createSkillSuite(scope, rawPayload, runtimeSecrets);
    }

    public ObjectNode updateSkillSuite(
            EvalScope scope,
            String suiteId,
            ObjectNode rawPayload,
            Collection<String> runtimeSecrets) {
        return skillRepository.updateSkillSuite(scope, suiteId, rawPayload, runtimeSecrets);
    }

    public ObjectNode saveSkillRun(
            EvalScope scope, ObjectNode runNode, Collection<String> runtimeSecrets) {
        return skillRepository.saveSkillRun(scope, runNode, runtimeSecrets);
    }

    public List<ObjectNode> listSkillRuns(EvalScope scope, String suiteId, int limit) {
        return skillRepository.listSkillRuns(scope, suiteId, limit);
    }

    public ObjectNode getSkillRun(EvalScope scope, String runId) {
        return skillRepository.getSkillRun(scope, runId);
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

    private ObjectNode idempotent(
            EvalScope scope,
            String scopeKey,
            String key,
            String digest,
            Function<SqlSession, ObjectNode> action) {
        return idempotencyStore.execute(scope, scopeKey, key, digest, action);
    }

    private void storeIdempotency(
            SqlSession session,
            EvalScope scope,
            String scopeKey,
            String requestKey,
            String digest,
            long responseRootId,
            long nowMs) {
        idempotencyStore.store(session, scope, scopeKey, requestKey, digest, responseRootId, nowMs);
    }
}
