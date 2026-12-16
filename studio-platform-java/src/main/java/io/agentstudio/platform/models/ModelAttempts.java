package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Model playground only. The run is the sole writer of current status, including recovery. */
public final class ModelAttempts {
    private ModelAttempts() {}

    private static void binding(
            Connection c,
            String tenant,
            String space,
            String user,
            String run,
            long created,
            JsonNode snapshot)
            throws Exception {
        update(
                c,
                "INSERT INTO studio_model_binding"
                        + " (run_id,tenant_id,space_id,user_id,run_created_at,"
                        + "model_name,operation_code,provider_id,provider_revision,deployment_id,"
                        + "deployment_revision,credential_id,credential_revision) VALUES"
                        + " (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                run,
                tenant,
                space,
                user,
                created,
                snapshot.path("model").asText(null),
                snapshot.path("operation").asText(null),
                snapshot.path("providerId").asText(null),
                snapshot.path("providerVersion").asText(null),
                snapshot.path("deploymentId").asText(null),
                snapshot.path("deploymentVersion").asText(null),
                snapshot.path("credentialId").asText(null),
                snapshot.path("credentialVersion").asText(null));
    }

    static void start(
            Connection c,
            Accounts.Actor actor,
            String run,
            String attempt,
            long created,
            JsonNode snapshot)
            throws Exception {
        binding(c, actor.tenantId(), actor.spaceId(), actor.userId(), run, created, snapshot);
        current(c, run, attempt, 1);
    }

    private static void current(Connection c, String run, String attempt, int ordinal)
            throws Exception {
        update(
                c,
                "INSERT INTO studio_model_attempt (run_id,attempt_id,attempt_no) VALUES (?,?,?)",
                run,
                attempt,
                ordinal);
    }

    /** Caller has already locked the authorized run and checked explicit retry eligibility. */
    static void retry(Connection c, Map<String, Object> row, int ordinal, String next)
            throws Exception {
        String run = text(row, "id");
        if (update(
                        c,
                        "UPDATE studio_model_attempt SET"
                            + " archived_status=?,archived_usage_root_id=?,archived_error_code=?,archived_ended_at=?"
                            + " WHERE run_id=? AND attempt_id=? AND attempt_no=? AND"
                            + " archived_status IS NULL",
                        text(row, "status"),
                        io.agentstudio.platform.persistence.Jdbc.document(c, row.get("usage_json")),
                        row.get("error_code"),
                        row.get("ended_at"),
                        run,
                        text(row, "attempt_id"),
                        ordinal)
                != 1) {
            throw fail(409, "MODEL_ATTEMPT_CONFLICT");
        }
        current(c, run, next, ordinal + 1);
    }

    /** Reuse the caller's migration transaction. Old snapshots do not contain attempt end times. */
    public static void backfill(Connection c) throws Exception {
        long cursor = 0;
        while (true) {
            var page =
                    rows(
                            c,
                            "SELECT"
                                + " id,model_run_id,tenant_id,space_id,user_id,created_at,attempt_id,snapshot_root_id"
                                + " AS snapshot_json,previous_attempts_root_id AS"
                                + " previous_attempts_json,result_root_id AS result_json FROM"
                                + " studio_model_run WHERE id>? ORDER BY id LIMIT 16",
                            cursor);
            if (page.isEmpty()) return;
            for (var row : page) {
                String run = text(row, "model_run_id");
                var snapshot = ModelConversations.parse(text(row, "snapshot_json"));
                boolean asyncJob = ModelAsyncRuns.isSnapshot(snapshot);
                binding(
                        c,
                        text(row, "tenant_id"),
                        text(row, "space_id"),
                        text(row, "user_id"),
                        run,
                        number(row, "created_at"),
                        snapshot);
                var prior = ModelConversations.parse(text(row, "previous_attempts_json"));
                if (!prior.isNull() && !prior.isArray()) throw fail(409, "INVALID_MODEL_ATTEMPTS");
                int ordinal = 1;
                for (var item : prior) {
                    update(
                            c,
                            "INSERT INTO studio_model_attempt (run_id,attempt_id,attempt_no,"
                                    + "archived_status,archived_usage_root_id,archived_error_code)"
                                    + " VALUES (?,?,?,?,?,?)",
                            run,
                            required(item, "id", 64),
                            ordinal++,
                            required(item, "status", 32),
                            io.agentstudio.platform.persistence.Jdbc.document(
                                    c, item.hasNonNull("usage") ? json(item.get("usage")) : null),
                            item.path("error").asText(null));
                    if (asyncJob)
                        ModelPollProgress.backfill(
                                c, run, required(item, "id", 64), item.path("result"));
                }
                current(c, run, text(row, "attempt_id"), ordinal);
                if (asyncJob)
                    ModelPollProgress.backfill(
                            c,
                            run,
                            text(row, "attempt_id"),
                            ModelConversations.parse(text(row, "result_json")));
                cursor = number(row, "id");
            }
        }
    }

    /** Avoid reading prompts, output, media or the history blob in platform usage reports. */
    static ArrayNode records(
            Connection c, Accounts.Actor a, Map<String, String> query, long from, long to)
            throws Exception {
        var args = new ArrayList<Object>(List.of(a.tenantId(), a.spaceId(), a.userId(), from, to));
        String sql =
                "SELECT"
                    + " b.run_id,b.model_name,b.operation_code,b.provider_id,b.credential_id,b.run_created_at,t.attempt_id,CASE"
                    + " WHEN t.attempt_id=r.attempt_id THEN r.run_status ELSE t.archived_status END"
                    + " AS attempt_status,CASE WHEN t.attempt_id=r.attempt_id THEN r.usage_root_id"
                    + " ELSE t.archived_usage_root_id END AS measured_usage FROM"
                    + " studio_model_binding b JOIN studio_model_run r ON r.model_run_id=b.run_id"
                    + " AND r.tenant_id=b.tenant_id AND r.space_id=b.space_id AND"
                    + " r.user_id=b.user_id JOIN studio_model_attempt t ON t.run_id=b.run_id WHERE"
                    + " b.tenant_id=? AND b.space_id=? AND b.user_id=? AND b.run_created_at>=? AND"
                    + " b.run_created_at<=?";
        if (query.containsKey("providerId")) {
            sql += " AND b.provider_id=?";
            args.add(query.get("providerId"));
        }
        if (query.containsKey("deploymentId")) {
            sql += " AND b.deployment_id=?";
            args.add(query.get("deploymentId"));
        }
        sql += " ORDER BY b.run_created_at DESC,b.run_id,t.attempt_no LIMIT 10000";
        var result = ConfigurationStore.JSON.createArrayNode();
        for (var row : rows(c, sql, args.toArray())) {
            var record =
                    result.addObject()
                            .put("id", text(row, "run_id"))
                            .put("attemptId", text(row, "attempt_id"))
                            .put("model", text(row, "model_name"))
                            .put(
                                    "operation",
                                    row.get("operation_code") == null
                                            ? "chat"
                                            : text(row, "operation_code"))
                            .put("providerId", text(row, "provider_id"))
                            .put("credentialId", text(row, "credential_id"))
                            .put("status", text(row, "attempt_status"))
                            .put(
                                    "createdAt",
                                    ModelConversations.date(number(row, "run_created_at")))
                            .putNull("latencyMs");
            record.set("usage", ModelConversations.parse(text(row, "measured_usage")));
        }
        return result;
    }
}
