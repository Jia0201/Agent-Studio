package io.agentstudio.platform.persistence;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.persistence.resource.ResourceProjection;
import io.agentstudio.platform.persistence.resource.ResourceRows.*;

import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Relational indexes for an already-authorized, immutable resource version. The caller owns both
 * the scope check and the transaction containing the parent row.
 */
public final class ResourceDetails {
    private ResourceDetails() {}

    private static final Set<String> SKILLS = Set.of("skill-workspace", "agent-resource");
    private static final Set<String> MCP =
            Set.of("mcp-workspace", "mcp-workspace-publication", "agent-resource");
    private static final Set<String> OPERATIONS =
            Set.of("mcp-workspace-operation", "mcp-workspace-example", "mcp-workspace-candidate");
    private static final Set<String> HOME = Set.of("mobile-home");
    private static final Set<String> EXPERIENCE = Set.of("experience");

    private static final List<Table<?>> TABLES =
            List.of(
                    new Table<>(SkillDetail.class, SkillDetailMapper.class, SKILLS),
                    new Table<>(SkillFile.class, SkillFileMapper.class, SKILLS, "ordinal_no"),
                    new Table<>(McpDetail.class, McpDetailMapper.class, MCP),
                    new Table<>(McpTool.class, McpToolMapper.class, MCP, "ordinal_no"),
                    new Table<>(
                            McpMapping.class,
                            McpMappingMapper.class,
                            MCP,
                            "tool_name",
                            "direction_type",
                            "ordinal_no"),
                    new Table<>(McpOperation.class, McpOperationMapper.class, OPERATIONS),
                    new Table<>(MobileHome.class, MobileHomeMapper.class, HOME),
                    new Table<>(HomeQuestion.class, HomeQuestionMapper.class, HOME, "ordinal_no"),
                    new Table<>(
                            HomePublication.class,
                            HomePublicationMapper.class,
                            Set.of("mobile-publication")),
                    new Table<>(ExperienceApp.class, ExperienceAppMapper.class, EXPERIENCE),
                    new Table<>(
                            ExperienceOrigin.class,
                            ExperienceOriginMapper.class,
                            EXPERIENCE,
                            "ordinal_no"),
                    new Table<>(
                            DesignDocument.class,
                            DesignDocumentMapper.class,
                            Set.of("result-card", "application-template")));

    public static void register(Configuration config) {
        for (var table : TABLES) {
            if (!config.hasMapper(table.mapper)) config.addMapper(table.mapper);
        }
    }

    private record Table<T extends Row>(
            Class<T> type,
            Class<? extends BaseMapper<T>> mapper,
            Set<String> kinds,
            String... order) {
        private static final int BATCH = 64;

        void append(SqlSession session, List<Row> rows, PlatformSchema schema) {
            var records = rows.stream().filter(type::isInstance).map(type::cast).toList();
            if (records.isEmpty()) return;
            var target = session.getMapper(mapper);
            int inserted = 0;
            if (schema == PlatformSchema.LEGACY_SKILL_COLUMN
                    && records.get(0) instanceof SkillDetail skill) {
                inserted = session.getMapper(SkillDetailMapper.class).insertLegacy(skill);
            } else if (target instanceof ChildMapper<?>) {
                @SuppressWarnings("unchecked")
                var child = (ChildMapper<T>) target;
                for (int i = 0; i < records.size(); i += BATCH) {
                    inserted +=
                            child.append(records.subList(i, Math.min(i + BATCH, records.size())));
                }
            } else {
                inserted = target.insert(records.get(0));
            }
            if (inserted != records.size())
                throw new IllegalStateException("RESOURCE_DETAIL_INSERT_FAILED");
        }

        List<T> load(SqlSession session, String versionId) {
            var query = new QueryWrapper<T>().eq("version_id", versionId);
            for (var column : order) query.orderByAsc(column);
            return session.getMapper(mapper).selectList(query);
        }
    }

    public static void write(
            Connection c, PlatformSchema schema, String versionId, String kind, JsonNode body)
            throws Exception {
        var rows = ResourceProjection.extract(kind, body);
        if (rows.isEmpty()) return;
        if (c.getAutoCommit())
            throw new IllegalStateException("RESOURCE_DETAIL_TRANSACTION_REQUIRED");
        for (var row : rows) {
            row.versionId = versionId;
            row.id = StudioIds.next();
        }
        PlatformOrm.with(
                c,
                session -> {
                    for (var table : TABLES) {
                        if (table.kinds.contains(kind)) table.append(session, rows, schema);
                    }
                    return null;
                });
    }

    /** Ordered children are retrieved only for the relevant resource kind. */
    public static List<Row> read(Connection c, String versionId, String kind) throws Exception {
        return PlatformOrm.with(
                c,
                session -> {
                    var rows = new ArrayList<Row>();
                    for (var table : TABLES) {
                        if (table.kinds.contains(kind)) rows.addAll(table.load(session, versionId));
                    }
                    return List.copyOf(rows);
                });
    }

    /**
     * Migration check includes nulls, order, counts and every projected business field. Do not
     * expose contents of the resource in error messages.
     */
    public static void verify(Connection c, String versionId, String kind, JsonNode body)
            throws Exception {
        var expected = ResourceProjection.extract(kind, body);
        var stored = read(c, versionId, kind);
        if (expected.size() != stored.size())
            throw new IllegalStateException("RESOURCE_DETAIL_COUNT");
        for (int i = 0; i < expected.size(); i++) {
            var row = expected.get(i);
            var actual = stored.get(i);
            if (row.getClass() != actual.getClass() || actual.id == null || actual.id <= 0)
                throw new IllegalStateException("RESOURCE_DETAIL_KEY");
            row.versionId = versionId;
            row.id = actual.id;
            for (var field : row.getClass().getFields()) {
                if (!Objects.equals(field.get(row), field.get(actual)))
                    throw new IllegalStateException(
                            "RESOURCE_DETAIL_MISMATCH "
                                    + row.getClass().getSimpleName()
                                    + "."
                                    + field.getName());
            }
        }
    }
}
