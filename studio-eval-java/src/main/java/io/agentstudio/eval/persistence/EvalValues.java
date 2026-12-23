package io.agentstudio.eval.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.config.EvalSettings;
import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.persistence.mapper.EvalValueMapper.Row;
import io.agentstudio.eval.persistence.mapper.EvalValueMapper;
import io.agentstudio.eval.security.SecretScrubber;

import org.apache.ibatis.session.SqlSession;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;

/** Converts scrubbed transport nodes to typed, ordered rows inside the caller's transaction. */
final class EvalValues {
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final int MAX_DEPTH = 128;
    private final int insertBatch;
    private final int readBatch;

    EvalValues(EvalSettings.Database database) {
        insertBatch = database.insertBatch();
        readBatch = database.readBatch();
    }

    long save(
            SqlSession session,
            EvalScope scope,
            ObjectNode body,
            Collection<String> runtimeSecrets,
            Long previousRootId) {
        return write(session, scope, prepare(body, runtimeSecrets, previousRootId));
    }

    static List<Row> prepare(
            ObjectNode body, Collection<String> runtimeSecrets, Long previousRootId) {
        var rows = new ArrayList<Row>();
        long root = EvalIds.next();
        append(rows, body, runtimeSecrets, root, 0L, null, 0, previousRootId);
        return rows;
    }

    long write(SqlSession session, EvalScope scope, List<Row> rows) {
        var mapper = session.getMapper(EvalValueMapper.class);
        for (int offset = 0; offset < rows.size(); offset += insertBatch) {
            var batch = rows.subList(offset, Math.min(offset + insertBatch, rows.size()));
            if (mapper.append(scope, batch) != batch.size())
                throw new IllegalStateException("Incomplete evaluation write");
        }
        return rows.get(0).rootId();
    }

    private static void append(
            List<Row> rows,
            JsonNode node,
            Collection<String> secrets,
            long root,
            long parent,
            String key,
            int depth,
            Long previousRootId) {
        if (depth > MAX_DEPTH)
            throw new EvalApiException(400, "Evaluation structure exceeds maximum depth");
        if (key != null && !key.equals(SecretScrubber.scrubText(key, secrets)))
            throw new EvalApiException(400, "Sensitive field name in evaluation data");
        long id = depth == 0 ? root : EvalIds.next();
        Long integer = null;
        String text = null;
        String type = node.getNodeType().name();
        if (node.isBoolean()) integer = node.booleanValue() ? 1L : 0L;
        else if (node.isTextual()) text = node.textValue();
        else if (node.isNumber()) {
            type = node.numberType().name();
            if (node.isInt() || node.isLong()) integer = node.longValue();
            else {
                if ((node.isDouble() || node.isFloat()) && !Double.isFinite(node.doubleValue()))
                    throw new EvalApiException(400, "Invalid evaluation number");
                // Preserve arbitrarily large integers and exact decimal scale without SQL rounding.
                text = node.asText();
            }
        } else if (!node.isContainerNode() && !node.isNull())
            throw new EvalApiException(400, "Unsupported evaluation value");
        rows.add(
                new Row(
                        id,
                        root,
                        parent,
                        rows.size(),
                        key,
                        type,
                        node.size(),
                        integer,
                        text,
                        previousRootId));
        if (node.isObject())
            node.fields()
                    .forEachRemaining(
                            e ->
                                    append(
                                            rows,
                                            e.getValue(),
                                            secrets,
                                            root,
                                            id,
                                            e.getKey(),
                                            depth + 1,
                                            null));
        if (node.isArray())
            for (var child : node) append(rows, child, secrets, root, id, null, depth + 1, null);
    }

    ObjectNode read(SqlSession session, EvalScope scope, long root) {
        return readMany(session, scope, List.of(root)).get(0);
    }

    List<ObjectNode> readMany(SqlSession session, EvalScope scope, List<Long> roots) {
        var mapper = session.getMapper(EvalValueMapper.class);
        var result = new ArrayList<ObjectNode>(roots.size());
        for (int offset = 0; offset < roots.size(); offset += readBatch) {
            var batch = roots.subList(offset, Math.min(offset + readBatch, roots.size()));
            Map<Long, List<Row>> fields = new HashMap<>();
            for (var row : mapper.find(scope, batch))
                fields.computeIfAbsent(row.rootId(), x -> new ArrayList<>()).add(row);
            for (long root : batch) {
                var values = fields.get(root);
                if (values == null) throw invalid();
                var rows = values.listIterator();
                var head = rows.next();
                if (head.id() != root
                        || head.parentId() != 0L
                        || head.fieldName() != null
                        || !"OBJECT".equals(head.valueType())) throw invalid();
                result.add((ObjectNode) decode(head, rows, 0));
                if (rows.hasNext()) throw invalid();
            }
        }
        return result;
    }

    private static JsonNode decode(Row row, ListIterator<Row> cursor, int depth) {
        if (depth > MAX_DEPTH
                || cursor.previousIndex() != row.positionNo()
                || row.childCount() < 0
                || (depth > 0 && row.previousRootId() != null)) throw invalid();
        Long n = row.integerValue();
        String text = row.textValue();
        String type = row.valueType();
        boolean numberColumn =
                switch (type) {
                    case "BOOLEAN", "LONG", "INT" -> true;
                    default -> false;
                };
        boolean textColumn =
                switch (type) {
                    case "STRING", "FLOAT", "DOUBLE", "BIG_INTEGER", "BIG_DECIMAL" -> true;
                    default -> false;
                };
        if (numberColumn != (n != null) || textColumn != (text != null)) throw invalid();
        JsonNode node =
                switch (type) {
                    case "OBJECT" -> NODES.objectNode();
                    case "ARRAY" -> NODES.arrayNode();
                    case "NULL" -> NODES.nullNode();
                    case "BOOLEAN" -> {
                        if (n != 0 && n != 1) throw invalid();
                        yield NODES.booleanNode(n == 1);
                    }
                    case "STRING" -> NODES.textNode(text);
                    case "INT" -> NODES.numberNode(Math.toIntExact(n));
                    case "LONG" -> NODES.numberNode(n.longValue());
                    case "BIG_INTEGER" -> NODES.numberNode(new BigInteger(text));
                    case "BIG_DECIMAL" -> NODES.numberNode(new BigDecimal(text));
                    case "FLOAT" -> NODES.numberNode(Float.parseFloat(text));
                    case "DOUBLE" -> NODES.numberNode(Double.parseDouble(text));
                    default -> throw invalid();
                };
        for (int i = 0; i < row.childCount(); i++) {
            if (!cursor.hasNext()) throw invalid();
            var child = cursor.next();
            if (child.parentId() != row.id()) throw invalid();
            if (node instanceof ObjectNode obj
                    && child.fieldName() != null
                    && !obj.has(child.fieldName()))
                obj.set(child.fieldName(), decode(child, cursor, depth + 1));
            else if (node instanceof ArrayNode array && child.fieldName() == null)
                array.add(decode(child, cursor, depth + 1));
            else throw invalid();
        }
        return node;
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Missing or inconsistent evaluation value rows");
    }
}
