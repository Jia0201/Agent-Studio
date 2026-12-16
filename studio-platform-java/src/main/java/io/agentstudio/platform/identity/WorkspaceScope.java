package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.fail;
import static io.agentstudio.platform.persistence.Jdbc.number;
import static io.agentstudio.platform.persistence.Jdbc.one;
import static io.agentstudio.platform.persistence.Jdbc.text;

import java.sql.Connection;
import java.util.List;
import java.util.Map;

/** Authorization and session refresh for reads that join workspace membership with results. */
public record WorkspaceScope(Accounts.Actor actor, String sessionHash) {
    public static WorkspaceScope member(Accounts.Actor actor) {
        return new WorkspaceScope(actor, null);
    }

    public static WorkspaceScope session(String token) {
        if (token == null || !token.matches("[a-f0-9]{64}")) throw fail(401, "UNAUTHENTICATED");
        return new WorkspaceScope(null, Passwords.digest(token));
    }

    /** Keep revocation and identity changes ordered with the authenticated mutation. */
    public static Map<String, Object> lockSession(Connection c, Accounts.Actor actor) throws Exception {
        long now = System.currentTimeMillis();
        var current =
                one(
                        c,
                        Accounts.SESSION_CONTEXT + " AND u.id=? AND s.id=? AND t.id=? FOR UPDATE",
                        actor.sessionHash(),
                        now,
                        now - Accounts.SESSION_IDLE_MS,
                        actor.userId(),
                        actor.spaceId(),
                        actor.tenantId());
        if (current == null) throw fail(401, "UNAUTHENTICATED");
        return current;
    }

    public String authority(List<Object> args, long now) {
        if (actor == null) {
            args.addAll(List.of(sessionHash, now, now - Accounts.SESSION_IDLE_MS));
            return Accounts.SESSION_CONTEXT;
        }
        args.addAll(List.of(actor.userId(), actor.spaceId(), actor.tenantId()));
        return Accounts.CONTEXT.replace("SELECT u.id", "SELECT 0 AS last_seen,u.id")
                + " AND u.id=? AND s.id=? AND t.id=?";
    }

    public void verify(Connection c, List<Map<String, Object>> result, long now) throws Exception {
        if (result.isEmpty()) {
            if (actor == null) throw fail(401, "UNAUTHENTICATED");
            throw fail(403, "WORKSPACE_FORBIDDEN");
        }
        if (sessionHash != null)
            Accounts.touchSession(c, sessionHash, now, number(result.get(0), "last_seen"));
    }

    public static void access(Connection c, Accounts.Actor actor) throws Exception {
        var context =
                one(
                        c,
                        Accounts.CONTEXT + " AND u.id=? AND s.id=?",
                        actor.userId(),
                        actor.spaceId());
        if (context == null || !text(context, "tenant_id").equals(actor.tenantId()))
            throw fail(403, "WORKSPACE_FORBIDDEN");
    }
}
