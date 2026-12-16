package io.agentstudio.platform.persistence;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.plugins.pagination.dialects.MySqlDialect;

import org.apache.ibatis.annotations.*;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.*;
import org.apache.ibatis.transaction.managed.ManagedTransactionFactory;

import java.sql.Connection;
import java.util.*;
import java.util.function.Function;

/**
 * MyBatis participates in the transaction already owned by the caller, including offline copies.
 */
public final class PlatformOrm {
    private PlatformOrm() {}

    private static final SqlSessionFactory FACTORY = factory();

    private static SqlSessionFactory factory() {
        var transaction = new ManagedTransactionFactory();
        var props = new Properties();
        props.setProperty("closeConnection", "false");
        transaction.setProperties(props);
        // Only openSession(Connection) is exposed. Never allocate a second connection.
        var config =
                new MybatisConfiguration(
                        new Environment("platform", transaction, new UnpooledDataSource()));
        config.setLogImpl(org.apache.ibatis.logging.nologging.NoLoggingImpl.class);
        com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils.getGlobalConfig(config)
                .setBanner(false);
        config.setMapUnderscoreToCamelCase(true);
        config.setCallSettersOnNulls(true);
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        config.setCacheEnabled(false);
        config.setDefaultStatementTimeout(15);
        var plugins = new MybatisPlusInterceptor();
        var pages = new PaginationInnerInterceptor(DbType.MYSQL);
        pages.setMaxLimit(200L);
        plugins.addInnerInterceptor(pages);
        config.addInterceptor(plugins);
        config.addMapper(DirectoryMapper.class);
        ResourceDetails.register(config);
        return new MybatisSqlSessionFactoryBuilder().build(config);
    }

    public static <T> T with(Connection c, Function<SqlSession, T> operation) {
        try (var session = FACTORY.openSession(Objects.requireNonNull(c))) {
            return operation.apply(session);
        }
    }

    /** The query text comes exclusively from server-side templates. All values remain bound. */
    public interface DirectoryMapper {
        @SelectProvider(type = DirectoryQuery.class, method = "statement")
        List<Map<String, Object>> fetch(Page<?> page, @Param("query") DirectoryQuery query);
    }

    public static final class DirectoryQuery {
        private final String sql;
        private final List<?> values;

        private DirectoryQuery(String sql, List<?> values) {
            this.sql = sql;
            this.values = values;
        }

        public List<?> getValues() {
            return values;
        }

        public static String statement(Map<String, Object> context) {
            var q = (DirectoryQuery) context.get("query");
            var parts = q.sql.split("\\?", -1);
            if (parts.length != q.values.size() + 1 || q.sql.contains(";") || q.sql.contains("${"))
                throw new IllegalStateException("Invalid directory query");
            var b = new StringBuilder(parts[0]);
            for (int i = 1; i < parts.length; i++)
                b.append("#{query.values[").append(i - 1).append("]}").append(parts[i]);
            return b.toString();
        }
    }

    public static List<Map<String, Object>> page(
            Connection c, String sql, List<?> args, long offset, int size) throws Exception {
        if (size < 1 || size > 200 || offset < 0)
            throw new IllegalArgumentException("Invalid page");
        Page<Object> page =
                new Page<>(1, size, false) {
                    @Override
                    public long offset() {
                        return offset;
                    }
                };
        var query = new DirectoryQuery(RelationalValues.predicates(c, sql), args);
        var rows = with(c, s -> s.getMapper(DirectoryMapper.class).fetch(page, query));
        List<Map<String, Object>> normalized = new ArrayList<>();
        for (var record : rows) {
            var row = new LinkedHashMap<String, Object>();
            record.forEach((key, value) -> row.put(key.toLowerCase(Locale.ROOT), value));
            normalized.add(row);
        }
        RelationalValues.hydrate(c, normalized);
        return normalized;
    }

    /** Page resource IDs before expanding immutable fields. MCP verifies the complete body hash. */
    public static List<Map<String, Object>> documentPage(
            Connection c, String sql, List<?> args, long offset, int size) throws Exception {
        if (size < 1 || size > 200 || offset < 0)
            throw new IllegalArgumentException("Invalid page");
        String paged = new MySqlDialect().buildPaginationSql(sql, offset, size).getDialectSql();
        var parameters = new ArrayList<Object>(args);
        if (offset > 0) parameters.add(offset);
        parameters.add(size);
        String query =
                "SELECT p.id AS resource_id,p.last_seen,p.created_at,p.total,p.content_hash,"
                        + "p.body_root,n.id,n.parent_id,n.position_no,n.field_name,n.value_type,n.value_text"
                        + " FROM (" + paged + ") p LEFT JOIN studio_value_node n ON n.root_id=p.body_root"
                        + " ORDER BY p.created_at DESC,p.id,n.position_no";
        var page = new ArrayList<Map<String, Object>>();
        try (var st = Jdbc.statement(c, query, parameters.toArray());
                var rs = st.executeQuery()) {
            boolean more = rs.next();
            while (more) {
                String id = rs.getString("resource_id");
                var row = new LinkedHashMap<String, Object>();
                row.put("id", id);
                row.put("last_seen", rs.getLong("last_seen"));
                row.put("total", rs.getLong("total"));
                page.add(row);
                if (id == null) { // Authorized principal, no matching resources.
                    more = rs.next();
                    continue;
                }
                row.put("created_at", rs.getLong("created_at"));
                row.put("content_hash", rs.getString("content_hash"));
                long root = rs.getLong("body_root");
                var reader = new RelationalValues.Reader();
                do {
                    if (rs.getObject("id") == null)
                        throw new java.sql.SQLException("Missing resource fields");
                    reader.accept(rs, root);
                    more = rs.next();
                } while (more && id.equals(rs.getString("resource_id")));
                row.put("body_json", reader.finish());
            }
        }
        return page;
    }

}
