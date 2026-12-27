package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.PlatformOrm;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Reads membership, page and total from the same database snapshot. */
public final class WorkspaceDirectory {
    record Page(long total, List<Map<String, Object>> items) {}

    // Imported Skills can have a published head that predates the first editable draft.
    static final String SKILL_PUBLICATION =
            " LEFT JOIN studio_res_item_view pub ON r.kind='skill-workspace' AND pub.id=sk.skill_id"
                    + " AND pub.kind='agent-resource' AND pub.tenant_id=r.tenant_id"
                    + " AND pub.space_id=r.space_id AND pub.owner_id=r.owner_id AND pub.deleted=FALSE";
    static final String SKILL_CREATED_AT =
            "LEAST(r.created_at,COALESCE(pub.created_at,r.created_at)) AS skill_created_at";

    enum Directory {
        SKILLS("studio_skill_detail sk", "sk",
                "sk.skill_id,sk.skill_name,sk.summary_text,"
                        + "sk.publish_state AS skill_status,sk.published_revision AS skill_revision"),
        MCP("studio_mcp_detail mc", "mc", "v.body_json AS body_root,v.content_hash"),
        MCP_INDEX("studio_mcp_detail mc", "mc",
                "sc.tenant_id,sc.space_id,sc.user_id,v.id AS version_id,v.body_json AS body_root,v.content_hash");

        final String relation;
        final String columns;

        Directory(String table, String alias, String columns) {
            this.relation = table + " ON " + alias + ".version_id=v.id";
            this.columns = columns;
        }
    }

    static Page read(
            Connection c,
            WorkspaceScope scope,
            Directory directory,
            String filter,
            List<Object> filters,
            String order,
            int page,
            int size)
            throws Exception {
        var args = new ArrayList<Object>();
        long now = System.currentTimeMillis();
        String authority = scope.authority(args, now);
        // A valid empty directory has one null resource; an invalid principal has no row.
        String from =
                " FROM ("
                        + authority
                        + ") sc LEFT JOIN (studio_res_item_view r JOIN studio_res_version_view v"
                        + " ON v.resource_id=r.id AND v.revision=r.revision JOIN " + directory.relation
                        + (directory == Directory.SKILLS ? SKILL_PUBLICATION : "") + ") ON"
                        + " r.tenant_id=sc.tenant_id AND r.space_id=sc.space_id AND"
                        + " r.owner_id=sc.user_id AND r.deleted=FALSE AND "
                        + filter;
        args.addAll(filters);

        String sql = "SELECT sc.last_seen,r.id,r.kind,r.revision," + directory.columns
                + "," + (directory == Directory.SKILLS
                        ? SKILL_CREATED_AT : "v.created_at,r.created_at AS resource_created_at")
                + ",COUNT(r.id) OVER () AS total" + from + " ORDER BY " + order + ",r.id";
        long offset = Math.multiplyExact((long) page - 1, size);
        var result = directory == Directory.MCP
                ? PlatformOrm.documentPage(c, sql, args, offset, size)
                : PlatformOrm.page(c, sql, args, offset, size);
        boolean overflow = result.isEmpty() && page > 1;
        if (overflow) {
            result =
                    rows(
                            c,
                            "SELECT sc.last_seen,COUNT(r.id) AS total"
                                    + from
                                    + " GROUP BY sc.last_seen",
                            args.toArray());
        }
        scope.verify(c, result, now);
        var first = result.get(0);
        long total = number(first, "total");
        return new Page(total, overflow || total == 0 ? List.of() : result);
    }
}
