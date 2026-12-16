package io.agentstudio.observability.persistence;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lossless typed tree codec for nested telemetry attributes/events/metadata stored as
 * row_kind='field' rows inside obs_detail_00..obs_detail_99 (compatible with backend schema).
 */
public final class FieldTreeCodec {
    private static final int MAX_DEPTH = 48;
    private static final int MAX_ROWS = 16_384;

    private FieldTreeCodec() {}

    public static List<ObsEntities.ObsDetailRow> flatten(
            String tenantId,
            String workspaceId,
            String traceId,
            long ownerId,
            Map<String, Object> payload,
            SnowflakeIdGenerator idGenerator) {
        List<ObsEntities.ObsDetailRow> rows = new ArrayList<>();
        if (payload == null || payload.isEmpty()) {
            return rows;
        }
        int idx = 0;
        for (Map.Entry<String, Object> entry : payload.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> m && m.isEmpty()) {
                idx++;
                continue;
            }
            if (value instanceof List<?> l && l.isEmpty()) {
                idx++;
                continue;
            }
            visit(tenantId, workspaceId, traceId, ownerId, ownerId, idx++, entry.getKey(), value, 0, rows, idGenerator);
        }
        return rows;
    }

    private static void visit(
            String tenantId,
            String workspaceId,
            String traceId,
            long ownerId,
            long parentId,
            int ordinalNo,
            String fieldName,
            Object value,
            int depth,
            List<ObsEntities.ObsDetailRow> rows,
            SnowflakeIdGenerator idGenerator) {
        if (depth > MAX_DEPTH || rows.size() >= MAX_ROWS) {
            throw new IllegalArgumentException("Excessive observation attribute nesting or size");
        }
        fieldName = TelemetrySecrets.field(fieldName);
        value = TelemetrySecrets.protect(fieldName, value);
        String kind;
        String text = null;
        if (value == null) {
            kind = "null";
        } else if (value instanceof Map<?, ?>) {
            kind = "map";
        } else if (value instanceof List<?>) {
            kind = "list";
        } else if (value instanceof String s) {
            kind = "str";
            text = s;
        } else if (value instanceof Boolean b) {
            kind = "bool";
            text = b ? "True" : "False";
        } else if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            kind = "int";
            text = String.valueOf(((Number) value).longValue());
        } else if (value instanceof Float || value instanceof Double) {
            double d = ((Number) value).doubleValue();
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException("Unsupported observation attribute");
            }
            kind = "float";
            text = Double.toString(d);
        } else if (value instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException("Unsupported observation attribute");
            }
            kind = "float";
            text = Double.toString(d);
        } else {
            kind = "str";
            text = String.valueOf(value);
        }

        long rowId = idGenerator.nextId();
        ObsEntities.ObsDetailRow row = new ObsEntities.ObsDetailRow();
        row.setId(rowId);
        row.setTenantId(tenantId);
        row.setWorkspaceId(workspaceId);
        row.setRowKind("field");
        row.setTraceId(traceId == null ? "" : traceId);
        row.setOwnerId(ownerId);
        row.setParentId(parentId);
        row.setOrdinalNo(ordinalNo);
        row.setFieldName(fieldName);
        row.setFieldType(kind);
        row.setFieldValue(text);
        rows.add(row);

        if (value instanceof Map<?, ?> map) {
            int i = 0;
            for (Map.Entry<?, ?> child : map.entrySet()) {
                visit(tenantId, workspaceId, traceId, ownerId, rowId, i++, String.valueOf(child.getKey()),
                        child.getValue(), depth + 1, rows, idGenerator);
            }
        } else if (value instanceof List<?> list) {
            int i = 0;
            for (Object child : list) {
                visit(tenantId, workspaceId, traceId, ownerId, rowId, i++, null,
                        child, depth + 1, rows, idGenerator);
            }
        }
    }

    public static Map<Long, Map<String, Object>> rebuild(List<ObsEntities.ObsDetailRow> rows) {
        Map<Long, Map<String, Object>> result = new HashMap<>();
        if (rows == null || rows.isEmpty()) {
            return result;
        }
        Map<Long, List<ObsEntities.ObsDetailRow>> byParent = new HashMap<>();
        List<Long> owners = new ArrayList<>();
        var scope = rows.get(0);
        var identities = new java.util.HashSet<Long>();
        for (ObsEntities.ObsDetailRow row : rows) {
            if (!java.util.Objects.equals(scope.getTenantId(), row.getTenantId())
                    || !java.util.Objects.equals(scope.getWorkspaceId(), row.getWorkspaceId())
                    || row.getId() == null || !identities.add(row.getId()))
                throw new IllegalArgumentException("Mixed or duplicate observation fields");
            if (row.getParentId() != null) {
                byParent.computeIfAbsent(row.getParentId(), k -> new ArrayList<>()).add(row);
            }
            if (row.getOwnerId() != null && !result.containsKey(row.getOwnerId())) {
                result.put(row.getOwnerId(), new LinkedHashMap<>());
                owners.add(row.getOwnerId());
            }
        }
        for (List<ObsEntities.ObsDetailRow> children : byParent.values()) {
            children.sort(Comparator.comparingInt(r -> r.getOrdinalNo() == null ? 0 : r.getOrdinalNo()));
        }
        for (Long owner : owners) {
            if (identities.contains(owner)) throw new IllegalArgumentException("Invalid field owner");
            Map<String, Object> rootMap = new LinkedHashMap<>();
            for (ObsEntities.ObsDetailRow child : byParent.getOrDefault(owner, List.of())) {
                if (child.getFieldName() != null) {
                    rootMap.put(TelemetrySecrets.field(child.getFieldName()), decodeNode(child, byParent, owner, 0));
                }
            }
            result.put(owner, rootMap);
        }
        return result;
    }

    private static Object decodeNode(
            ObsEntities.ObsDetailRow row,
            Map<Long, List<ObsEntities.ObsDetailRow>> byParent, long owner, int depth) {
        if (depth > MAX_DEPTH || !java.util.Objects.equals(row.getOwnerId(), owner))
            throw new IllegalArgumentException("Invalid observation field hierarchy");
        Object value = decodeValue(row, byParent, owner, depth);
        return TelemetrySecrets.protect(row.getFieldName(), value);
    }

    private static Object decodeValue(ObsEntities.ObsDetailRow row,
            Map<Long, List<ObsEntities.ObsDetailRow>> byParent, long owner, int depth) {
        String type = row.getFieldType();
        String text = row.getFieldValue();
        if ("map".equals(type)) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (ObsEntities.ObsDetailRow child : byParent.getOrDefault(row.getId(), List.of())) {
                if (child.getFieldName() != null) {
                    map.put(TelemetrySecrets.field(child.getFieldName()), decodeNode(child, byParent, owner, depth + 1));
                }
            }
            return map;
        }
        if ("list".equals(type)) {
            List<Object> list = new ArrayList<>();
            for (ObsEntities.ObsDetailRow child : byParent.getOrDefault(row.getId(), List.of())) {
                list.add(decodeNode(child, byParent, owner, depth + 1));
            }
            return list;
        }
        if ("null".equals(type)) {
            return null;
        }
        if ("bool".equals(type)) {
            return "True".equalsIgnoreCase(text) || "1".equals(text);
        }
        if ("int".equals(type)) {
            return text == null ? 0L : Long.parseLong(text);
        }
        if ("float".equals(type)) {
            return text == null ? 0.0 : Double.parseDouble(text);
        }
        return text == null ? "" : text;
    }
}
