package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.persistence.Jdbc;

import java.sql.Connection;
import java.util.Map;

/** A device is a remembered browser cookie, never an authentication factor. */
final class AccountSecurity {
    private static final long WINDOW_MS = 15 * 60_000L;
    private static final int FAILURE_LIMIT = 5;
    private final Jdbc db;

    AccountSecurity(Jdbc db) {
        this.db = db;
    }

    static void event(Connection c, String user, String device, String code) throws Exception {
        update(
                c,
                "INSERT INTO studio_auth_login_log"
                    + " (user_id,device_id,result_code,occurred_at,request_id) VALUES (?,?,?,?,?)",
                user,
                device,
                code,
                System.currentTimeMillis(),
                org.slf4j.MDC.get("requestId"));
    }

    void rejected(String result) throws Exception {
        db.read(
                c -> {
                    event(c, null, null, result);
                    return null;
                });
    }

    /** Called under a user row lock. A rejected attempt commits its own counters and audit. */
    static boolean accepted(Connection c, String user, boolean valid, boolean disabled, long now)
            throws Exception {
        if (user == null || disabled) {
            event(c, user, null, "login_failed");
            return false;
        }
        var state =
                one(
                        c,
                        "SELECT failure_count,window_start,locked_until FROM studio_auth_lock WHERE"
                                + " user_id=? FOR UPDATE",
                        user);
        if (state != null && number(state, "locked_until") > now) {
            event(c, user, null, "locked");
            return false;
        }
        if (valid) {
            if (state != null)
                update(
                        c,
                        "UPDATE studio_auth_lock SET failure_count=0,window_start=?,locked_until=0"
                                + " WHERE user_id=?",
                        now,
                        user);
            return true;
        }
        boolean reset = state == null || now - number(state, "window_start") >= WINDOW_MS;
        long count = reset ? 1 : number(state, "failure_count") + 1;
        long start = reset ? now : number(state, "window_start");
        long until = count >= FAILURE_LIMIT ? now + WINDOW_MS : 0;
        if (state == null)
            update(
                    c,
                    "INSERT INTO studio_auth_lock (user_id,failure_count,window_start,locked_until)"
                            + " VALUES (?,?,?,?)",
                    user,
                    count,
                    start,
                    until);
        else
            update(
                    c,
                    "UPDATE studio_auth_lock SET failure_count=?,window_start=?,locked_until=?"
                            + " WHERE user_id=?",
                    count,
                    start,
                    until,
                    user);
        event(c, user, null, until == 0 ? "login_failed" : "lock_started");
        return false;
    }

    static String device(Connection c, String user, String browser) throws Exception {
        String key = Passwords.digest(browser);
        var row =
                one(
                        c,
                        "SELECT device_id FROM studio_auth_device WHERE user_id=? AND"
                                + " browser_hash=?",
                        user,
                        key);
        String device = row == null ? id() : text(row, "device_id");
        long now = System.currentTimeMillis();
        if (row == null)
            update(
                    c,
                    "INSERT INTO studio_auth_device (user_id,device_id,browser_hash,last_login)"
                            + " VALUES (?,?,?,?)",
                    user,
                    device,
                    key,
                    now);
        else update(c, "UPDATE studio_auth_device SET last_login=? WHERE device_id=?", now, device);
        return device;
    }

    static String activeDevice(Connection c, Accounts.Actor actor) throws Exception {
        long now = System.currentTimeMillis();
        var r =
                one(
                        c,
                        "SELECT device_id FROM studio_auth_session WHERE user_id=? AND token_hash=?"
                                + " AND space_id=? AND is_revoked=0 AND expires_at>? AND last_seen>?"
                                + " FOR UPDATE",
                        actor.userId(),
                        actor.sessionHash(),
                        actor.spaceId(),
                        now,
                        now - Accounts.SESSION_IDLE_MS);
        if (r == null) throw fail(401, "UNAUTHENTICATED");
        return (String) r.get("device_id");
    }

    private static final String REVOKE =
            "UPDATE studio_auth_session SET is_revoked=1,revoked_at=?,revoked_by=?,"
                    + "revoke_reason=? WHERE is_revoked=0 AND user_id=?";

    static void revokeScope(
            Connection c,
            Accounts.Actor admin,
            String user,
            String tenant,
            String space,
            String reason)
            throws Exception {
        if (space == null)
            update(
                    c,
                    REVOKE + " AND space_id IN (SELECT id FROM studio_org_space_view WHERE tenant_id=?)",
                    System.currentTimeMillis(),
                    admin.userId(),
                    reason,
                    user,
                    tenant);
        else
            update(
                    c,
                    REVOKE + " AND space_id=?",
                    System.currentTimeMillis(),
                    admin.userId(),
                    reason,
                    user,
                    space);
    }

    static void revokeToken(Connection c, String user, String hash, String reason)
            throws Exception {
        update(
                c,
                REVOKE + " AND token_hash=?",
                System.currentTimeMillis(),
                user,
                reason,
                user,
                hash);
    }

    static void passwordChanged(Connection c, String user) throws Exception {
        update(c, REVOKE, System.currentTimeMillis(), user, "password_changed", user);
    }

    Object sessions(Accounts.Actor actor) throws Exception {
        long now = System.currentTimeMillis();
        return db.read(
                c ->
                        Map.of(
                                "items",
                                rows(
                                        c,
                                        "SELECT CAST(id AS CHAR) AS"
                                            + " session_id,device_id,space_id,last_seen,expires_at,(token_hash=?)"
                                            + " AS is_current FROM studio_auth_session WHERE"
                                            + " user_id=? AND is_revoked=0 AND expires_at>? AND"
                                            + " last_seen>? ORDER BY last_seen DESC,id DESC",
                                        actor.sessionHash(),
                                        actor.userId(),
                                        now,
                                        now - Accounts.SESSION_IDLE_MS)));
    }

    Object revoke(Accounts.Actor actor, String session) throws Exception {
        if (!session.matches("[1-9][0-9]{0,19}")) throw fail(400, "INVALID_SESSION_ID");
        return db.tx(
                c -> {
                    WorkspaceScope.lockSession(c, actor);
                    // Numeric conversion is explicit: MySQL must not compare long ids as doubles.
                    int n =
                            update(
                                    c,
                                    REVOKE + " AND id=CAST(? AS DECIMAL(20,0))",
                                    System.currentTimeMillis(),
                                    actor.userId(),
                                    "self_revoked",
                                    actor.userId(),
                                    session);
                    if (n == 0) throw fail(404, "SESSION_NOT_FOUND");
                    audit(c, actor, "session.revoked", session);
                    return Map.of("ok", true);
                });
    }
}
