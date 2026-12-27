package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.context.WorkspacePrincipal;

import java.sql.Connection;
import java.util.Map;

/** Read the current mobile access or owned experience revision. */
public final class ExperienceCredentials {
    private ExperienceCredentials() {}

    public static Map<String, Object> current(Connection c, String id, String kind)
            throws Exception {
        return one(c, """
                SELECT r.tenant_id,r.space_id,r.owner_id,r.revision,v.body_json,v.content_hash
                  FROM studio_res_item_view r JOIN studio_res_version_view v
                    ON v.resource_id=r.id AND v.revision=r.revision
                 WHERE r.id=? AND r.kind=? AND r.deleted=FALSE
                """, id, kind);
    }

    public static long draft(Connection c, WorkspacePrincipal owner, String id)
            throws Exception {
        var row = one(c, """
                SELECT r.revision FROM studio_res_item_view r
                  JOIN studio_res_version_view v ON v.resource_id=r.id AND v.revision=r.revision
                 WHERE r.id=? AND r.kind='experience' AND r.tenant_id=? AND r.space_id=?
                   AND r.owner_id=? AND r.deleted=FALSE
                """,
                id, owner.tenantId(), owner.workspaceId(), owner.userId());
        if (row == null) throw fail(404, "RESOURCE_NOT_FOUND");
        return number(row, "revision");
    }
}
