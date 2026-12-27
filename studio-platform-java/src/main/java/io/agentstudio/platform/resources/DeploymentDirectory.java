package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformOrm;
import io.agentstudio.platform.validation.DirectoryPageSize;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Owner-scoped model management. Only hydrate immutable bodies from the requested page. */
public final class DeploymentDirectory {
    private static final ContractValidator QUERY =
            new ContractValidator("deployment-directory.v1.schema.json", "query");

    private DeploymentDirectory() {}

    public record Page(List<JsonNode> items, long total, int page, int pageSize) {}

    public static Page list(Jdbc db, WorkspaceScope scope, Map<String, String> query)
            throws Exception {
        var input = JSON.createObjectNode();
        query.forEach((key, value) -> {
            if ((key.equals("page") || key.equals("pageSize")) && value.matches("[1-9][0-9]{0,5}"))
                input.put(key, Integer.parseInt(value));
            else input.put(key, value);
        });
        if (!QUERY.valid(input)) throw fail(400, "INVALID_DEPLOYMENT_LIST_QUERY");
        int page = input.path("page").asInt(1);
        int size = input.path("pageSize").asInt(DirectoryPageSize.DEFAULT);
        String capability = input.path("capability").asText("");
        String search = input.path("search").asText("").strip().toLowerCase(Locale.ROOT);
        return db.read(c -> read(c, scope, page, size, capability, search));
    }

    private static Page read(Connection c, WorkspaceScope scope, int page, int size,
            String capability, String search) throws Exception {
        var args = new ArrayList<Object>();
        long now = System.currentTimeMillis();
        String authority = scope.authority(args, now);
        String from = " FROM (" + authority + """
                ) sc LEFT JOIN studio_user_model_default_view d
                  ON d.tenant_id=sc.tenant_id AND d.space_id=sc.space_id AND d.user_id=sc.user_id
                LEFT JOIN (studio_res_item_view r JOIN studio_res_version_view v
                  ON v.resource_id=r.id AND v.revision=r.revision
                """ + dependency("provider", "p") + dependency("credential", "k") + """
                ) ON r.tenant_id=sc.tenant_id AND r.space_id=sc.space_id
                  AND r.owner_id=sc.user_id AND r.kind='deployment' AND r.deleted=FALSE
                """;
        if (!capability.isEmpty()) {
            // EXISTS keeps multi-operation models unique even when both tts and asr are present.
            from += " AND " + OPERATION + (capability.equals("tts") ? " IN (?, 'asr'))" : "=?)");
            args.add(capability);
        }
        if (!search.isEmpty()) {
            from += " AND (" + SEARCH;
            args.add(search);
            var term = search.replaceAll("[\\s_./:@+-]+", "");
            if (!term.isEmpty()) {
                var matches = TERMS.entrySet().stream()
                        .filter(entry -> entry.getValue().contains(term))
                        .map(Map.Entry::getKey).toList();
                if (!matches.isEmpty()) {
                    from += " OR " + OPERATION + " IN (" + "?,".repeat(matches.size() - 1) + "?))";
                    args.addAll(matches);
                }
            }
            from += ")";
        }
        String sql = """
                SELECT sc.last_seen,r.id,r.owner_id,r.created_at,r.revision,v.id AS version_id,
                  v.body_json,v.created_at AS version_time,pv.body_json AS provider_json,
                  (SELECT value_text FROM studio_value_node
                   WHERE parent_id=kv.body_json AND field_name='enabled') AS credential_enabled,
                  (SELECT value_text FROM studio_value_node
                   WHERE parent_id=kv.body_json AND field_name='revoked') AS credential_revoked,
                  COUNT(r.id) OVER () AS total
                """ + from + " ORDER BY CASE WHEN d.deployment_id=r.id THEN 0 ELSE 1 END,r.created_at,r.id";
        var records = PlatformOrm.page(c, sql, args, (long) (page - 1) * size, size);
        // A page past the end must distinguish a valid empty page from an expired session.
        if (page > 1 && records.isEmpty()) {
            var totals = rows(c, "SELECT sc.last_seen,COUNT(r.id) AS total" + from
                    + " GROUP BY sc.last_seen", args.toArray());
            scope.verify(c, totals, now);
            return new Page(List.of(), number(totals.get(0), "total"), page, size);
        }
        scope.verify(c, records, now);
        var items = new ArrayList<JsonNode>();
        for (var row : records) {
            if (row.get("id") == null) continue;
            var provider = row.get("provider_json") == null ? null : JSON.readTree(text(row, "provider_json"));
            var credential = JSON.createObjectNode()
                    .put("enabled", Boolean.parseBoolean(text(row, "credential_enabled")))
                    .put("revoked", Boolean.parseBoolean(text(row, "credential_revoked")));
            items.add(Resources.enrichDeployment(Resources.listItem("deployment", row), provider, credential));
        }
        return new Page(items, number(records.get(0), "total"), page, size);
    }

    // References belong to the current deployment revision. Missing or retired dependencies
    // leave the model visible for repair but never resolve a different owner's resource.
    private static String dependency(String kind, String alias) {
        return """
                LEFT JOIN studio_res_dependency %1$sref ON %1$sref.version_id=v.id
                  AND %1$sref.relation_code='%2$sId'
                LEFT JOIN studio_res_item_view %1$s ON %1$s.id=%1$sref.target_id
                  AND %1$s.tenant_id=r.tenant_id AND %1$s.space_id=r.space_id
                  AND %1$s.owner_id=r.owner_id AND %1$s.kind='%2$s' AND %1$s.deleted=FALSE
                LEFT JOIN studio_res_version_view %1$sv ON %1$sv.resource_id=%1$s.id
                  AND %1$sv.revision=%1$s.revision
                """.formatted(alias, kind);
    }

    private static final Map<String, String> TERMS = Map.of(
            "chat", "chat text vision 语言 对话 文本 视觉",
            "embedding", "embedding 向量化 嵌入", "rerank", "rerank 重排序 精排",
            "tts", "tts audio speech 语音合成 音频", "asr", "asr audio transcribe 语音识别 音频",
            "image", "image 文生图 图像 图片", "image-edit", "imageedit 图像编辑 图片编辑",
            "video", "video 视频", "decision", "decision jev 结构化决策");

    private static final String OPERATION = """
            EXISTS (SELECT 1 FROM studio_value_node cfg
              JOIN studio_value_node caps ON caps.parent_id=cfg.id AND caps.field_name='capabilities'
              JOIN studio_value_node ops ON ops.parent_id=caps.id AND ops.field_name='operations'
              JOIN studio_value_node op ON op.parent_id=ops.id AND op.value_type='string'
              WHERE cfg.parent_id=v.body_json AND cfg.field_name='config' AND op.value_text""";

    // Use parent links so pre-existing versions are searchable without a field-path backfill.
    // LOCATE treats %, _ and ! literally. Keep address selection aligned with effectiveBaseUrl.
    private static final String SEARCH = """
             EXISTS (SELECT 1 FROM studio_value_node cfg
               JOIN studio_value_node nm ON nm.parent_id=v.body_json AND nm.field_name='name'
               JOIN studio_value_node m ON m.parent_id=cfg.id AND m.field_name='model'
               LEFT JOIN studio_value_node pn ON pn.parent_id=pv.body_json AND pn.field_name='name'
               LEFT JOIN studio_value_node pb ON pb.parent_id=pv.body_json AND pb.field_name='baseUrl'
               LEFT JOIN studio_value_node ep ON ep.parent_id=cfg.id AND ep.field_name='endpointConfig'
               LEFT JOIN studio_value_node chat ON chat.parent_id=ep.id AND chat.field_name='chat'
               LEFT JOIN studio_value_node am ON am.parent_id=chat.id AND am.field_name='addressMode'
               LEFT JOIN studio_value_node ov ON ov.parent_id=chat.id AND ov.field_name='baseUrlOverride'
               LEFT JOIN studio_value_node url ON url.parent_id=chat.id AND url.field_name='requestUrl'
               WHERE cfg.parent_id=v.body_json AND cfg.field_name='config'
                 AND LOCATE(?, LOWER(CONCAT(nm.value_text,' ',m.value_text,' ',COALESCE(pn.value_text,''),' ',
                   CASE WHEN am.value_text='model-base' AND TRIM(ov.value_text)<>'' THEN ov.value_text
            """ + urlCases() + " ELSE COALESCE(pb.value_text,'') END))) > 0)";

    private static String urlCases() {
        var sql = new StringBuilder();
        for (String suffix : Resources.MODEL_URL_SUFFIXES)
            sql.append(" WHEN am.value_text='full-url' AND RIGHT(url.value_text,")
                    .append(suffix.length()).append(")='").append(suffix)
                    .append("' THEN LEFT(url.value_text,CHAR_LENGTH(url.value_text)-")
                    .append(suffix.length()).append(")");
        return sql.toString();
    }
}
