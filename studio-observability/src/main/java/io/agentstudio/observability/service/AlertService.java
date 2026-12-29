package io.agentstudio.observability.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.agentstudio.observability.model.ObsDomainModels.AnomalyData;
import io.agentstudio.observability.persistence.ObsEntities.ObsAlertAuditRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsAlertNotificationRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsAlertRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsAlertRuleRow;
import io.agentstudio.observability.persistence.ObsMappers.ObsAlertAuditMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsAlertMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsAlertNotificationMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsAlertRuleMapper;
import io.agentstudio.observability.persistence.ObservabilityOrmConfig.ObsOrm;
import io.agentstudio.observability.persistence.SnowflakeIdGenerator;
import io.agentstudio.observability.security.RequestScope;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.ibatis.session.SqlSession;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Workspace-scoped alert rules, inbox notifications, and audit history
 * backed by obs_alert_rule, obs_alert, obs_alert_notification, and obs_alert_audit.
 */
@Service
public class AlertService {
    private static final Set<String> VALID_KINDS = Set.of(
            "tool_loop", "tool_error_cascade", "high_latency",
            "token_spike", "cost_spike", "excessive_depth", "pii_redacted");
    private static final Map<String, Integer> SEVERITY_RANK = Map.of(
            "info", 0, "warning", 1, "critical", 2);
    private static final int NOTIF_BATCH_SIZE = 200;

    private final ObsOrm orm;
    private final SnowflakeIdGenerator idGenerator;

    public AlertService(ObsOrm orm, SnowflakeIdGenerator idGenerator) {
        this.orm = orm;
        this.idGenerator = idGenerator;
    }

    public void onAnomaliesInSession(SqlSession session, RequestScope scope, List<AnomalyData> anomalies) {
        if (anomalies == null || anomalies.isEmpty()) {
            return;
        }
        ObsAlertRuleMapper ruleMapper = session.getMapper(ObsAlertRuleMapper.class);
        ObsAlertMapper alertMapper = session.getMapper(ObsAlertMapper.class);
        ObsAlertNotificationMapper notifMapper = session.getMapper(ObsAlertNotificationMapper.class);
        ObsAlertAuditMapper auditMapper = session.getMapper(ObsAlertAuditMapper.class);

        List<ObsAlertRuleRow> enabledRules = ruleMapper.selectList(
                new LambdaQueryWrapper<ObsAlertRuleRow>()
                        .eq(ObsAlertRuleRow::getTenantId, scope.tenantId())
                        .eq(ObsAlertRuleRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsAlertRuleRow::getIsEnabled, 1));
        if (enabledRules.isEmpty()) {
            return;
        }
        Map<String, ObsAlertRuleRow> byKind = new HashMap<>();
        for (ObsAlertRuleRow r : enabledRules) {
            byKind.put(r.getKind(), r);
        }

        List<AnomalyData> candidates = new ArrayList<>();
        for (AnomalyData anomaly : anomalies) {
            ObsAlertRuleRow rule = byKind.get(anomaly.kind);
            if (rule == null) continue;
            int itemLevel = SEVERITY_RANK.getOrDefault(anomaly.severity, 0);
            int ruleLevel = SEVERITY_RANK.getOrDefault(rule.getMinSeverity(), 0);
            if (itemLevel >= ruleLevel) {
                candidates.add(anomaly);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        candidates.sort(Comparator.comparing(a -> a.id));

        // Batch-check existing alerts to avoid N+1 SELECTs inside the anomaly loop.
        Set<String> existingAnomalyIds = new HashSet<>();
        List<String> candidateIds = candidates.stream().map(a -> a.id).distinct().toList();
        for (int start = 0; start < candidateIds.size(); start += NOTIF_BATCH_SIZE) {
            List<String> chunk = candidateIds.subList(start, Math.min(start + NOTIF_BATCH_SIZE, candidateIds.size()));
            List<ObsAlertRow> found = alertMapper.selectList(
                    new LambdaQueryWrapper<ObsAlertRow>()
                            .select(ObsAlertRow::getAnomalyId)
                            .eq(ObsAlertRow::getTenantId, scope.tenantId())
                            .eq(ObsAlertRow::getWorkspaceId, scope.workspaceId())
                            .in(ObsAlertRow::getAnomalyId, chunk));
            for (ObsAlertRow row : found) {
                existingAnomalyIds.add(row.getAnomalyId());
            }
        }

        long nowMs = System.currentTimeMillis();
        for (AnomalyData anomaly : candidates) {
            if (!existingAnomalyIds.add(anomaly.id)) {
                continue;
            }
            ObsAlertRuleRow rule = byKind.get(anomaly.kind);
            long alertId = idGenerator.nextId();
            ObsAlertRow alert = new ObsAlertRow();
            alert.setId(alertId);
            alert.setTenantId(scope.tenantId());
            alert.setWorkspaceId(scope.workspaceId());
            alert.setRuleId(rule.getId());
            alert.setRuleVersion(rule.getVersion());
            alert.setAnomalyId(anomaly.id);
            alert.setTraceId(anomaly.traceId);
            alert.setKind(anomaly.kind);
            alert.setSeverity(anomaly.severity);
            alert.setDetectedAtMs(anomaly.detectedAtMs);
            alert.setStatus("open");
            alert.setVersion(1);
            alertMapper.insert(alert);

            ObsAlertNotificationRow notif = new ObsAlertNotificationRow();
            notif.setId(idGenerator.nextId());
            notif.setTenantId(scope.tenantId());
            notif.setWorkspaceId(scope.workspaceId());
            notif.setAlertId(alertId);
            notif.setChannel("inbox");
            notif.setOccurredAtMs(nowMs);
            notifMapper.insert(notif);

            insertAudit(auditMapper, scope, "alert", alertId, 1, "open", anomaly.kind, null, null, "open", nowMs);
        }
    }

    @Transactional
    public Map<String, Object> saveRule(String kind, int expectedVersion, boolean enabled, String minSeverity) {
        requireAdmin();
        if (!VALID_KINDS.contains(kind) || !SEVERITY_RANK.containsKey(minSeverity) || expectedVersion < 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_ALERT_RULE");
        }
        RequestScope scope = RequestScope.current();
        int nextVersion = expectedVersion + 1;
        long nowMs = System.currentTimeMillis();

        try {
            return orm.withSession(session -> {
                ObsAlertRuleMapper ruleMapper = session.getMapper(ObsAlertRuleMapper.class);
                ObsAlertAuditMapper auditMapper = session.getMapper(ObsAlertAuditMapper.class);

                ObsAlertRuleRow current = ruleMapper.selectOne(
                        new LambdaQueryWrapper<ObsAlertRuleRow>()
                                .eq(ObsAlertRuleRow::getTenantId, scope.tenantId())
                                .eq(ObsAlertRuleRow::getWorkspaceId, scope.workspaceId())
                                .eq(ObsAlertRuleRow::getKind, kind));
                long ruleId;
                if (current == null) {
                    if (expectedVersion != 0) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "ALERT_REVISION_CONFLICT");
                    }
                    ruleId = idGenerator.nextId();
                    ObsAlertRuleRow created = new ObsAlertRuleRow();
                    created.setId(ruleId);
                    created.setTenantId(scope.tenantId());
                    created.setWorkspaceId(scope.workspaceId());
                    created.setKind(kind);
                    created.setVersion(nextVersion);
                    created.setIsEnabled(enabled ? 1 : 0);
                    created.setMinSeverity(minSeverity);
                    ruleMapper.insert(created);
                    insertAudit(auditMapper, scope, "rule", ruleId, nextVersion, "rule_saved", kind,
                            minSeverity, enabled ? 1 : 0, null, nowMs);
                } else if (current.getVersion() == expectedVersion) {
                    ruleId = current.getId();
                    int changed = ruleMapper.update(
                            null,
                            new LambdaUpdateWrapper<ObsAlertRuleRow>()
                                    .eq(ObsAlertRuleRow::getTenantId, scope.tenantId())
                                    .eq(ObsAlertRuleRow::getWorkspaceId, scope.workspaceId())
                                    .eq(ObsAlertRuleRow::getId, ruleId)
                                    .eq(ObsAlertRuleRow::getVersion, expectedVersion)
                                    .set(ObsAlertRuleRow::getVersion, nextVersion)
                                    .set(ObsAlertRuleRow::getIsEnabled, enabled ? 1 : 0)
                                    .set(ObsAlertRuleRow::getMinSeverity, minSeverity));
                    if (changed != 1) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "ALERT_REVISION_CONFLICT");
                    }
                    insertAudit(auditMapper, scope, "rule", ruleId, nextVersion, "rule_saved", kind,
                            minSeverity, enabled ? 1 : 0, null, nowMs);
                } else {
                    ruleId = current.getId();
                    ObsAlertAuditRow prior = auditMapper.selectOne(
                            new LambdaQueryWrapper<ObsAlertAuditRow>()
                                    .eq(ObsAlertAuditRow::getTenantId, scope.tenantId())
                                    .eq(ObsAlertAuditRow::getWorkspaceId, scope.workspaceId())
                                    .eq(ObsAlertAuditRow::getEntityType, "rule")
                                    .eq(ObsAlertAuditRow::getTargetId, ruleId)
                                    .eq(ObsAlertAuditRow::getVersion, nextVersion));
                    if (prior == null
                            || !scope.subjectId().equals(prior.getActorId())
                            || !minSeverity.equals(prior.getMinSeverity())
                            || (enabled ? 1 : 0) != (prior.getIsEnabled() == null ? -1 : prior.getIsEnabled())) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "ALERT_REVISION_CONFLICT");
                    }
                }

                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("id", String.valueOf(ruleId));
                resp.put("kind", kind);
                resp.put("version", nextVersion);
                resp.put("enabled", enabled);
                resp.put("min_severity", minSeverity);
                return resp;
            });
        } catch (DataIntegrityViolationException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ALERT_REVISION_CONFLICT");
        }
    }

    public Map<String, Object> listRules() {
        requireAdmin();
        RequestScope scope = RequestScope.current();
        return orm.withSession(session -> {
            List<ObsAlertRuleRow> rows = session.getMapper(ObsAlertRuleMapper.class).selectList(
                    new LambdaQueryWrapper<ObsAlertRuleRow>()
                            .eq(ObsAlertRuleRow::getTenantId, scope.tenantId())
                            .eq(ObsAlertRuleRow::getWorkspaceId, scope.workspaceId())
                            .orderByAsc(ObsAlertRuleRow::getKind));
            List<Map<String, Object>> items = rows.stream().map(r -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", String.valueOf(r.getId()));
                m.put("kind", r.getKind());
                m.put("version", r.getVersion());
                m.put("enabled", r.getIsEnabled() != null && r.getIsEnabled() != 0);
                m.put("min_severity", r.getMinSeverity());
                return m;
            }).toList();
            return Map.of("items", items);
        });
    }

    @Transactional
    public Map<String, Object> changeAlertStatus(long alertId, String nextStatus) {
        requireAdmin();
        if (!"acknowledged".equals(nextStatus) && !"closed".equals(nextStatus)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_ALERT_STATUS");
        }
        RequestScope scope = RequestScope.current();
        int targetVersion = "acknowledged".equals(nextStatus) ? 2 : 3;
        long nowMs = System.currentTimeMillis();

        try {
            return orm.withSession(session -> {
                ObsAlertMapper alertMapper = session.getMapper(ObsAlertMapper.class);
                ObsAlertAuditMapper auditMapper = session.getMapper(ObsAlertAuditMapper.class);

                ObsAlertRow row = alertMapper.selectOne(
                        new LambdaQueryWrapper<ObsAlertRow>()
                                .eq(ObsAlertRow::getTenantId, scope.tenantId())
                                .eq(ObsAlertRow::getWorkspaceId, scope.workspaceId())
                                .eq(ObsAlertRow::getId, alertId));
                if (row == null) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ALERT_NOT_FOUND");
                }
                if (row.getVersion() >= targetVersion) {
                    ObsAlertAuditRow prior = auditMapper.selectOne(
                            new LambdaQueryWrapper<ObsAlertAuditRow>()
                                    .eq(ObsAlertAuditRow::getTenantId, scope.tenantId())
                                    .eq(ObsAlertAuditRow::getWorkspaceId, scope.workspaceId())
                                    .eq(ObsAlertAuditRow::getEntityType, "alert")
                                    .eq(ObsAlertAuditRow::getTargetId, alertId)
                                    .eq(ObsAlertAuditRow::getVersion, targetVersion));
                    if (prior == null || !scope.subjectId().equals(prior.getActorId()) || !nextStatus.equals(prior.getStatus())) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "ALERT_REVISION_CONFLICT");
                    }
                } else if (("open".equals(row.getStatus()) && "acknowledged".equals(nextStatus))
                        || ("acknowledged".equals(row.getStatus()) && "closed".equals(nextStatus))) {
                    int changed = alertMapper.update(
                            null,
                            new LambdaUpdateWrapper<ObsAlertRow>()
                                    .eq(ObsAlertRow::getTenantId, scope.tenantId())
                                    .eq(ObsAlertRow::getWorkspaceId, scope.workspaceId())
                                    .eq(ObsAlertRow::getId, alertId)
                                    .eq(ObsAlertRow::getVersion, row.getVersion())
                                    .eq(ObsAlertRow::getStatus, row.getStatus())
                                    .set(ObsAlertRow::getStatus, nextStatus)
                                    .set(ObsAlertRow::getVersion, targetVersion));
                    if (changed != 1) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "ALERT_REVISION_CONFLICT");
                    }
                    insertAudit(auditMapper, scope, "alert", alertId, targetVersion, nextStatus, row.getKind(),
                            null, null, nextStatus, nowMs);
                } else {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "ALERT_INVALID_TRANSITION");
                }

                Map<String, Object> out = new LinkedHashMap<>();
                out.put("id", String.valueOf(alertId));
                out.put("version", targetVersion);
                out.put("status", nextStatus);
                return out;
            });
        } catch (DataIntegrityViolationException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ALERT_REVISION_CONFLICT");
        }
    }

    public Map<String, Object> listAlerts(int limit, Long beforeId, String status, String kind) {
        requireAdmin();
        RequestScope scope = RequestScope.current();
        int clamped = Math.max(1, Math.min(limit, 200));
        return orm.withSession(session -> {
            LambdaQueryWrapper<ObsAlertRow> q = new LambdaQueryWrapper<ObsAlertRow>()
                    .eq(ObsAlertRow::getTenantId, scope.tenantId())
                    .eq(ObsAlertRow::getWorkspaceId, scope.workspaceId())
                    .orderByDesc(ObsAlertRow::getId);
            if (beforeId != null) q.lt(ObsAlertRow::getId, beforeId);
            if (status != null && !status.isBlank()) q.eq(ObsAlertRow::getStatus, status);
            if (kind != null && !kind.isBlank()) q.eq(ObsAlertRow::getKind, kind);

            List<ObsAlertRow> rows = session.getMapper(ObsAlertMapper.class)
                    .selectPage(new Page<>(1, clamped + 1, false), q).getRecords();
            boolean hasMore = rows.size() > clamped;
            List<ObsAlertRow> page = hasMore ? rows.subList(0, clamped) : rows;
            List<Map<String, Object>> items = page.stream().map(r -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", String.valueOf(r.getId()));
                m.put("rule_id", String.valueOf(r.getRuleId()));
                m.put("rule_version", r.getRuleVersion());
                m.put("anomaly_id", r.getAnomalyId());
                m.put("trace_id", r.getTraceId());
                m.put("kind", r.getKind());
                m.put("severity", r.getSeverity());
                m.put("detected_at_ms", r.getDetectedAtMs());
                m.put("status", r.getStatus());
                m.put("version", r.getVersion());
                return m;
            }).toList();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("items", items);
            resp.put("next_before_id", hasMore ? String.valueOf(page.get(page.size() - 1).getId()) : null);
            return resp;
        });
    }

    public Map<String, Object> listNotifications(int limit, Long beforeId, String status) {
        requireAdmin();
        RequestScope scope = RequestScope.current();
        int clamped = Math.max(1, Math.min(limit, 200));
        boolean filterStatus = status != null && !status.isBlank();
        int fetchSize = filterStatus ? NOTIF_BATCH_SIZE : clamped + 1;
        return orm.withSession(session -> {
            ObsAlertNotificationMapper notifMapper = session.getMapper(ObsAlertNotificationMapper.class);
            ObsAlertMapper alertMapper = session.getMapper(ObsAlertMapper.class);

            List<Map<String, Object>> matched = new ArrayList<>();
            Long cursor = beforeId;
            int scanned = 0;
            final int maxScan = 2000;
            while (matched.size() <= clamped && scanned < maxScan) {
                LambdaQueryWrapper<ObsAlertNotificationRow> q = new LambdaQueryWrapper<ObsAlertNotificationRow>()
                        .eq(ObsAlertNotificationRow::getTenantId, scope.tenantId())
                        .eq(ObsAlertNotificationRow::getWorkspaceId, scope.workspaceId())
                        .orderByDesc(ObsAlertNotificationRow::getId);
                if (cursor != null) q.lt(ObsAlertNotificationRow::getId, cursor);
                List<ObsAlertNotificationRow> batch = notifMapper
                        .selectPage(new Page<>(1, fetchSize, false), q).getRecords();
                if (batch.isEmpty()) break;
                scanned += batch.size();

                List<Long> alertIds = batch.stream().map(ObsAlertNotificationRow::getAlertId).distinct().toList();
                Map<Long, ObsAlertRow> alertsById = new HashMap<>();
                if (!alertIds.isEmpty()) {
                    List<ObsAlertRow> alerts = alertMapper.selectList(
                            new LambdaQueryWrapper<ObsAlertRow>()
                                    .eq(ObsAlertRow::getTenantId, scope.tenantId())
                                    .eq(ObsAlertRow::getWorkspaceId, scope.workspaceId())
                                    .in(ObsAlertRow::getId, alertIds));
                    for (ObsAlertRow a : alerts) {
                        alertsById.put(a.getId(), a);
                    }
                }
                for (ObsAlertNotificationRow n : batch) {
                    ObsAlertRow alert = alertsById.get(n.getAlertId());
                    if (alert == null) continue;
                    if (filterStatus && !status.equals(alert.getStatus())) continue;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", String.valueOf(n.getId()));
                    m.put("alert_id", String.valueOf(n.getAlertId()));
                    m.put("channel", n.getChannel());
                    m.put("occurred_at_ms", n.getOccurredAtMs());
                    m.put("kind", alert.getKind());
                    m.put("severity", alert.getSeverity());
                    m.put("status", alert.getStatus());
                    m.put("trace_id", alert.getTraceId());
                    matched.add(m);
                    if (matched.size() > clamped) break;
                }
                if (batch.size() < fetchSize) break;
                cursor = batch.get(batch.size() - 1).getId();
            }

            boolean hasMore = matched.size() > clamped;
            List<Map<String, Object>> page = hasMore ? matched.subList(0, clamped) : matched;
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("items", page);
            resp.put("next_before_id", hasMore ? page.get(page.size() - 1).get("id") : null);
            return resp;
        });
    }

    public Map<String, Object> listHistory(int limit, Long beforeId, Long alertId, String kind) {
        requireAdmin();
        RequestScope scope = RequestScope.current();
        int clamped = Math.max(1, Math.min(limit, 200));
        return orm.withSession(session -> {
            LambdaQueryWrapper<ObsAlertAuditRow> q = new LambdaQueryWrapper<ObsAlertAuditRow>()
                    .eq(ObsAlertAuditRow::getTenantId, scope.tenantId())
                    .eq(ObsAlertAuditRow::getWorkspaceId, scope.workspaceId())
                    .orderByDesc(ObsAlertAuditRow::getId);
            if (beforeId != null) q.lt(ObsAlertAuditRow::getId, beforeId);
            if (alertId != null) q.eq(ObsAlertAuditRow::getEntityType, "alert").eq(ObsAlertAuditRow::getTargetId, alertId);
            if (kind != null && !kind.isBlank()) q.eq(ObsAlertAuditRow::getKind, kind);

            List<ObsAlertAuditRow> rows = session.getMapper(ObsAlertAuditMapper.class)
                    .selectPage(new Page<>(1, clamped + 1, false), q).getRecords();
            boolean hasMore = rows.size() > clamped;
            List<ObsAlertAuditRow> page = hasMore ? rows.subList(0, clamped) : rows;
            List<Map<String, Object>> items = page.stream().map(r -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", String.valueOf(r.getId()));
                m.put("entity_type", r.getEntityType());
                m.put("target_id", String.valueOf(r.getTargetId()));
                m.put("version", r.getVersion());
                m.put("actor_id", r.getActorId());
                m.put("action", r.getAction());
                m.put("kind", r.getKind());
                m.put("min_severity", r.getMinSeverity());
                m.put("enabled", r.getIsEnabled() == null ? null : r.getIsEnabled() != 0);
                m.put("status", r.getStatus());
                m.put("occurred_at_ms", r.getOccurredAtMs());
                return m;
            }).toList();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("items", items);
            resp.put("next_before_id", hasMore ? String.valueOf(page.get(page.size() - 1).getId()) : null);
            return resp;
        });
    }

    private void insertAudit(
            ObsAlertAuditMapper mapper,
            RequestScope scope,
            String entityType,
            long targetId,
            int version,
            String action,
            String kind,
            String minSeverity,
            Integer isEnabled,
            String status,
            long occurredAtMs) {
        ObsAlertAuditRow audit = new ObsAlertAuditRow();
        audit.setId(idGenerator.nextId());
        audit.setTenantId(scope.tenantId());
        audit.setWorkspaceId(scope.workspaceId());
        audit.setEntityType(entityType);
        audit.setTargetId(targetId);
        audit.setVersion(version);
        audit.setActorId(scope.subjectId());
        audit.setAction(action);
        audit.setKind(kind);
        audit.setMinSeverity(minSeverity);
        audit.setIsEnabled(isEnabled);
        audit.setStatus(status);
        audit.setOccurredAtMs(occurredAtMs);
        mapper.insert(audit);
    }

    private static void requireAdmin() {
        if (!RequestScope.current().hasPermission("admin")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
    }
}
