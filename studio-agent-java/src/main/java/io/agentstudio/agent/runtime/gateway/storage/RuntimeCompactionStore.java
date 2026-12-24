package io.agentstudio.agent.runtime.gateway.storage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.CompactionPolicyMapper;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.CompactionPolicyRow;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.CompactionRecordMapper;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.CompactionRecordRow;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;

/** MyBatis-Plus persistence for workspace context-compaction policy and audit records. */
final class RuntimeCompactionStore {
    private static final String SUCCESS = "session.run_finished";
    private final RuntimeOrm orm;
    private final JournalIds ids;

    RuntimeCompactionStore(RuntimeOrm orm, JournalIds ids) {
        this.orm = orm;
        this.ids = ids;
    }

    RuntimeJournal.CompactionSwitch readSwitch(byte[] workspaceHash) throws Exception {
        try {
            var policy = orm.mapper(CompactionPolicyMapper.class).findByWorkspace(workspaceHash);
            return new RuntimeJournal.CompactionSwitch(policy == null || policy.enabled == null || policy.enabled != 0, true);
        } catch (DataAccessException e) {
            if (isTableMissing(e)) return new RuntimeJournal.CompactionSwitch(true, false);
            throw e;
        }
    }

    JsonNode updatePolicy(byte[] workspaceHash, boolean enabled, long revision) throws Exception {
        var mapper = orm.mapper(CompactionPolicyMapper.class);
        if (revision == 0) {
            var row = new CompactionPolicyRow();
            row.id = ids.next();
            row.workspaceHash = workspaceHash;
            row.enabled = enabled ? 1 : 0;
            row.revision = 1L;
            try {
                if (mapper.insert(row) != 1) throw new SQLException();
            } catch (DuplicateKeyException duplicate) {
                throw new RuntimeJournal.Rejected("HOOK_REVISION_CONFLICT");
            } catch (DataAccessException e) {
                if (isDuplicateKey(e)) throw new RuntimeJournal.Rejected("HOOK_REVISION_CONFLICT");
                throw e;
            }
        } else {
            if (mapper.compareAndSwap(workspaceHash, enabled ? 1 : 0, revision) != 1) {
                throw new RuntimeJournal.Rejected("HOOK_REVISION_CONFLICT");
            }
        }
        return snapshot(workspaceHash);
    }

    JsonNode snapshot(byte[] workspaceHash) throws Exception {
        var result = JsonNodeFactory.instance.objectNode().put("enabled", true).put("revision", 0);
        var policy = orm.mapper(CompactionPolicyMapper.class).findByWorkspace(workspaceHash);
        if (policy != null) {
            result.put("enabled", policy.enabled != null && policy.enabled != 0)
                    .put("revision", policy.revision == null ? 0L : policy.revision);
        }
        var records = result.putArray("records");
        for (var item : orm.mapper(CompactionRecordMapper.class).findRecent(workspaceHash)) {
            String terminal = item.terminalType;
            String status = terminal == null ? "running" : switch (terminal) {
                case SUCCESS -> "succeeded";
                case "session.run_failed" -> "failed";
                case "session.run_cancelled" -> "cancelled";
                default -> throw new SQLException();
            };
            var row = records.addObject()
                    .put("id", item.id)
                    .put("runtime", item.engineKind)
                    .put("sessionId", item.sessionId)
                    .put("runId", item.runId)
                    .put("status", status)
                    .put("triggeredAt", utcTime(item.started));
            if (terminal == null) row.putNull("finishedAt");
            else row.put("finishedAt", utcTime(item.finished));
        }
        return result;
    }

    void recordCompaction(byte[] workspaceHash, long sessionKey, String runId, RuntimeKind runtime)
            throws SQLException {
        var row = new CompactionRecordRow();
        row.id = ids.next();
        row.workspaceHash = workspaceHash;
        row.sessionKey = sessionKey;
        row.runId = runId;
        row.engineKind = runtime.id();
        if (orm.mapper(CompactionRecordMapper.class).insert(row) != 1) throw new SQLException();
    }

    private static String utcTime(BigDecimal seconds) {
        return Instant.ofEpochMilli(seconds.movePointRight(3).longValueExact()).toString();
    }

    private static boolean isTableMissing(Throwable error) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sql
                    && ("42S02".equals(sql.getSQLState()) || "42S04".equals(sql.getSQLState()))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDuplicateKey(Throwable error) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sql
                    && (sql.getErrorCode() == 1062 || "23505".equals(sql.getSQLState()))) {
                return true;
            }
        }
        return false;
    }
}
