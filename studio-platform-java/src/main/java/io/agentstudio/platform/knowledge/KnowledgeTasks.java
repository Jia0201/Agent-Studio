package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.identity.WorkspaceScope;
import java.util.List;

/** One live job per document. Rank waiting jobs before narrowing to a library or page.
 * A task's steps are the immutable progress revisions belonging to that generation only. */
final class KnowledgeTasks {
    private static final String JOBS = """
            WITH jobs AS (
              SELECT d.id AS doc_id, b.id AS base_id, n.value_text AS file_name, iv.created_at AS changed_at,
                     CAST(COALESCE(t.value_text,iv.created_at) AS DECIMAL(20,0)) AS started_at,
                     CAST(COALESCE(q.value_text,t.value_text,iv.created_at) AS DECIMAL(20,0)) AS queued_at,
                     ix.revision AS task_revision, gen.value_text AS generation,
                     CASE WHEN st.value_text IN ('pending','processing') AND
                          (iv.created_at<=? OR COALESCE(pi.value_text,'')<>?
                           OR (?<>'' AND wi.value_text IS NOT NULL AND wi.value_text<>?)) THEN 'paused'
                          ELSE st.value_text END AS job_status, stage.value_text AS job_stage,
                     CAST(COALESCE(pc.value_text,0) AS DECIMAL(20,0)) AS pct
                FROM studio_res_item_view d
                JOIN studio_res_version_view v ON v.resource_id=d.id AND v.revision=d.revision
                JOIN studio_res_dependency dep ON dep.version_id=v.id AND dep.relation_code='baseId'
                JOIN studio_res_item_view b ON b.id=dep.target_id AND b.kind IN ('knowledge-base','knowledge-workspace')
                  AND b.tenant_id=d.tenant_id AND b.space_id=d.space_id AND b.deleted=FALSE
                JOIN studio_res_item_view ix ON ix.id=CONCAT('kbi-',d.id) AND ix.kind='knowledge-index'
                  AND ix.tenant_id=d.tenant_id AND ix.space_id=d.space_id AND ix.deleted=FALSE
                JOIN studio_res_version_view iv ON iv.resource_id=ix.id AND iv.revision=ix.revision
                JOIN studio_value_node n ON n.parent_id=v.body_json AND n.field_name='name'
                JOIN studio_value_node st ON st.parent_id=iv.body_json AND st.field_name='status'
                LEFT JOIN studio_value_node pi ON pi.parent_id=iv.body_json AND pi.field_name='platformId'
                LEFT JOIN studio_value_node wi ON wi.parent_id=iv.body_json AND wi.field_name='workerId'
                LEFT JOIN studio_value_node q ON q.parent_id=iv.body_json AND q.field_name='queued'
                LEFT JOIN studio_value_node gen ON gen.parent_id=iv.body_json AND gen.field_name='generation'
                LEFT JOIN studio_value_node t ON t.parent_id=iv.body_json AND t.field_name='started'
                LEFT JOIN studio_value_node stage ON stage.parent_id=iv.body_json AND stage.field_name='indexStage'
                LEFT JOIN studio_value_node pc ON pc.parent_id=iv.body_json AND pc.field_name='indexProgress'
               WHERE d.kind='knowledge-document' AND d.deleted=FALSE AND d.tenant_id=? AND d.space_id=?
            ), ranked AS (
              SELECT jobs.*, ROW_NUMBER() OVER(PARTITION BY job_status ORDER BY queued_at,doc_id) AS queue_no
                FROM jobs
            )
            SELECT * FROM ranked
             WHERE (?='' OR base_id=?) AND (?='' OR job_status=?) AND LOCATE(LOWER(?),LOWER(file_name))>0
             ORDER BY CASE job_status WHEN 'processing' THEN 0 WHEN 'pending' THEN 1 WHEN 'paused' THEN 2 ELSE 3 END,
                      CASE WHEN job_status='pending' THEN queue_no ELSE 0 END, changed_at DESC, doc_id
             LIMIT 21 OFFSET ?
            """;

    static ObjectNode read(KnowledgeStore store, Actor actor, JsonNode input, String worker) throws Exception {
        return store.resources.db.read(c -> {
            String base = input.path("baseId").asText("");
            if (input.has("id")) {
                var snapshot = store.snapshot(c, actor, base, false);
                if (!actor.spaceId().equals(snapshot.base().space())) throw fail(404, "KNOWLEDGE_DOCUMENT_NOT_FOUND");
                var file = snapshot.doc(input.get("id").asText());
                var index = file.index();
                if (!index.has("generation")) throw fail(404, "KNOWLEDGE_DOCUMENT_NOT_FOUND");
                var result = JSON.createObjectNode().put("generation", index.path("generation").asText())
                        .put("started", index.path("started").asLong()).put("updated", index.path("updated").asLong())
                        .put("status", index.path("status").asText());
                var doc = KnowledgeProcessing.document(snapshot.base(), file, actor);
                if (KnowledgeProcessing.paused(store,index,worker)) {
                    boolean compatible = KnowledgeProcessing.compatible(snapshot.base(),file);
                    result.put("status",compatible ? "paused" : "outdated")
                            .put("revision",index.get("revision").asText())
                            .put("canResume",compatible && snapshot.base().manages(actor))
                            .put("nextStage",index.path("nextStage").asText("parse"));
                    doc.put("indexStatus",result.get("status").asText());
                    doc.remove("indexError");
                } else if ("failed".equals(index.path("status").asText())) {
                    result.put("revision", index.path("revision").asText())
                            .put("canRetry", snapshot.base().manages(actor));
                }
                if ("ready".equals(result.path("status").asText())) doc.put("indexProgress",100);
                result.set("document", doc);
                if (index.has("pictureSizes")) result.put("pictures",index.path("pictureSizes").size());
                if (file.image() && (index.has("visionBytes") || index.has("caption"))) result.put("pictures",1);
                result.put("inputChunks",file.data().path("chunkCount").asInt());
                for (var key : List.of("lanes","elastic","terms","vectorBytes","chunkCount","dimensions","error","featureTotals","resumes"))
                    if (index.has(key)) result.set(key, index.get(key));
                var timeline = result.putArray("steps");
                // Revisions also mark image progress, bounded model call batches and restarts.
                ObjectNode last = null;
                for (var row : rows(c, """
                        SELECT v.body_json FROM studio_res_item_view r
                          JOIN studio_res_version_view v ON v.resource_id=r.id
                         WHERE r.tenant_id=? AND r.space_id=? AND r.kind='knowledge-index' AND r.deleted=FALSE
                           AND r.id=? AND v.revision BETWEEN ? AND ? ORDER BY v.revision
                        """,actor.tenantId(),actor.spaceId(),"kbi-"+file.id(),
                        Math.max(1,index.path("revision").asLong()-Math.min(1000L,384L*(1+index.path("resumes").asLong()))),index.path("revision").asLong())) {
                    var revision = JSON.readTree(text(row,"body_json"));
                    if (!index.get("generation").equals(revision.get("generation"))) continue;
                    String stage = revision.path("indexStage").asText(revision.path("status").asText());
                    if ("outdated".equals(revision.path("status").asText())) stage = "outdated";
                    long time = revision.path("updated").asLong();
                    // Each batch was flushed at the boundary, before entering the new stage.
                    if (last != null && revision.has("callBatch")) {
                        for (var call : JSON.readTree(revision.get("callBatch").asText()))
                            last.withArray("calls").add(call);
                    }
                    if (last == null || !last.path("stage").asText().equals(stage))
                        last = timeline.addObject().put("stage", stage).put("time", time);
                    last.put("progress", revision.path("indexProgress").asInt()).put("updated", time);
                    if (revision.has("activeItem")) last.set("item",revision.get("activeItem"));
                }
                return result;
            }
            WorkspaceScope.access(c, actor);
            String status = input.path("status").asText("");
            var out = JSON.createObjectNode();
            var list = out.putArray("items");
            var records = rows(c, JOBS, System.currentTimeMillis()-KnowledgeProcessing.STALE_MS,store.processingInstance,worker,worker,
                    actor.tenantId(),actor.spaceId(),base,base,status,status,input.path("text").asText("").strip(),
                    input.path("offset").asInt());
            for (var record : records) {
                if (list.size()==20) break;
                var item = list.addObject().put("id", text(record,"doc_id")).put("baseId",text(record,"base_id"))
                        .put("name",text(record,"file_name")).put("status",text(record,"job_status"))
                        .put("stage",text(record,"job_stage")).put("progress",number(record,"pct"))
                        .put("started",number(record,"started_at")).put("updated",number(record,"changed_at"));
                if ("ready".equals(text(record,"job_status"))) item.put("progress",100);
                if ("paused".equals(text(record,"job_status")) || "failed".equals(text(record,"job_status")))
                    item.put("generation",text(record,"generation")).put("revision",Long.toString(number(record,"task_revision")));
                if ("pending".equals(text(record,"job_status"))) item.put("position",number(record,"queue_no"));
            }
            return out.put("more",records.size()>20);
        });
    }
}
