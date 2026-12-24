package io.agentstudio.eval.persistence;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.config.EvalSettings;
import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.security.EvalAccessGuard;
import io.agentstudio.eval.security.SecretScrubber;

import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.session.SqlSession;

import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import javax.sql.DataSource;

/** Offline evaluation-only copy. DDL and credentials are supplied separately by the operator. */
public final class EvalMigration {
    private static final ObjectMapper JSON =
            new ObjectMapper()
                    .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final String DATABASE = "studio_eval(?:_[a-z0-9_]{1,52})?";
    private static final Pattern URL =
            Pattern.compile(
                    "jdbc:mysql://[A-Za-z0-9.-]+(?::[0-9]{1,5})?/("
                            + DATABASE
                            + ")[?]sslMode=VERIFY_IDENTITY");
    private static final String SUITE = "studio_eval_suite";
    private static final String VERSION = "studio_eval_suite_version";
    private static final String RECEIPT = "studio_eval_idempotency";
    private static final String VALUES = "studio_eval_value_node";
    private static final List<String> ORDER =
            List.of(
                    VERSION,
                    SUITE,
                    RECEIPT,
                    "studio_eval_experiment",
                    "studio_eval_human_review",
                    "studio_eval_skill_suite",
                    "studio_eval_skill_run");
    private static final Set<String> FREE_TEXT =
            Set.of("name", "description", "skill_name", "reviewer", "comment");

    public record Report(long businessRows, long valueRows, String sha256) {}

    private record Key(String tenant, String space, String version) {}

    private record Version(String digest, long root) {}

    private final Map<Key, Version> versions = new HashMap<>();
    private final Collection<String> secrets;
    private final boolean copy;
    private long nodes;

    private final int batchSize;
    private final EvalValues values;

    private EvalMigration(boolean copy, Collection<String> secrets, int batchSize, EvalValues values) {
        this.batchSize = batchSize;
        this.values = values;
        this.copy = copy;
        this.secrets = secrets;
    }

    public static void main(String[] args) {
        try {
            String action = args.length == 0 ? "dry-run" : args[0];
            require(args.length <= 1 && Set.of("dry-run", "copy-frozen").contains(action));
            EvalProperties props = EvalProperties.offline();
            String url = props.dbUrl();
            String user = props.dbUser();
            String password = props.dbPassword();
            String source = props.migrationSource();
            var match = URL.matcher(url);
            require(match.matches() && source.matches(DATABASE) && !match.group(1).equals(source));
            require(
                    user.matches("[A-Za-z0-9_.-]{1,32}")
                            && !Set.of("root", "sa").contains(user.toLowerCase(Locale.ROOT))
                            && !password.isBlank());
            EvalIds.configure(props.snowflakeNode());
            var db = new UnpooledDataSource("com.mysql.cj.jdbc.Driver", url, user, password);
            Report report = migrate(db, source, "copy-frozen".equals(action),
                    props.redactionSecrets(), props.database());
            System.out.println(action + " " + report);
        } catch (Exception invalid) {
            // Driver and parser errors may contain source records or connection details.
            System.err.println(
                    "Evaluation migration stopped. Check frozen source, empty target, schema,"
                        + " integrity and TLS configuration before retrying.");
            System.exit(1);
        }
    }

    static Report migrate(DataSource target, String source, boolean copy, Collection<String> secrets,
            EvalSettings.Database database) throws Exception {
        require(source != null && source.matches(DATABASE));
        EvalSchemaInitializer.verifyTables(target);
        var orm = EvalOrm.standalone(target, database);
        var job = new EvalMigration(copy, secrets, database.migrationBatch(), orm.values());
        return orm.inTransaction(
                session -> {
                    try {
                        var c = session.getConnection();
                        checkDatabases(c, source);
                        for (String table : EvalSchemaInitializer.REQUIRED_TABLES)
                            require(count(c, table) == 0);
                        Report report = job.scan(session, source + ".");
                        if (copy) {
                            require(count(c, VALUES) == report.valueRows());
                            require(report.equals(job.scan(session, "")));
                        }
                        return report;
                    } catch (Exception error) {
                        throw new IllegalStateException(
                                "Evaluation migration validation failed");
                    }
                });
    }

    private static void checkDatabases(Connection c, String source) throws SQLException {
        var metadata = c.getMetaData();
        boolean testing = "H2".equals(metadata.getDatabaseProductName());
        String target = testing ? c.getSchema() : c.getCatalog();
        require(!source.equalsIgnoreCase(target));
        if (testing)
            return; // Only reachable from isolated in-process tests. CLI accepts MySQL only.
        require(
                "MySQL".equals(metadata.getDatabaseProductName())
                        && metadata.getDatabaseMajorVersion() == 8
                        && target.matches(DATABASE));
        for (String db : List.of(source, target)) {
            var tables = new java.util.HashSet<String>();
            try (var stmt =
                    c.prepareStatement(
                            "SELECT TABLE_NAME, ENGINE FROM information_schema.tables WHERE"
                                + " TABLE_SCHEMA=?")) {
                stmt.setString(1, db);
                try (var rows = stmt.executeQuery()) {
                    while (rows.next()) {
                        require("InnoDB".equalsIgnoreCase(rows.getString(2)));
                        tables.add(rows.getString(1));
                    }
                }
            }
            require(
                    tables.equals(
                            Set.copyOf(
                                    db.equals(source)
                                            ? ORDER
                                            : EvalSchemaInitializer.REQUIRED_TABLES)));
        }
    }

    private static long count(Connection c, String table) throws SQLException {
        try (var stmt = c.createStatement();
                var rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
            require(rs.next());
            return rs.getLong(1);
        }
    }

    private static List<String> columns(Connection c, String table) throws SQLException {
        var names = new ArrayList<String>();
        var meta = c.getMetaData();
        boolean h2 = "H2".equals(meta.getDatabaseProductName());
        String catalog = h2 ? null : c.getCatalog();
        String schema = h2 ? c.getSchema() : null;
        String tbl = table;
        int dot = table.indexOf('.');
        if (dot > 0) {
            String qualifier = table.substring(0, dot);
            tbl = table.substring(dot + 1);
            if (h2) {
                schema = qualifier;
            } else {
                catalog = qualifier;
            }
        }
        String lookupCatalog = catalog;
        String lookupSchema = h2 && schema != null ? schema.toLowerCase(Locale.ROOT) : schema;
        String lookupTable = h2 ? tbl.toLowerCase(Locale.ROOT) : tbl;
        try (var cols = meta.getColumns(lookupCatalog, lookupSchema, lookupTable, null)) {
            while (cols.next()) {
                String name = cols.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
                require(name.matches("[a-z][a-z0-9_]*"));
                names.add(name);
            }
        }
        if (names.isEmpty() && h2) {
            try (var cols = meta.getColumns(
                    lookupCatalog,
                    schema == null ? null : schema.toUpperCase(Locale.ROOT),
                    tbl.toUpperCase(Locale.ROOT),
                    null)) {
                while (cols.next()) {
                    String name = cols.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
                    require(name.matches("[a-z][a-z0-9_]*"));
                    names.add(name);
                }
            }
        }
        require(!names.isEmpty());
        return names;
    }

    private Report scan(SqlSession session, String prefix) throws Exception {
        var c = session.getConnection();
        var sum = MessageDigest.getInstance("SHA-256");
        long total = 0;
        boolean legacy = !prefix.isEmpty();
        for (String table : ORDER) {
            String qualified = prefix + table;
            var names = columns(c, table);
            String content =
                    switch (table) {
                        case RECEIPT -> "response";
                        case "studio_eval_human_review" -> null;
                        default -> "body";
                    };
            var expected = new ArrayList<>(names);
            if (content != null && legacy)
                require(Collections.replaceAll(expected, content + "_root_id", content + "_json"));
            require(Set.copyOf(expected).equals(Set.copyOf(columns(c, qualified))));
            String insert =
                    "INSERT INTO "
                            + table
                            + " ("
                            + String.join(",", names)
                            + ") VALUES ("
                            + String.join(",", Collections.nCopies(names.size(), "?"))
                            + ")";
            long last = 0;
            long seen = 0;
            try (var read =
                            c.prepareStatement(
                                    "SELECT "
                                            + String.join(",", expected)
                                            + " FROM "
                                            + qualified
                                            + " WHERE id>? ORDER BY id LIMIT "
                                            + batchSize);
                    var write = copy && legacy ? c.prepareStatement(insert) : null) {
                while (true) {
                    int found = 0;
                    read.setLong(1, last);
                    var pageRows = new ArrayList<Map<String, Object>>();
                    var pageScopes = new ArrayList<EvalScope>();
                    var pageRoots = new ArrayList<Long>();
                    try (ResultSet rows = read.executeQuery()) {
                        while (rows.next()) {
                            require(rows.getLong("id") > last);
                            last = rows.getLong("id");
                            found++;
                            var scope = scope(rows, table);
                            var digestRow = new LinkedHashMap<String, Object>();
                            digestRow.put("table", table);
                            int i = 0;
                            for (String name : names) {
                                Object value;
                                if (content != null && name.equals(content + "_root_id")) {
                                    if (legacy) {
                                        var raw = JSON.readTree(rows.getString(content + "_json"));
                                        require(raw != null && raw.isObject());
                                        ObjectNode body = (ObjectNode) SecretScrubber.scrubJson(raw, secrets);
                                        value = root(session, scope, table, rows, body);
                                        digestRow.put(name, body);
                                    } else {
                                        long rootId = rows.getLong(name);
                                        value = rootId;
                                        digestRow.put(name, null);
                                        pageScopes.add(scope);
                                        pageRoots.add(rootId);
                                    }
                                } else {
                                    value = rows.getObject(name);
                                    if (legacy && value instanceof String text)
                                        value = safeValue(name, text);
                                    digestRow.put(name, value == null ? null : value.toString());
                                }
                                if (write != null) write.setObject(++i, value);
                            }
                            if (legacy || content == null) {
                                sum.update(JSON.writeValueAsBytes(digestRow));
                                sum.update((byte) 10);
                            } else {
                                pageRows.add(digestRow);
                            }
                            if (write != null) write.addBatch();
                        }
                    }
                    if (write != null && found > 0) {
                        for (int updated : write.executeBatch()) {
                            require(updated == 1);
                        }
                    }
                    if (!legacy && content != null && !pageRows.isEmpty()) {
                        Map<EvalScope, List<Integer>> byScope = new LinkedHashMap<>();
                        for (int idx = 0; idx < pageScopes.size(); idx++) {
                            byScope.computeIfAbsent(pageScopes.get(idx), k -> new ArrayList<>()).add(idx);
                        }
                        ObjectNode[] bodies = new ObjectNode[pageRows.size()];
                        for (var entry : byScope.entrySet()) {
                            List<Integer> indices = entry.getValue();
                            List<Long> roots = indices.stream().map(pageRoots::get).toList();
                            List<ObjectNode> loaded = values.readMany(session, entry.getKey(), roots);
                            for (int k = 0; k < indices.size(); k++) {
                                bodies[indices.get(k)] = loaded.get(k);
                            }
                        }
                        for (int idx = 0; idx < pageRows.size(); idx++) {
                            var digestRow = pageRows.get(idx);
                            digestRow.put(content + "_root_id", bodies[idx]);
                            sum.update(JSON.writeValueAsBytes(digestRow));
                            sum.update((byte) 10);
                        }
                    }
                    seen += found;
                    if (found < batchSize) break;
                }
            }
            require(seen == count(c, qualified));
            total += seen;
        }
        return new Report(total, nodes, HexFormat.of().formatHex(sum.digest()));
    }

    private static EvalScope scope(ResultSet row, String table) throws SQLException {
        String tenant = row.getString("tenant_id"), space = row.getString("space_id");
        String user =
                table.equals(VERSION) || table.equals("studio_eval_human_review")
                        ? "system"
                        : row.getString("user_id");
        var scope = new EvalScope(tenant, space, user);
        require(
                scope.tenantId().equals(tenant)
                        && scope.spaceId().equals(space)
                        && scope.userId().equals(user));
        return scope;
    }

    private String safeValue(String name, String value) {
        if (name.equals("request_key")) {
            require(!value.isBlank());
            return EvalAccessGuard.sha256Hex(value.trim());
        }
        if (name.equals("request_digest")) require(value.matches("[0-9a-f]{64}"));
        String cleaned = SecretScrubber.scrubText(value, secrets);
        if (!FREE_TEXT.contains(name)) require(value.equals(cleaned));
        return cleaned;
    }

    private long root(
            SqlSession session, EvalScope scope, String table, ResultSet row, ObjectNode body)
            throws Exception {
        String id = body.path("id").asText("");
        require(!id.isBlank());
        if (!RECEIPT.equals(table)) {
            String column =
                    switch (table) {
                        case "studio_eval_experiment" -> "experiment_id";
                        case "studio_eval_skill_run" -> "run_id";
                        default -> "suite_id";
                    };
            require(id.equals(row.getString(column)));
        }
        if (SUITE.equals(table) || VERSION.equals(table) || "studio_eval_skill_suite".equals(table))
            require(
                    body.path("revision").asInt(0) > 0
                            && body.path("revision").asInt() == row.getInt("revision"));
        if (!(SUITE.equals(table) || VERSION.equals(table) || RECEIPT.equals(table)))
            return store(session, scope, body);
        String version = body.path("version_id").asText("");
        require(!version.isBlank());
        var key = new Key(scope.tenantId(), scope.spaceId(), version);
        var hash = EvalAccessGuard.sha256Hex(JSON.writeValueAsString(body));
        if (RECEIPT.equals(table)) {
            String operation =
                    body.path("revision").asInt() == 1 ? "suite:create" : "suite:update:" + id;
            require(operation.equals(row.getString("scope_key")));
        } else require(version.equals(row.getString("version_id")));
        if (VERSION.equals(table)) {
            long root = store(session, scope, body);
            require(versions.putIfAbsent(key, new Version(hash, root)) == null);
            return root;
        }
        var linked = versions.get(key);
        require(linked != null && linked.digest().equals(hash));
        return linked.root();
    }

    private long store(SqlSession session, EvalScope scope, ObjectNode body) {
        var rows = EvalValues.prepare(body, secrets, null);
        nodes += rows.size();
        return copy ? values.write(session, scope, rows) : 0L;
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalStateException("Evaluation migration precondition failed");
    }
}
