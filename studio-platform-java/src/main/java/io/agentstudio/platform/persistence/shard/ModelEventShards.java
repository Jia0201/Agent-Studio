package io.agentstudio.platform.persistence.shard;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.*;

/** V1 topology is immutable. Changing it requires a new offline migration, never a live flag. */
public final class ModelEventShards {
    private ModelEventShards() {}

    record Event(
            String run, long sequence, String attempt, String type, long time, ObjectNode body) {}

    private static String catalog(String target, int group) {
        if (target == null || !target.matches("[a-z][a-z0-9_]{0,58}"))
            throw new IllegalArgumentException("Invalid model_event catalog");
        return target + "_evt" + group;
    }

    private static String address(String target, int slot) {
        return catalog(target, slot / 4) + ".studio_model_event_" + slot % 4;
    }

    public static String table(String target, String runId) {
        if (runId == null || runId.isBlank() || runId.length() > 64)
            throw fail(400, "INVALID_MODEL_RUN_ID");
        try {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            return address(target, hash.digest(runId.getBytes(StandardCharsets.UTF_8))[0] & 7);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Print only. Provisioning credentials and execution stay outside application startup. */
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Target catalog name required");
        System.out.print(ddl(args[0]));
    }

    public static String ddl(String target) throws Exception {
        String template;
        try (var in = ModelEventShards.class.getResourceAsStream("/db/platform/shard-model-event.sql")) {
            template =
                    new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
        }
        var out = new StringBuilder();
        for (int slot = 0; slot < 8; slot++) {
            if (slot % 4 == 0)
                out.append("CREATE DATABASE ")
                        .append(catalog(target, slot / 4))
                        .append(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;\n");
            var name = address(target, slot);
            out.append(
                    template.replace("{event_table}", name)
                            .replace("{field_table}", name + "_field"));
        }
        return out.toString();
    }

    /** One metadata lookup, never fan-out over the event data during startup or stream reads. */
    public static void check(Connection c) throws Exception {
        String target = c.getCatalog();
        var expected = new HashSet<String>();
        for (int slot = 0; slot < 8; slot++) {
            expected.add(address(target, slot));
            expected.add(address(target, slot) + "_field");
        }
        for (var row :
                rows(
                        c,
                        "SELECT table_schema,table_name,engine,table_comment FROM"
                            + " information_schema.tables WHERE table_schema IN (?,?)",
                        catalog(target, 0),
                        catalog(target, 1))) {
            String name = text(row, "table_schema") + "." + text(row, "table_name");
            if (!expected.remove(name)
                    || !"InnoDB".equals(text(row, "engine"))
                    || !text(row, "table_comment").endsWith(" SHA256-V1"))
                throw new IllegalStateException("Unexpected model_event shard topology");
        }
        if (!expected.isEmpty())
            throw new IllegalStateException("Incomplete model_event shard topology");
    }

    /** The caller just inserted the run and its first attempt in this transaction. */
    public static void initialQueued(Connection c, String run, String attempt) throws Exception {
        if (c.getAutoCommit()) throw new IllegalStateException("model_event requires transaction");
        // Claim only a fresh cursor. A retry, obsolete attempt or duplicate cannot advance it.
        if (update(c, "UPDATE studio_model_run_view SET event_seq=1 WHERE id=? AND attempt_id=?"
                + " AND event_seq=0 AND EXISTS (SELECT 1 FROM studio_model_attempt"
                + " WHERE run_id=? AND attempt_id=? AND archived_status IS NULL)",
                run, attempt, run, attempt) != 1)
            throw fail(409, "MODEL_ATTEMPT_CONFLICT");
        EventFields.write(c, table(c.getCatalog(), run),
                new Event(run, 1, attempt, "queued", System.currentTimeMillis(),
                        ConfigurationStore.JSON.createObjectNode()));
    }

    /** The main run cursor and its event share a single connection and InnoDB transaction. */
    public static void append(Connection c, String run, String attempt, String type, JsonNode body)
            throws Exception {
        if (c.getAutoCommit()) throw new IllegalStateException("model_event requires transaction");
        if (!(body instanceof ObjectNode object)) throw fail(500, "INVALID_MODEL_EVENT");
        var row =
                one(
                        c,
                        "SELECT r.event_seq FROM studio_model_run_view r JOIN studio_model_attempt a"
                            + " ON r.id=a.run_id AND r.attempt_id=a.attempt_id WHERE r.id=? AND"
                            + " r.attempt_id=? AND a.archived_status IS NULL FOR UPDATE",
                        run,
                        attempt);
        if (row == null) throw fail(409, "MODEL_ATTEMPT_CONFLICT");
        long seq = Math.addExact(number(row, "event_seq"), 1);
        if (update(
                        c,
                        "UPDATE studio_model_run_view SET event_seq=? WHERE id=? AND attempt_id=?",
                        seq,
                        run,
                        attempt)
                != 1) throw fail(409, "MODEL_ATTEMPT_CONFLICT");
        EventFields.write(
                c,
                table(c.getCatalog(), run),
                new Event(run, seq, attempt, type, System.currentTimeMillis(), object));
    }

    public static List<JsonNode> events(Connection c, Accounts.Actor actor, String run, long after)
            throws Exception {
        var row =
                one(
                        c,
                        "SELECT event_seq FROM studio_model_run_view"
                                + " WHERE id=? AND tenant_id=? AND space_id=? AND user_id=?",
                        run,
                        actor.tenantId(),
                        actor.spaceId(),
                        actor.userId());
        if (row == null) throw fail(404, "MODEL_RUN_NOT_FOUND");
        if (after < 0) throw fail(400, "INVALID_EVENT_CURSOR");
        long head = number(row, "event_seq");
        if (head <= after) return List.of();
        long end = after + Math.min(500, head - after);
        var result = new ArrayList<JsonNode>();
        for (var e : read(c, run, after, end)) {
            var envelope =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("id", e.sequence())
                            .put("runId", run)
                            .put("attemptId", e.attempt())
                            .put("type", e.type());
            envelope.set("data", e.body());
            result.add(envelope);
        }
        return result;
    }

    /** Narrow primary range, then one batched secondary lookup only for extended fields. */
    static List<Event> read(Connection c, String run, long after, long end) throws Exception {
        String table = table(c.getCatalog(), run);
        var page =
                rows(
                        c,
                        "SELECT"
                            + " id,sequence_id,attempt_id,event_type,occurred_at,event_status,output_text,"
                            + "output_offset,reason_code,provider_job_id,is_explicit_retry,is_cancellation_confirmed,field_count"
                            + " FROM "
                                + table
                                + " WHERE run_id=? AND sequence_id>? AND sequence_id<=?"
                                + " ORDER BY sequence_id LIMIT 500",
                        run,
                        after,
                        end);
        if (page.size() != end - after)
            throw new IllegalStateException("Incomplete model_event_cursor");
        var ids =
                page.stream()
                        .filter(r -> number(r, "field_count") > 0)
                        .map(r -> number(r, "id"))
                        .toList();
        var fields = new HashMap<Long, List<Map<String, Object>>>();
        if (!ids.isEmpty()) {
            String keys = String.join(",", Collections.nCopies(ids.size(), "?"));
            for (var field :
                    rows(
                            c,
                            "SELECT event_id,node_no,parent_no,field_name,field_type,text_value,"
                                    + "numeric_literal,is_true FROM "
                                    + table
                                    + "_field WHERE event_id IN ("
                                    + keys
                                    + ")"
                                    + " ORDER BY event_id,node_no",
                            ids.toArray()))
                fields.computeIfAbsent(number(field, "event_id"), k -> new ArrayList<>())
                        .add(field);
        }
        var result = new ArrayList<Event>();
        for (var header : page) {
            long seq = number(header, "sequence_id");
            if (seq != ++after) throw new IllegalStateException("Invalid model_event_cursor");
            var body =
                    EventFields.read(header, fields.getOrDefault(number(header, "id"), List.of()));
            result.add(
                    new Event(
                            run,
                            seq,
                            text(header, "attempt_id"),
                            text(header, "event_type"),
                            number(header, "occurred_at"),
                            body));
        }
        return result;
    }
}
