package io.agentstudio.agent.runtime.pi;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** MyBatis-Plus entities and mappers for Pi session tree tables (db/pi-v1.sql). */
final class PiMappers {
    private PiMappers() {}

    @TableName("pi_session")
    static final class PiSessionRow {
        @TableId(type = IdType.INPUT)
        public Long id;
        public String sessionId;
        public String tenantId;
        public String namespaceId;
        public String agentId;
        public String leafId;

        public Long getId() { return id; }
        public String getSessionId() { return sessionId; }
        public String getTenantId() { return tenantId; }
        public String getNamespaceId() { return namespaceId; }
        public String getAgentId() { return agentId; }
        public String getLeafId() { return leafId; }
    }

    @TableName("pi_entry")
    static final class PiEntryRow {
        @TableId(type = IdType.INPUT)
        public Long id;
        public Long sessionKey;
        public String entryId;
        public String parentEntryId;
        public String messageRole;
        public String content;
        public String toolCallId;
        public String toolName;
        public String eventTime;

        public Long getId() { return id; }
        public Long getSessionKey() { return sessionKey; }
    }

    @TableName("pi_tool_call")
    static final class PiToolCallRow {
        @TableId(type = IdType.INPUT)
        public Long id;
        public Long entryKey;
        public Integer positionNo;
        public String toolCallId;
        public String toolName;
    }

    @TableName("pi_tool_argument")
    static final class PiToolArgumentRow {
        @TableId(type = IdType.INPUT)
        public Long id;
        public Long callKey;
        public Long parentKey;
        public Integer positionNo;
        public String fieldName;
        public String fieldType;
        public String fieldValue;
    }

    static final class CutoverStatus {
        public String sourceSha256;
        public long sessionCount;
        public long entryCount;
        public long actualSessions;
        public long actualEntries;
    }

    interface PiCutoverMapper {
        @Select("SELECT source_sha256,session_count,entry_count,"
                + "(SELECT COUNT(*) FROM pi_session) AS actual_sessions,"
                + "(SELECT COUNT(*) FROM pi_entry) AS actual_entries "
                + "FROM pi_cutover WHERE schema_version=1")
        CutoverStatus readStatus();
    }

    interface PiSessionMapper extends BaseMapper<PiSessionRow> {
        @Update("UPDATE pi_session SET leaf_id=#{target} WHERE id=#{id} "
                + "AND (leaf_id=#{previous} OR (leaf_id IS NULL AND #{previous} IS NULL))")
        int compareAndSwapLeaf(
                @Param("id") long id,
                @Param("previous") String previous,
                @Param("target") String target);
    }

    interface PiEntryMapper extends BaseMapper<PiEntryRow> {}

    interface PiToolCallMapper extends BaseMapper<PiToolCallRow> {
        @Select("""
                <script>
                SELECT id,entry_key,position_no,tool_call_id,tool_name
                FROM pi_tool_call
                WHERE entry_key IN
                <foreach collection="entryKeys" item="k" open="(" separator="," close=")">#{k}</foreach>
                ORDER BY entry_key,position_no
                </script>
                """)
        List<PiToolCallRow> findByEntryKeys(@Param("entryKeys") List<Long> entryKeys);
    }

    interface PiToolArgumentMapper extends BaseMapper<PiToolArgumentRow> {
        @Insert("""
                <script>
                INSERT INTO pi_tool_argument
                (id,call_key,parent_key,position_no,field_name,field_type,field_value)
                VALUES
                <foreach collection="rows" item="r" separator=",">
                (#{r.id},#{r.callKey},#{r.parentKey},#{r.positionNo},#{r.fieldName},#{r.fieldType},#{r.fieldValue})
                </foreach>
                </script>
                """)
        int insertBatch(@Param("rows") List<PiToolArgumentRow> rows);

        @Select("""
                <script>
                SELECT id,call_key,parent_key,position_no,field_name,field_type,field_value
                FROM pi_tool_argument
                WHERE call_key IN
                <foreach collection="callKeys" item="k" open="(" separator="," close=")">#{k}</foreach>
                ORDER BY call_key,id
                </script>
                """)
        List<PiToolArgumentRow> findByCallKeys(@Param("callKeys") List<Long> callKeys);
    }
}
