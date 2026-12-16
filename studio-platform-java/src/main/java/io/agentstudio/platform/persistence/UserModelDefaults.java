package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.context.WorkspacePrincipal;

import java.sql.SQLException;

/** The selected deployment is a preference. Each use still requires current resource access. */
public final class UserModelDefaults {
    private static final String OWNER = "tenant_id=? AND space_id=? AND user_id=?";
    private final Jdbc db;

    public UserModelDefaults(Jdbc db) {
        this.db = db;
    }

    public String get(WorkspacePrincipal p) throws Exception {
        return db.read(
                c -> {
                    try {
                        var row =
                                one(
                                        c,
                                        "SELECT deployment_id FROM studio_user_model_default_view"
                                                + " WHERE "
                                                + OWNER,
                                        p.tenantId(),
                                        p.workspaceId(),
                                        p.userId());
                        return row == null ? null : text(row, "deployment_id");
                    } catch (SQLException e) {
                        // The existing home page remains usable during an additive rollout.
                        if (missingTable(e)) return null;
                        throw e;
                    }
                });
    }

    public void set(WorkspacePrincipal p, String deploymentId) throws Exception {
        if (deploymentId != null
                && !deploymentId.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw fail(400, "INVALID_DEPLOYMENT_ID");
        db.tx(
                c -> {
                    try {
                        if (deploymentId == null) {
                            update(
                                    c,
                                    "DELETE FROM studio_user_model_default_view WHERE " + OWNER,
                                    p.tenantId(),
                                    p.workspaceId(),
                                    p.userId());
                        } else {
                            long now = System.currentTimeMillis();
                            update(
                                    c,
                                    "INSERT INTO studio_user_model_default_view"
                                        + " (tenant_id,space_id,user_id,deployment_id,updated_at)"
                                        + " VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE"
                                        + " deployment_id=?,updated_at=?",
                                    p.tenantId(),
                                    p.workspaceId(),
                                    p.userId(),
                                    deploymentId,
                                    now,
                                    deploymentId,
                                    now);
                        }
                        return null;
                    } catch (SQLException e) {
                        if (missingTable(e)) throw fail(503, "MODEL_DEFAULT_SCHEMA_REQUIRED");
                        throw e;
                    }
                });
    }

    private static boolean missingTable(SQLException e) {
        return "42S02".equals(e.getSQLState())
                || e.getErrorCode() == 42102
                || e.getErrorCode() == 42104;
    }
}
