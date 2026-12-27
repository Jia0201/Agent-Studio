package io.agentstudio.agent.runtime.gateway.storage;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.util.List;

/** MyBatis-Plus entities and mappers for runtime gateway tables (db/runtime/schema.sql). */
final class RuntimeMappers {
    private RuntimeMappers() {}

    @TableName("runtime_session")
    static final class SessionRow {
        @TableId(type = IdType.INPUT)
        public Long id;
        public String sessionId;
        public String chatId;
        public byte[] ownerHash;
        public byte[] bindingCipher;
        public Long checkpointSeq;
        public Long lastSeq;
        public String activeRunId;
        public Integer isClosed;
    }

    @TableName("runtime_run")
    static final class RunRow {
        @TableId(type = IdType.INPUT)
        public Long id;
        public Long sessionKey;
        public String runId;
        public String terminalType;
        public Long terminalSeq;
    }

    @TableName("runtime_event")
    static final class EventRow {
        @TableId(type = IdType.INPUT)
        public Long id;
        public Long sessionKey;
        public Long eventSeq;
        public String eventId;
        public String runId;
        public String eventType;
        public byte[] eventCipher;
    }

    @TableName("runtime_message")
    static final class MessageRow {
        @TableId(type = IdType.INPUT)
        public Long id;
        public Long sessionKey;
        public Long eventSeq;
        public String messageType;
    }

    @TableName("runtime_checkpoint")
    static final class CheckpointRow {
        @TableId(type = IdType.INPUT)
        public Long id;
        public Long sessionKey;
        public Long checkpointSeq;
        public byte[] checkpointCipher;
    }

    @TableName("runtime_compaction_policy")
    static final class CompactionPolicyRow {
        @TableId(type = IdType.INPUT)
        public Long id;
        public byte[] workspaceHash;
        public Integer enabled;
        public Long revision;
    }

    @TableName("runtime_compaction_record")
    static final class CompactionRecordRow {
        @TableId(type = IdType.INPUT)
        public Long id;
        public byte[] workspaceHash;
        public Long sessionKey;
        public String runId;
        public String engineKind;
    }

    static final class CompactionRecordView {
        public String id;
        public String engineKind;
        public String sessionId;
        public String runId;
        public String terminalType;
        public BigDecimal started;
        public BigDecimal finished;
    }

    interface SessionMapper extends BaseMapper<SessionRow> {
        @Select("SELECT id,session_id,chat_id,owner_hash,binding_cipher,active_run_id,is_closed,checkpoint_seq "
                + "FROM runtime_session WHERE session_id=#{sessionId} AND owner_hash=#{ownerHash} FOR UPDATE")
        SessionRow lockForRebind(@Param("sessionId") String sessionId, @Param("ownerHash") byte[] ownerHash);

        @Select("SELECT id,session_id,chat_id,owner_hash,binding_cipher,last_seq FROM runtime_session "
                + "WHERE (session_id=#{id} OR chat_id=#{id}) AND owner_hash=#{ownerHash}")
        List<SessionRow> findBySessionOrChat(@Param("id") String id, @Param("ownerHash") byte[] ownerHash);

        @Select("SELECT id FROM runtime_session WHERE session_id=#{sessionId} AND owner_hash=#{ownerHash}")
        Long findIdByOwner(@Param("sessionId") String sessionId, @Param("ownerHash") byte[] ownerHash);

        @Select("SELECT id,is_closed,active_run_id FROM runtime_session "
                + "WHERE session_id=#{sessionId} AND owner_hash=#{ownerHash} FOR UPDATE")
        SessionRow lockForClose(@Param("sessionId") String sessionId, @Param("ownerHash") byte[] ownerHash);

        @Select("SELECT s.id,s.session_id,s.chat_id,s.owner_hash,s.last_seq FROM runtime_session s"
                + " JOIN runtime_run r ON r.session_key=s.id AND r.run_id=s.active_run_id"
                + " WHERE s.session_id=#{sessionId} AND s.active_run_id=#{runId} AND s.is_closed=0"
                + " AND r.terminal_type IS NULL"
                + " AND (TIMESTAMPADD(SECOND,#{seconds},r.update_time)<=CURRENT_TIMESTAMP(3))=#{expired} FOR UPDATE")
        SessionRow lockActiveRun(@Param("sessionId") String sessionId, @Param("runId") String runId,
                @Param("seconds") int seconds, @Param("expired") boolean expired);

        @Select("SELECT s.id FROM runtime_session s JOIN runtime_run r "
                + "ON r.session_key=s.id AND r.run_id=s.active_run_id "
                + "WHERE s.session_id=#{sessionId} AND s.owner_hash=#{ownerHash} "
                + "AND s.active_run_id=#{runId} AND r.terminal_seq IS NULL")
        Long findUnresolvedRun(
                @Param("sessionId") String sessionId,
                @Param("ownerHash") byte[] ownerHash,
                @Param("runId") String runId);

        @Update("UPDATE runtime_session SET binding_cipher=#{bindingCipher} WHERE id=#{id}")
        int updateBinding(@Param("id") long id, @Param("bindingCipher") byte[] bindingCipher);

        @Update("UPDATE runtime_session SET active_run_id=#{runId},last_seq=#{lastSeq} WHERE id=#{id}")
        int reserveRun(@Param("id") long id, @Param("runId") String runId, @Param("lastSeq") long lastSeq);

        @Update("UPDATE runtime_session SET is_closed=1 WHERE id=#{id}")
        int markClosed(@Param("id") long id);

        @Update("UPDATE runtime_session SET last_seq=#{lastSeq} WHERE id=#{id}")
        int advanceSeq(@Param("id") long id, @Param("lastSeq") long lastSeq);

        @Update("UPDATE runtime_session SET last_seq=#{lastSeq},active_run_id=NULL WHERE id=#{id}")
        int releaseRun(@Param("id") long id, @Param("lastSeq") long lastSeq);

        @Update("UPDATE runtime_session SET last_seq=#{lastSeq},active_run_id=NULL,"
                + "checkpoint_seq=#{checkpointSeq} WHERE id=#{id}")
        int releaseRunWithCheckpoint(
                @Param("id") long id,
                @Param("lastSeq") long lastSeq,
                @Param("checkpointSeq") long checkpointSeq);
    }

    interface RunMapper extends BaseMapper<RunRow> {
        String LIVE_HEARTBEAT = " WHERE r.session_key=(SELECT id FROM runtime_session"
                + " WHERE session_id=#{sessionId} AND active_run_id=#{runId} AND is_closed=0)"
                + " AND r.run_id=#{runId} AND r.terminal_type IS NULL"
                + " AND TIMESTAMPADD(SECOND,#{seconds},r.update_time)>CURRENT_TIMESTAMP(3)";

        @Update("UPDATE runtime_run r SET update_time=CURRENT_TIMESTAMP(3)" + LIVE_HEARTBEAT)
        int heartbeat(@Param("sessionId") String sessionId, @Param("runId") String runId,
                @Param("seconds") int seconds);

        @Select("SELECT COUNT(*) FROM runtime_run r" + LIVE_HEARTBEAT)
        int heartbeatLive(@Param("sessionId") String sessionId, @Param("runId") String runId,
                @Param("seconds") int seconds);

        @Update("UPDATE runtime_run SET terminal_type=#{terminalType},terminal_seq=#{terminalSeq} "
                + "WHERE session_key=#{sessionKey} AND run_id=#{runId} AND terminal_seq IS NULL")
        int markTerminal(
                @Param("sessionKey") long sessionKey,
                @Param("runId") String runId,
                @Param("terminalType") String terminalType,
                @Param("terminalSeq") long terminalSeq);
    }

    interface EventMapper extends BaseMapper<EventRow> {
        @Insert("""
                <script>
                INSERT INTO runtime_event(id,session_key,event_seq,event_id,run_id,event_type,event_cipher)
                VALUES
                <foreach collection="rows" item="r" separator=",">
                (#{r.id},#{r.sessionKey},#{r.eventSeq},#{r.eventId},#{r.runId},#{r.eventType},#{r.eventCipher})
                </foreach>
                </script>
                """)
        int insertBatch(@Param("rows") List<EventRow> rows);
    }

    interface MessageMapper extends BaseMapper<MessageRow> {}

    interface CheckpointMapper extends BaseMapper<CheckpointRow> {
        @Update("UPDATE runtime_checkpoint SET checkpoint_cipher=#{cipher} "
                + "WHERE session_key=#{sessionKey} AND checkpoint_seq=#{seq}")
        int replaceCipher(
                @Param("sessionKey") long sessionKey,
                @Param("seq") long seq,
                @Param("cipher") byte[] cipher);

        @Update("UPDATE runtime_checkpoint SET checkpoint_seq=#{seq},checkpoint_cipher=#{cipher} "
                + "WHERE session_key=#{sessionKey} AND checkpoint_seq<#{seq}")
        int advanceCheckpoint(
                @Param("sessionKey") long sessionKey,
                @Param("seq") long seq,
                @Param("cipher") byte[] cipher);
    }

    interface CompactionPolicyMapper extends BaseMapper<CompactionPolicyRow> {
        @Select("SELECT enabled,revision FROM runtime_compaction_policy WHERE workspace_hash=#{workspaceHash}")
        CompactionPolicyRow findByWorkspace(@Param("workspaceHash") byte[] workspaceHash);

        @Update("UPDATE runtime_compaction_policy SET enabled=#{enabled},revision=revision+1 "
                + "WHERE workspace_hash=#{workspaceHash} AND revision=#{revision}")
        int compareAndSwap(
                @Param("workspaceHash") byte[] workspaceHash,
                @Param("enabled") int enabled,
                @Param("revision") long revision);
    }

    interface CompactionRecordMapper extends BaseMapper<CompactionRecordRow> {
        @Select("SELECT h.id,h.engine_kind,s.session_id,h.run_id,r.terminal_type,"
                + "UNIX_TIMESTAMP(h.create_time) AS started,UNIX_TIMESTAMP(r.update_time) AS finished "
                + "FROM runtime_compaction_record h "
                + "JOIN runtime_session s ON s.id=h.session_key "
                + "JOIN runtime_run r ON r.session_key=h.session_key AND r.run_id=h.run_id "
                + "WHERE h.workspace_hash=#{workspaceHash} "
                + "ORDER BY h.create_time DESC,h.id DESC LIMIT 50")
        List<CompactionRecordView> findRecent(@Param("workspaceHash") byte[] workspaceHash);
    }
}
