package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.util.Map;

/** Mutable observation fields owned by one attempt. Never rewrite or delete a value tree. */
record ModelPollProgress(Integer polls, Long started, Long checked, String state) {
    private static final String SELECT_RUN =
            "SELECT r.id,r.tenant_id,r.space_id,r.user_id,r.conversation_id,r.turn_id,r.side,"
                + "r.status,r.attempt_id,r.snapshot_json,r.previous_attempts_json,r.request_json,"
                + "r.output_text,r.result_json,r.usage_json,r.error_code,r.event_seq,r.owner_epoch,"
                + "r.created_at,r.ended_at";
    private static final String COLUMNS =
            "p.poll_count,p.last_poll_at,p.last_checked_at,p.last_poll_state";

    static String select() {
        return SELECT_RUN
                + ","
                + COLUMNS
                + " FROM studio_model_run_view r JOIN studio_model_attempt p ON p.run_id=r.id"
                + " AND p.attempt_id=r.attempt_id AND p.archived_status IS NULL";
    }

    static JsonNode result(Map<String, Object> row) throws Exception {
        var result = ModelConversations.parse(text(row, "result_json"));
        if (result.path("async") instanceof ObjectNode async) {
            if (row.get("poll_count") != null)
                async.put("pollCount", Math.toIntExact(number(row, "poll_count")));
            if (row.get("last_poll_at") != null)
                async.put("lastPollAt", number(row, "last_poll_at"));
            if (row.get("last_checked_at") != null)
                async.put("lastCheckedAt", number(row, "last_checked_at"));
            if (row.get("last_poll_state") != null)
                async.put("lastState", text(row, "last_poll_state"));
        }
        return result;
    }

    private static Long positive(JsonNode object, String key) {
        var value = object.path(key);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0)
            throw fail(409, "INVALID_MODEL_POLL_STATE");
        return value.longValue();
    }

    private static ModelPollProgress read(JsonNode async) {
        Long count = positive(async, "pollCount");
        var state = async.path("lastState");
        if ((count != null && count > Integer.MAX_VALUE)
                || (async.hasNonNull("lastState")
                        && (!state.isTextual() || state.textValue().length() > 32)))
            throw fail(409, "INVALID_MODEL_POLL_STATE");
        return new ModelPollProgress(
                count == null ? null : count.intValue(),
                positive(async, "lastPollAt"),
                positive(async, "lastCheckedAt"),
                state.asText(null));
    }

    private static ModelPollProgress current(Map<String, Object> row) {
        return new ModelPollProgress(
                row.get("poll_count") == null ? null : Math.toIntExact(number(row, "poll_count")),
                row.get("last_poll_at") == null ? null : number(row, "last_poll_at"),
                row.get("last_checked_at") == null ? null : number(row, "last_checked_at"),
                (String) row.get("last_poll_state"));
    }

    /** Caller has locked the actor-scoped run and active attempt and checked the current epoch. */
    static void save(Connection c, Map<String, Object> row, JsonNode async) throws Exception {
        var next = read(async);
        if (next.equals(current(row))) return;
        next.write(c, text(row, "id"), text(row, "attempt_id"), true);
    }

    private void write(Connection c, String run, String attempt, boolean active) throws Exception {
        if (c.getAutoCommit())
            throw new IllegalStateException("Observation requires a transaction");
        if (update(
                        c,
                        "UPDATE studio_model_attempt SET"
                            + " poll_count=?,last_poll_at=?,last_checked_at=?,last_poll_state=?"
                            + " WHERE run_id=? AND attempt_id=?"
                                + (active ? " AND archived_status IS NULL" : ""),
                        polls,
                        started,
                        checked,
                        state,
                        run,
                        attempt)
                != 1) throw fail(409, "MODEL_ATTEMPT_CONFLICT");
    }

    /** Only copied observations are projected. Null is distinct from a measured count of zero. */
    static void backfill(Connection c, String run, String attempt, JsonNode result)
            throws Exception {
        var async = result.path("async");
        if (!async.isObject() || !async.path("jobId").isTextual()) return;
        var progress = read(async);
        if (progress.equals(current(Map.of()))) return;
        progress.write(c, run, attempt, false);
        var stored =
                one(
                        c,
                        "SELECT "
                                + COLUMNS
                                + " FROM studio_model_attempt p WHERE run_id=? AND attempt_id=?",
                        run,
                        attempt);
        if (stored == null || !progress.equals(current(stored)))
            throw new IllegalStateException("Invalid model-attempt observation migration");
    }
}
