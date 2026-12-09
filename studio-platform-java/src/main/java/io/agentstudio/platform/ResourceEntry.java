package io.agentstudio.platform;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static io.agentstudio.platform.Jdbc.*;

/** One scoped snapshot for a restored workbench session and its navigation directories. */
final class ResourceEntry {
    static Object read(AccountApi api, WorkspaceDirectory.Scope scope) throws Exception {
        return api.accounts.db.read(connection -> {
            var args = new ArrayList<Object>();
            long now = System.currentTimeMillis();
            String authority = scope.authority(args, now);
            var rows = rows(connection, query(authority), args.toArray());
            scope.verify(connection, rows, now);
            var actor = Accounts.actor(rows.get(0), scope.sessionHash());
            return present(api,actor,rows);
        });
    }

    static String query(String authority) {
        // Rank IDs before fetching documents so only the first 12 per directory cross the wire.
        return "WITH authority AS (" + authority + "), eligible AS ("
                    + "SELECT r.id,r.kind,r.revision,r.created_at AS home_created_at,v.created_at,v.id AS version_id,"
                    + "CASE WHEN r.kind='mobile-home' THEN 'homes' WHEN r.kind='mcp-workspace' THEN 'mcp' ELSE 'skills' END AS section"
                    + " FROM authority a JOIN studio_v2_resource r ON r.tenant_id=a.tenant_id AND r.space_id=a.space_id AND r.owner_id=a.user_id"
                    + " JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=r.revision WHERE r.deleted=FALSE AND"
                    + " (r.kind='mobile-home' OR ((r.kind='mcp-workspace' OR " + SkillWorkspaceApi.ELIGIBLE
                    + ") AND JSON_VALUE(v.body_json,'$.name') IS NOT NULL))), ranked AS ("
                    + "SELECT e.*,COUNT(*) OVER (PARTITION BY section) AS total,"
                    + "ROW_NUMBER() OVER (PARTITION BY section ORDER BY CASE WHEN section='homes' THEN home_created_at END,"
                    + "CASE WHEN section='skills' THEN home_created_at WHEN section='mcp' THEN created_at END DESC,id) AS position_in_list"
                    + " FROM eligible e)"
                    + " SELECT a.*,q.*,v.body_json,v.content_hash,pv.body_json AS publication FROM authority a"
                    + " LEFT JOIN ranked q ON q.position_in_list<=12"
                    + " LEFT JOIN studio_v2_resource_version v ON v.id=q.version_id"
                    + " LEFT JOIN (studio_v2_resource p JOIN studio_v2_resource_version pv ON pv.resource_id=p.id AND pv.revision=p.revision)"
                    + " ON q.section='homes' AND p.kind='mobile-publication' AND p.tenant_id=a.tenant_id AND p.space_id=a.space_id"
                    + " AND p.owner_id=a.user_id AND p.deleted=FALSE AND JSON_VALUE(pv.body_json,'$.homeId')=q.id"
                    + " ORDER BY q.section,q.position_in_list";
    }

    static Object present(AccountApi api, Accounts.Actor actor, List<Map<String,Object>> rows) throws Exception {
        var groups = new HashMap<String,List<Map<String,Object>>>();
        for (var row : rows) {
            if (row.get("id") != null) groups.computeIfAbsent(text(row,"section"), key -> new ArrayList<>()).add(row);
        }
        var result = new LinkedHashMap<String,Object>();
        result.put("actor", api.accounts.me(actor));
        result.put("skills", api.skillWorkspaces.directoryPage(page(groups,"skills"),1,12));
        result.put("mcp", api.mcpWorkspaces.workspaces.directoryPage(page(groups,"mcp"),1,12));
        var homes = page(groups,"homes");
        if (homes.total() == homes.items().size()) {
            var items = new ArrayList<>();
            for (var row : homes.items()) items.add(api.mobileExperience.homes.directoryRecord(row));
            result.put("homes", Map.of("items",items));
        }
        return result;
    }

    private static WorkspaceDirectory.Page page(Map<String,List<Map<String,Object>>> groups,String name) {
        var rows = groups.getOrDefault(name,List.of());
        long total = rows.isEmpty() ? 0 : number(rows.get(0),"total");
        return new WorkspaceDirectory.Page(total,rows);
    }
}
