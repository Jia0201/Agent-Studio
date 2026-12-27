package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.validation.DirectoryPageSize;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One scoped snapshot for a restored workbench session and its navigation directories. */
public record ResourceEntry(
        Accounts accounts, SkillWorkspaceApi skills, McpWorkspaceApi mcp, HomeRecord home) {
    @FunctionalInterface
    public interface HomeRecord {
        Object present(Map<String, Object> row) throws Exception;
    }

    public Object read(WorkspaceScope scope) throws Exception {
        List<Map<String, Object>> snapshot = accounts.db.read(
                connection -> {
                    var args = new ArrayList<Object>();
                    long now = System.currentTimeMillis();
                    String authority = scope.authority(args, now);
                    var rows = rows(connection, query(authority, mcp.workspaces.directoryCache != null), args.toArray());
                    scope.verify(connection, rows, now);
                    return rows;
                });
        return present(Accounts.actor(snapshot.get(0), scope.sessionHash()), snapshot);
    }

    public static String query(String authority) {
        return query(authority, false);
    }

    private static String query(String authority, boolean indexedMcp) {
        // Rank IDs before fetching documents so only first-page records per directory cross the wire.
        return "WITH authority AS ("
                + authority
                + "), eligible AS (SELECT r.id,r.kind,r.revision,r.created_at AS"
                + " home_created_at," + WorkspaceDirectory.SKILL_CREATED_AT
                + ",v.created_at,v.id AS version_id,CASE WHEN r.kind='mobile-home'"
                + " THEN 'homes' WHEN r.kind='mcp-workspace' THEN 'mcp' ELSE 'skills' END AS"
                + " section FROM authority a JOIN studio_res_item_view r ON r.tenant_id=a.tenant_id"
                + " AND r.space_id=a.space_id AND r.owner_id=a.user_id JOIN"
                + " studio_res_version_view v ON v.resource_id=r.id AND v.revision=r.revision"
                + " LEFT JOIN " + WorkspaceDirectory.Directory.SKILLS.relation
                + WorkspaceDirectory.SKILL_PUBLICATION
                + " LEFT JOIN " + WorkspaceDirectory.Directory.MCP.relation
                + " WHERE r.deleted=FALSE AND (r.kind='mobile-home' OR (r.kind='mcp-workspace'"
                + " AND mc.version_id IS NOT NULL) OR "
                + SkillWorkspaceApi.ELIGIBLE
                + ")), ranked AS (SELECT"
                + " e.*,COUNT(*) OVER (PARTITION BY section) AS total,ROW_NUMBER() OVER (PARTITION"
                + " BY section ORDER BY CASE WHEN section='homes' THEN home_created_at END,CASE"
                + " WHEN section='skills' THEN skill_created_at WHEN section='mcp' THEN created_at"
                + " END DESC,id) AS position_in_list FROM eligible e) SELECT"
                + " a.*,q.*,q.home_created_at AS resource_created_at,"
                + (indexedMcp
                        ? "CASE WHEN q.section='homes' THEN v.body_json END AS body_json,"
                                + "CASE WHEN q.section='mcp' THEN v.body_json END AS body_root,"
                        : "CASE WHEN q.section IN ('homes','mcp') THEN v.body_json END AS body_json,")
                + "v.content_hash,pv.body_json AS publication,"
                + WorkspaceDirectory.Directory.SKILLS.columns
                + " FROM authority a"
                + " LEFT JOIN ranked q ON q.position_in_list<=" + DirectoryPageSize.DEFAULT + " LEFT JOIN"
                + " studio_res_version_view v ON v.id=q.version_id"
                + " LEFT JOIN " + WorkspaceDirectory.Directory.SKILLS.relation
                + " LEFT JOIN (studio_res_item_view"
                + " p JOIN studio_res_version_view pv ON pv.resource_id=p.id AND"
                + " pv.revision=p.revision) ON q.section='homes' AND p.kind='mobile-publication'"
                + " AND p.tenant_id=a.tenant_id AND p.space_id=a.space_id AND p.owner_id=a.user_id"
                + " AND p.deleted=FALSE AND JSON_VALUE(pv.body_json,'$.homeId')=q.id ORDER BY"
                + " q.section,q.position_in_list";
    }

    public Object present(Accounts.Actor actor, List<Map<String, Object>> rows) throws Exception {
        var groups = new HashMap<String, List<Map<String, Object>>>();
        for (var row : rows) {
            if (row.get("id") != null)
                groups.computeIfAbsent(text(row, "section"), key -> new ArrayList<>()).add(row);
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("actor", accounts.me(actor));
        result.put("skills", skills.directoryPage(page(groups, "skills"), 1, DirectoryPageSize.DEFAULT));
        result.put("mcp", mcp.workspaces.directoryPage(page(groups, "mcp"), 1, DirectoryPageSize.DEFAULT));
        var homes = page(groups, "homes");
        if (homes.total() == homes.items().size()) {
            var items = new ArrayList<>();
            for (var row : homes.items()) items.add(home.present(row));
            result.put("homes", Map.of("items", items));
        }
        return result;
    }

    private static WorkspaceDirectory.Page page(
            Map<String, List<Map<String, Object>>> groups, String name) {
        var rows = groups.getOrDefault(name, List.of());
        long total = rows.isEmpty() ? 0 : number(rows.get(0), "total");
        return new WorkspaceDirectory.Page(total, rows);
    }
}
