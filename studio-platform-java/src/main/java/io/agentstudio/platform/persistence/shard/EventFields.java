package io.agentstudio.platform.persistence.shard;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.StudioIds;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Hot fields live directly on the event. Other properties are ordered, typed, queryable nodes. */
final class EventFields {
    private static final JsonNodeFactory FACTORY = JsonNodeFactory.instance;

    private record Field(int parent, String name, JsonNode value) {}

    private final List<Field> fields = new ArrayList<>();

    static void write(Connection c, String table, ModelEventShards.Event event) throws Exception {
        long id = StudioIds.next();
        var body = event.body().deepCopy();
        String status = takeText(body, "status", 64);
        String output = takeText(body, "text", Integer.MAX_VALUE);
        String reason = takeText(body, "reason", 160);
        String job = takeText(body, "providerJobId", 512);
        Boolean retry = takeBoolean(body, "explicitRetry");
        Boolean cancelled = takeBoolean(body, "providerCancellationConfirmed");
        var offset = body.path("offset");
        Long start = null;
        if (offset.isIntegralNumber() && offset.canConvertToLong() && offset.asLong() >= 0)
            start = body.remove("offset").longValue();
        var extra = new EventFields();
        extra.children(0, body);
        try (var insert =
                statement(
                        c,
                        "INSERT INTO "
                                + table
                                + " (id,run_id,sequence_id,attempt_id,event_type,occurred_at,event_status,output_text,"
                                + "output_offset,reason_code,provider_job_id,is_explicit_retry,is_cancellation_confirmed,field_count)"
                                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        id,
                        event.run(),
                        event.sequence(),
                        event.attempt(),
                        event.type(),
                        event.time(),
                        status,
                        output,
                        start,
                        reason,
                        job,
                        retry,
                        cancelled,
                        extra.fields.size())) {
            if (insert.executeUpdate() != 1) throw invalid();
        }
        if (!extra.fields.isEmpty()) extra.writeChildren(c, table, id);
    }

    private static String takeText(ObjectNode body, String key, int max) {
        var value = body.path(key);
        return value.isTextual() && value.textValue().length() <= max
                ? body.remove(key).textValue()
                : null;
    }

    private static Boolean takeBoolean(ObjectNode body, String key) {
        return body.path(key).isBoolean() ? body.remove(key).booleanValue() : null;
    }

    private void children(int parent, JsonNode value) {
        if (value.isObject())
            value.fields().forEachRemaining(entry -> add(parent, entry.getKey(), entry.getValue()));
        else if (value.isArray()) value.forEach(element -> add(parent, null, element));
    }

    private void add(int parent, String key, JsonNode value) {
        fields.add(new Field(parent, key, value));
        children(fields.size(), value);
    }

    private void writeChildren(Connection c, String table, long eventId) throws Exception {
        try (var ps =
                statement(
                        c,
                        "INSERT INTO "
                                + table
                                + "_field"
                                + " (id,event_id,node_no,parent_no,field_name,field_type,text_value,numeric_literal,is_true)"
                                + " VALUES (?,?,?,?,?,?,?,?,?)")) {
            int index = 0;
            for (var field : fields) {
                var value = field.value();
                String kind =
                        switch (value.getNodeType()) {
                            case NUMBER -> value.isIntegralNumber() ? "integer" : "decimal";
                            case ARRAY -> "array";
                            case OBJECT -> "object";
                            case STRING -> "text";
                            case BOOLEAN -> "boolean";
                            case NULL -> "null";
                            default -> throw invalid();
                        };
                ps.setLong(1, StudioIds.next());
                ps.setLong(2, eventId);
                ps.setInt(3, ++index);
                ps.setInt(4, field.parent());
                ps.setString(5, field.name());
                ps.setString(6, kind);
                ps.setString(7, value.textValue());
                ps.setString(8, value.isNumber() ? value.asText() : null);
                ps.setObject(9, value.isBoolean() ? value.booleanValue() : null);
                ps.addBatch();
                if (index % 128 == 0) ps.executeBatch();
            }
            if (index % 128 != 0) ps.executeBatch();
        }
    }

    static ObjectNode read(Map<String, Object> event, List<Map<String, Object>> fields) {
        var body = FACTORY.objectNode();
        copy(event, body, "event_status", "status");
        copy(event, body, "output_text", "text");
        copy(event, body, "reason_code", "reason");
        copy(event, body, "provider_job_id", "providerJobId");
        if (event.get("output_offset") != null)
            body.set("offset", integer(new BigInteger(text(event, "output_offset"))));
        if (event.get("is_explicit_retry") != null)
            body.put("explicitRetry", yes(event, "is_explicit_retry"));
        if (event.get("is_cancellation_confirmed") != null)
            body.put("providerCancellationConfirmed", yes(event, "is_cancellation_confirmed"));
        if (number(event, "field_count") != fields.size()) throw invalid();
        if (fields.isEmpty()) return body;
        var nodes = new ArrayList<JsonNode>(fields.size() + 1);
        nodes.add(body);
        for (var field : fields) {
            long parent = number(field, "parent_no");
            if (number(field, "node_no") != nodes.size() || parent < 0 || parent >= nodes.size())
                throw invalid();
            String name = (String) field.get("field_name");
            var owner = nodes.get((int) parent);
            JsonNode value =
                    switch (text(field, "field_type")) {
                        case "array" -> FACTORY.arrayNode();
                        case "object" -> FACTORY.objectNode();
                        case "null" -> FACTORY.nullNode();
                        case "boolean" -> {
                            if (field.get("is_true") == null) throw invalid();
                            yield FACTORY.booleanNode(yes(field, "is_true"));
                        }
                        case "integer" -> integer(new BigInteger(text(field, "numeric_literal")));
                        case "decimal" ->
                                FACTORY.numberNode(new BigDecimal(text(field, "numeric_literal")));
                        case "text" -> {
                            if (field.get("text_value") == null) throw invalid();
                            yield FACTORY.textNode(text(field, "text_value"));
                        }
                        default -> throw invalid();
                    };
            if (owner instanceof ArrayNode array && name == null) array.add(value);
            else if (owner instanceof ObjectNode object && name != null && !object.has(name))
                object.set(name, value);
            else throw invalid();
            nodes.add(value);
        }
        return body;
    }

    private static JsonNode integer(BigInteger n) {
        if (n.bitLength() < 32) return FACTORY.numberNode(n.intValue());
        if (n.bitLength() < 64) return FACTORY.numberNode(n.longValue());
        return FACTORY.numberNode(n);
    }

    private static void copy(
            Map<String, Object> event, ObjectNode body, String column, String key) {
        if (event.get(column) != null) body.put(key, text(event, column));
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Invalid model_event field");
    }
}
