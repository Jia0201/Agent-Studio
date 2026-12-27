package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.*;

import java.sql.Connection;
import java.util.*;

/** Resource head and version reads, including the API key quota held only on the head. */
public final class ResourceHeads {
    private ResourceHeads() {}

    private static final String RESOURCE_VERSION =
            "SELECT r.id,r.tenant_id,r.space_id,r.owner_id,r.kind,r.revision,r.deleted,r.created_at,"
                    + "r.api_key_requests_per_second,v.body_json AS value_root,"
                    + "v.id AS version_id,v.body_json,v.created_at AS version_time,v.content_hash"
                    + " FROM studio_res_item_view r JOIN studio_res_version_view v"
                    + " ON v.resource_id=r.id AND v.revision=";

    public static Map<String, Object> version(Connection c, AuditActor actor, String kind, String id,
            Long revision, boolean shared, boolean lock) throws Exception {
        var args = new ArrayList<Object>();
        if (revision != null) args.add(revision);
        Collections.addAll(args, id, kind, actor.tenantId(), actor.spaceId());
        if (!shared) args.add(actor.userId());
        return one(c, RESOURCE_VERSION + (revision == null ? "r.revision" : "?")
                + " WHERE r.id=? AND r.kind=? AND r.tenant_id=? AND r.space_id=? AND r.deleted=FALSE"
                + (shared ? "" : " AND r.owner_id=?") + (lock ? " FOR UPDATE" : ""), args.toArray());
    }

    public static List<Map<String, Object>> owned(Connection c, int count, List<Object> args)
            throws Exception {
        String sql = RESOURCE_VERSION + "r.revision"
                + " WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.deleted=FALSE"
                + " AND (r.kind,r.id) IN (" + String.join(",", Collections.nCopies(count, "(?,?)")) + ")";
        return rows(c, sql, args.toArray());
    }

    public static List<Map<String, Object>> list(Connection c, List<Object> args, boolean shared)
            throws Exception {
        return rows(c, RESOURCE_VERSION + "r.revision"
                + " WHERE r.kind=? AND r.tenant_id=? AND r.space_id=? AND r.deleted=FALSE"
                + (shared ? "" : " AND r.owner_id=?") + " ORDER BY r.created_at,r.id", args.toArray());
    }

    public static List<Map<String, Object>> privateLists(
            Connection c, String authority, List<Object> args, int count) throws Exception {
        String sql =
                "SELECT"
                    + " sc.last_seen,r.kind,r.id,r.owner_id,r.created_at,r.revision,r.api_key_requests_per_second,v.id"
                    + " AS version_id,v.body_json,v.created_at AS version_time FROM ("
                        + authority
                        + ") sc LEFT JOIN (studio_res_item_view r JOIN"
                        + " studio_res_version_view v ON v.resource_id=r.id AND"
                        + " v.revision=r.revision) ON r.tenant_id=sc.tenant_id AND"
                        + " r.space_id=sc.space_id AND r.owner_id=sc.user_id AND"
                        + " r.deleted=FALSE AND r.kind IN ("
                        + String.join(",", Collections.nCopies(count, "?"))
                        + ") ORDER BY r.created_at,r.id";
        return rows(c, sql, args.toArray());
    }

    public static void lockTenant(Connection c, String tenantId) throws Exception {
        one(c, "SELECT id FROM studio_org_tenant WHERE tenant_id=? FOR UPDATE", tenantId);
    }

    /** Lock both heads without loading the Skill file or manifest snapshots. */
    public static void requireSkillRevisions(Connection c, AuditActor actor, String draftId,
            String skillId, long expectedDraft, long expectedPublication) throws Exception {
        var heads = rows(c, """
                SELECT r.kind,r.revision,sk.skill_id,sk.published_revision
                  FROM studio_res_item_view r
                  JOIN studio_res_version_view v ON v.resource_id=r.id AND v.revision=r.revision
                  JOIN studio_skill_detail sk ON sk.version_id=v.id
                 WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.deleted=FALSE
                   AND ((r.kind='skill-workspace' AND r.id=?) OR (r.kind='agent-resource' AND r.id=?))
                 ORDER BY r.kind DESC FOR UPDATE
                """, actor.tenantId(), actor.spaceId(), actor.userId(), draftId, skillId);
        if (heads.isEmpty()) throw fail(404, "SKILL_NOT_FOUND");
        long draft = 0, published = 0;
        for (var row : heads) {
            if ("skill-workspace".equals(text(row, "kind"))) {
                draft = number(row, "revision");
                long base = row.get("published_revision") == null ? 0 : number(row, "published_revision");
                if (!skillId.equals(text(row, "skill_id")) || base != expectedPublication)
                    throw fail(409, "RESOURCE_VERSION_CONFLICT");
            } else published = number(row, "revision");
        }
        if (draft != expectedDraft || published != expectedPublication)
            throw fail(409, "RESOURCE_VERSION_CONFLICT");
    }

    public static Map<String, Object> member(Connection c, AuditActor actor) throws Exception {
        return one(c, WorkspaceQueries.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?",
                actor.userId(), actor.spaceId(), actor.tenantId());
    }

    public static void insertVersion(Connection c, String version, String id, long revision,
            String encoded, String contentHash, long now) throws Exception {
        update(c, """
                INSERT INTO studio_res_version_view (id,resource_id,revision,body_json,content_hash,created_at)
                VALUES (?,?,?,?,?,?)
                """, version, id, revision, document(c, encoded), contentHash, now);
    }

    public static void insert(Connection c, AuditActor actor, String kind, String id, long now, Integer rate)
            throws Exception {
        update(c, """
                INSERT INTO studio_res_item_view
                    (id,tenant_id,space_id,owner_id,kind,revision,deleted,created_at,api_key_requests_per_second)
                VALUES (?,?,?,?,?,1,FALSE,?,?)
                """, id, actor.tenantId(), actor.spaceId(), actor.userId(), kind, now, rate);
    }

    public static boolean advance(Connection c, AuditActor actor, String kind, String ownerId,
            String id, long revision) throws Exception {
        return update(c, """
                UPDATE studio_res_item_view SET revision=?
                WHERE id=? AND tenant_id=? AND space_id=? AND owner_id=? AND kind=? AND revision=?
                """, revision, id, actor.tenantId(), actor.spaceId(), ownerId, kind, revision - 1) == 1;
    }
}
