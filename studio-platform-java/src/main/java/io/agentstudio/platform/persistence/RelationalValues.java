package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.core.*;

import java.io.*;
import java.sql.*;
import java.util.*;

/**
 * Open-ended model parameters and immutable protocol contents. Each value has an explicit type,
 * parent, sibling order and immutable root. Requests only hydrate roots selected by scoped SQL.
 */
public final class RelationalValues {
    private RelationalValues() {}

    private static final Set<String> PATHS =
            Set.of(
                    "applicationId",
                    "batchId",
                    "category",
                    "configuration.sourceType",
                    "configurationDigest",
                    "description",
                    "draft.name",
                    "experienceId",
                    "homeId",
                    "index",
                    "keyId",
                    "name",
                    "publication.configurationDigest",
                    "publication.version",
                    "publishedVersionId",
                    "sessionId",
                    "skillId",
                    "type",
                    "version",
                    "workspaceId",
                    "supportedOperations");
    private static final Set<String> ALIASES = Set.of("run_ids", "measured_usage", "publication");

    public static String predicates(Connection c, String sql) {
        if (!sql.contains("JSON_")) return sql;
        sql =
                sql.replace("JSON_VALUE(r.definition_json,'$.name')", "r.agent_name")
                        .replace(
                                "JSON_CONTAINS(v.body_json,?,'$.supportedOperations')=1",
                                "EXISTS(SELECT 1 FROM studio_value_node op WHERE"
                                    + " op.root_id=v.body_json AND"
                                    + " op.field_path='supportedOperations' AND"
                                    + " op.value_type='string' AND op.value_text=JSON_UNQUOTE(?))");
        for (String alias : List.of("v", "dv", "pv")) {
            for (String path : PATHS) {
                String key = "JSON_VALUE(" + alias + ".body_json,'$." + path + "')";
                if (sql.contains(key))
                    sql =
                            sql.replace(
                                    key,
                                    "(SELECT sv.value_text FROM studio_value_node sv WHERE"
                                        + " sv.root_id="
                                            + alias
                                            + ".body_json AND sv.field_path='"
                                            + path
                                            + "')");
            }
        }
        if (sql.contains("JSON_VALUE(") || sql.contains("JSON_CONTAINS("))
            throw new IllegalStateException("Unmapped version filter");
        return sql;
    }

    public static Object store(Connection c, Object raw) throws SQLException {
        if (raw == null) return raw;
        try (var batch = new Batch(c)) {
            long root = batch.add((String) raw);
            batch.flush();
            return root;
        }
    }

    /** Each document owns its root and positions. Flush before writing references to the roots. */
    static final class Batch implements AutoCloseable {
        private final PreparedStatement statement;
        private int pending;

        Batch(Connection c) throws SQLException {
            if (c.getAutoCommit()) throw new SQLException("Value write requires transaction");
            statement = c.prepareStatement(
                    "INSERT INTO studio_value_node"
                        + " (id,root_id,parent_id,position_no,field_name,field_path,value_type,value_text)"
                        + " VALUES (?,?,?,?,?,?,?,?)");
        }

        long add(String original) throws SQLException {
            long root = StudioIds.next();
            try (var parser = JSON.getFactory().createParser(original)) {
                parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
                var writer = new Writer(this, root);
                if (parser.nextToken() == null) throw new SQLException("Missing value");
                writer.save(parser, 0, null, "");
                if (parser.nextToken() != null) throw new SQLException("Multiple roots");
                if (!original.equals(writer.toText()))
                    throw new SQLException("Noncanonical version: refusing lossy conversion");
                return root;
            } catch (IOException e) {
                throw new SQLException("Invalid version content");
            }
        }

        void flush() throws SQLException {
            if (pending != 0) {
                statement.executeBatch();
                pending = 0;
            }
        }

        @Override
        public void close() throws SQLException {
            statement.close();
        }
    }

    private static final class Writer {
        final Batch batch;
        final long root;
        int position;
        final StringWriter encoded = new StringWriter();
        final JsonGenerator output;

        Writer(Batch batch, long root) throws IOException {
            this.batch = batch;
            this.root = root;
            output = JSON.getFactory().createGenerator(encoded);
        }

        void save(JsonParser p, long parent, String key, String path)
                throws SQLException, IOException {
            long id = parent == 0 ? root : StudioIds.next();
            String type =
                    switch (p.currentToken()) {
                        case START_OBJECT -> "object";
                        case START_ARRAY -> "array";
                        case VALUE_STRING -> "string";
                        case VALUE_TRUE, VALUE_FALSE -> "boolean";
                        case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> "number";
                        case VALUE_NULL -> "null";
                        default -> throw new SQLException("Unexpected value");
                    };
            String value =
                    p.currentToken().isStructStart() || p.currentToken() == JsonToken.VALUE_NULL
                            ? null
                            : p.getText();
            var statement = batch.statement;
            statement.setLong(1, id);
            statement.setLong(2, root);
            statement.setLong(3, parent);
            statement.setInt(4, position++);
            statement.setString(5, key);
            statement.setString(6, PATHS.contains(path) ? path : null);
            statement.setString(7, type);
            statement.setString(8, value);
            statement.addBatch();
            if (++batch.pending == 128) batch.flush();
            if (key != null) output.writeFieldName(key);
            emit(output, type, value);
            if (type.equals("object")) {
                while (p.nextToken() != JsonToken.END_OBJECT) {
                    String name = p.currentName();
                    String dotted =
                            name.contains(".") ? "-" : path.isEmpty() ? name : path + "." + name;
                    p.nextToken();
                    save(p, id, name, dotted.length() < 80 ? dotted : "-");
                }
                output.writeEndObject();
            } else if (type.equals("array")) {
                while (p.nextToken() != JsonToken.END_ARRAY)
                    save(p, id, null, path.equals("supportedOperations") ? path : "-");
                output.writeEndArray();
            }
        }

        String toText() throws IOException {
            output.close();
            return encoded.toString();
        }
    }

    private static void emit(JsonGenerator out, String type, String value) throws IOException {
        switch (type) {
            case "object" -> out.writeStartObject();
            case "array" -> out.writeStartArray();
            case "string" -> out.writeString(value);
            case "number" -> out.writeNumber(value);
            case "boolean" -> out.writeBoolean(Boolean.parseBoolean(value));
            case "null" -> out.writeNull();
            default -> throw new IOException("Unknown field type");
        }
    }

    private record Container(long id, boolean object) {}

    static final class Reader {
        final StringWriter text = new StringWriter();
        final JsonGenerator out = JSON.getFactory().createGenerator(text);
        final Deque<Container> parents = new ArrayDeque<>();
        int position;

        Reader() throws IOException {}

        void end() throws IOException {
            if (parents.pop().object) out.writeEndObject();
            else out.writeEndArray();
        }

        void accept(ResultSet rs, long root) throws SQLException, IOException {
            long id = rs.getLong("id"), parent = rs.getLong("parent_id");
            if (rs.getInt("position_no") != position++
                    || (parent == 0) != (position == 1)
                    || (parent == 0 && id != root)) throw new SQLException("Broken value order");
            if (parent != 0) {
                while (!parents.isEmpty() && parents.peek().id != parent) end();
                if (parents.isEmpty()) throw new SQLException("Missing parent");
            }
            String key = rs.getString("field_name"), type = rs.getString("value_type");
            if (key != null) out.writeFieldName(key);
            emit(out, type, rs.getString("value_text"));
            if (type.equals("object") || type.equals("array"))
                parents.push(new Container(id, type.equals("object")));
        }

        String finish() throws IOException {
            while (!parents.isEmpty()) end();
            out.close();
            return text.toString();
        }
    }

    public static Map<Long, String> load(Connection c, Collection<Long> ids) throws SQLException {
        return load(c, ids, false);
    }

    private static Map<Long, String> load(Connection c, Collection<Long> ids, boolean locking)
            throws SQLException {
        // With MySQL REPEATABLE READ the row returned by a locking read may have been
        // committed after this transaction's snapshot. Its immutable fields need a current read
        // too.
        String suffix =
                locking
                        ? ("MySQL".equals(c.getMetaData().getDatabaseProductName())
                                ? " FOR SHARE"
                                : " FOR UPDATE")
                        : "";
        Map<Long, String> result = new HashMap<>();
        List<Long> keys = List.copyOf(ids);
        for (int start = 0; start < keys.size(); start += 128) {
            var batch = keys.subList(start, Math.min(start + 128, keys.size()));
            var sql =
                    "SELECT id,root_id,parent_id,position_no,field_name,value_type,value_text FROM"
                        + " studio_value_node WHERE root_id IN ("
                            + String.join(",", Collections.nCopies(batch.size(), "?"))
                            + ") ORDER BY root_id,position_no"
                            + suffix;
            try (var st = Jdbc.statement(c, sql, batch.toArray());
                    var rs = st.executeQuery()) {
                long root = 0;
                Reader reader = null;
                while (rs.next()) {
                    long next = rs.getLong("root_id");
                    if (next != root) {
                        if (reader != null) result.put(root, reader.finish());
                        root = next;
                        reader = new Reader();
                    }
                    reader.accept(rs, root);
                }
                if (reader != null) result.put(root, reader.finish());
            } catch (IOException e) {
                throw new SQLException("Invalid stored value");
            }
        }
        if (result.size() != keys.size()) throw new SQLException("Missing version fields");
        return result;
    }

    public static String read(Connection c, Object value) throws SQLException {
        if (value == null) return null;
        if (value instanceof Number n) return load(c, List.of(n.longValue())).get(n.longValue());
        return value.toString();
    }

    private static boolean ref(String name, Object value) {
        return value instanceof Number && (name.endsWith("_json") || ALIASES.contains(name));
    }

    static void hydrate(Connection c, List<Map<String, Object>> rows) throws SQLException {
        hydrate(c, rows, false);
    }

    static void hydrate(Connection c, List<Map<String, Object>> rows, boolean locking)
            throws SQLException {
        var keys = new TreeSet<Long>();
        for (var row : rows)
            row.forEach(
                    (k, v) -> {
                        if (ref(k, v)) keys.add(((Number) v).longValue());
                    });
        if (keys.isEmpty()) return;
        var values = load(c, keys, locking);
        for (var row : rows)
            row.replaceAll((k, v) -> ref(k, v) ? values.get(((Number) v).longValue()) : v);
    }
}
