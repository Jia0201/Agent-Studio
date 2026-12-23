package io.agentstudio.platform.persistence.resource;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** Columns are owned by the immutable version, not by the latest resource pointer. */
public final class ResourceRows {
    private ResourceRows() {}

    public abstract static class Row {
        @TableId(type = IdType.INPUT)
        public Long id;

        public String versionId;
    }

    public interface ChildMapper<T extends Row> extends BaseMapper<T> {
        int append(@Param("rows") List<T> rows);
    }

    @TableName(value = "studio_skill_detail", autoResultMap = true)
    public static final class SkillDetail extends Row {
        public String skillId;
        public String skillName;
        public String summaryText;
        public String publishState;
        public Long baseRevision;
        public Long publishedRevision;
        public String contentDigest;
        public String archiveHash;
        public String storageFormat;
        public String packageHash;
        public String entrypoint;
        public String pythonTarget;
        public String policyVersionId;
    }

    public interface SkillDetailMapper extends BaseMapper<SkillDetail> {
        /** Only for the original NOT NULL column. The marker never enters a version snapshot. */
        @Insert(
                """
                INSERT INTO studio_skill_detail
                (id,version_id,skill_id,skill_name,summary_text,skill_type,publish_state,
                 base_revision,published_revision,content_digest,archive_hash,storage_format,
                 package_hash,entrypoint,python_target,policy_version_id)
                VALUES
                (#{id},#{versionId},#{skillId},#{skillName},#{summaryText},'skill',#{publishState},
                 #{baseRevision},#{publishedRevision},#{contentDigest},#{archiveHash},#{storageFormat},
                 #{packageHash},#{entrypoint},#{pythonTarget},#{policyVersionId})
                """)
        int insertLegacy(SkillDetail row);
    }

    @TableName(value = "studio_skill_file", autoResultMap = true)
    public static final class SkillFile extends Row {
        public Integer ordinalNo;
        public String filePath;
        public String contentDigest;
        public Integer fileSize;
        public Boolean isText;
    }

    public interface SkillFileMapper extends ChildMapper<SkillFile> {
        @Override
        @Insert(
                """
                <script>
                INSERT INTO studio_skill_file
                (id,version_id,ordinal_no,file_path,
                 content_digest,file_size,is_text)
                VALUES
                <foreach collection="rows" item="r" separator=",">
                (#{r.id},#{r.versionId},#{r.ordinalNo},
                 #{r.filePath},#{r.contentDigest},#{r.fileSize},
                 #{r.isText})
                </foreach>
                </script>
                """)
        int append(@Param("rows") List<SkillFile> rows);
    }

    @TableName(value = "studio_mcp_detail", autoResultMap = true)
    public static final class McpDetail extends Row {
        public String workspaceId;
        public String configName;
        public String sourceType;
        public String transportType;
        public String serviceUrl;
        public String authType;
        public String credentialId;
        public Long credentialRevision;
        public String configDigest;
        public String catalogDigest;
        public String catalogConfigDigest;
        public Integer enabledCount;
        public String publishState;
        public Long publicationNo;
        public String publishedResourceId;
        public Long publishedRevision;
        public String checkState;
        public String checkDigest;
        public Long checkTimeMs;
    }

    public interface McpDetailMapper extends BaseMapper<McpDetail> {}

    @TableName(value = "studio_mcp_tool", autoResultMap = true)
    public static final class McpTool extends Row {
        public Integer ordinalNo;
        public String toolName;
        public String displayName;
        public String descriptionText;
        public Boolean isEnabled;
        public String httpMethod;
        public String requestUrl;
        public Integer timeoutMs;
        public String authType;
        public String credentialId;
        public Long credentialRevision;
        public Boolean isInputDefined;
        public Boolean isOutputDefined;
    }

    public interface McpToolMapper extends ChildMapper<McpTool> {
        @Override
        @Insert(
                """
                <script>
                INSERT INTO studio_mcp_tool
                (id,version_id,ordinal_no,tool_name,
                 display_name,description_text,is_enabled,http_method,
                 request_url,timeout_ms,auth_type,credential_id,
                 credential_revision,is_input_defined,is_output_defined)
                VALUES
                <foreach collection="rows" item="r" separator=",">
                (#{r.id},#{r.versionId},#{r.ordinalNo},
                 #{r.toolName},#{r.displayName},#{r.descriptionText},
                 #{r.isEnabled},#{r.httpMethod},#{r.requestUrl},
                 #{r.timeoutMs},#{r.authType},#{r.credentialId},
                 #{r.credentialRevision},#{r.isInputDefined},#{r.isOutputDefined})
                </foreach>
                </script>
                """)
        int append(@Param("rows") List<McpTool> rows);
    }

    @TableName(value = "studio_mcp_mapping", autoResultMap = true)
    public static final class McpMapping extends Row {
        public String toolName;
        public String directionType;
        public Integer ordinalNo;
        public String sourcePointer;
        public String targetLocation;
        public String targetName;
    }

    public interface McpMappingMapper extends ChildMapper<McpMapping> {
        @Override
        @Insert(
                """
                <script>
                INSERT INTO studio_mcp_mapping
                (id,version_id,tool_name,direction_type,
                 ordinal_no,source_pointer,target_location,target_name)
                VALUES
                <foreach collection="rows" item="r" separator=",">
                (#{r.id},#{r.versionId},#{r.toolName},
                 #{r.directionType},#{r.ordinalNo},#{r.sourcePointer},
                 #{r.targetLocation},#{r.targetName})
                </foreach>
                </script>
                """)
        int append(@Param("rows") List<McpMapping> rows);
    }

    @TableName(value = "studio_mcp_operation", autoResultMap = true)
    public static final class McpOperation extends Row {
        public String workspaceId;
        public String operationId;
        public String recordKind;
        public String toolName;
        public Long configRevision;
        public String configDigest;
        public String catalogDigest;
        public String operationState;
        public String dispatchState;
        public String errorCode;
        public Long startedMs;
        public Long completedMs;
        public String applyMode;
        public Boolean isApplicable;
    }

    public interface McpOperationMapper extends BaseMapper<McpOperation> {}

    @TableName(value = "studio_mobile_home", autoResultMap = true)
    public static final class MobileHome extends Row {
        public String homeName;
        public String templateKey;
        public String applicationId;
        public String styleCode;
        public String homeTitle;
        public String summaryText;
        public String inputPlaceholder;
        public Boolean isHistoryVisible;
        public Boolean isAttachmentVisible;
        public Boolean isVoiceVisible;
    }

    public interface MobileHomeMapper extends BaseMapper<MobileHome> {}

    @TableName(value = "studio_home_question", autoResultMap = true)
    public static final class HomeQuestion extends Row {
        public Integer ordinalNo;
        public String questionText;
    }

    public interface HomeQuestionMapper extends ChildMapper<HomeQuestion> {
        @Override
        @Insert(
                """
                <script>
                INSERT INTO studio_home_question
                (id,version_id,ordinal_no,question_text)
                VALUES
                <foreach collection="rows" item="r" separator=",">
                (#{r.id},#{r.versionId},#{r.ordinalNo},
                 #{r.questionText})
                </foreach>
                </script>
                """)
        int append(@Param("rows") List<HomeQuestion> rows);
    }

    @TableName(value = "studio_home_publication", autoResultMap = true)
    public static final class HomePublication extends Row {
        public String homeId;
        public String pinnedVersionId;
        public Long pinnedRevision;
    }

    public interface HomePublicationMapper extends BaseMapper<HomePublication> {}

    @TableName(value = "studio_experience_app", autoResultMap = true)
    public static final class ExperienceApp extends Row {
        public String appName;
        public String homeId;
        public String applicationId;
        public Boolean isEnabled;
        public Long publicationNo;
        public String publicId;
        public String accessMode;
        public String publishedHomeId;
        public String homeVersionId;
        public String publishedApplicationId;
        public String applicationVersionId;
        public Long configRevision;
        public String configDigest;
        public String releaseId;
        public String deploymentId;
        public Long publishedMs;
    }

    public interface ExperienceAppMapper extends BaseMapper<ExperienceApp> {}

    @TableName(value = "studio_experience_origin", autoResultMap = true)
    public static final class ExperienceOrigin extends Row {
        public Integer ordinalNo;
        public String originValue;
    }

    public interface ExperienceOriginMapper extends ChildMapper<ExperienceOrigin> {
        @Override
        @Insert(
                """
                <script>
                INSERT INTO studio_experience_origin
                (id,version_id,ordinal_no,origin_value)
                VALUES
                <foreach collection="rows" item="r" separator=",">
                (#{r.id},#{r.versionId},#{r.ordinalNo},
                 #{r.originValue})
                </foreach>
                </script>
                """)
        int append(@Param("rows") List<ExperienceOrigin> rows);
    }

    @TableName(value = "studio_design_document", autoResultMap = true)
    public static final class DesignDocument extends Row {
        public String documentKind;
        public String documentName;
        public String summaryText;
        public String cardId;
        public String cardType;
        public String toneCode;
        public String categoryCode;
        public String templateGoal;
        public String publishedVersionId;
    }

    public interface DesignDocumentMapper extends BaseMapper<DesignDocument> {}
}
