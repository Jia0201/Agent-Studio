package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.util.*;

import javax.imageio.ImageIO;

/** Database-backed accounts. Authorization is read fresh; no timer or background SQL polling. */
public final class Accounts {
    public record Actor(
            String userId,
            String spaceId,
            String tenantId,
            String role,
            String tenantRole,
            boolean platformAdmin,
            String sessionHash,
            String displayName,
            String phone,
            String workspaceName)
            implements io.agentstudio.platform.persistence.Jdbc.AuditActor {
        public WorkspacePrincipal principal() {
            return new WorkspacePrincipal(tenantId, spaceId, userId);
        }
    }

    record Login(String token, Actor actor) {}

    record Challenge(String id, String browser, String image) {}

    public final Jdbc db;
    private final String dummy = Passwords.hash(Passwords.token());
    final boolean testCaptcha;

    public Accounts(Jdbc db, boolean testCaptcha) {
        this.db = db;
        this.testCaptcha = testCaptcha;
    }

    static String phone(String value) {
        String v = value.replaceAll("[\\s-]", "");
        if (v.startsWith("+86")) v = v.substring(3);
        if (!v.matches("1[0-9]{10}")) throw fail(400, "INVALID_PHONE");
        return "+86" + v;
    }

    static String role(JsonNode input) {
        String role = input.path("role").asText("member");
        if (!Set.of("admin", "member").contains(role)) throw fail(400, "INVALID_ROLE");
        return role;
    }

    public static Actor actor(Map<String, Object> r, String hash) {
        return new Actor(
                text(r, "user_id"),
                text(r, "space_id"),
                text(r, "tenant_id"),
                text(r, "space_role"),
                text(r, "tenant_role"),
                yes(r, "platform_admin"),
                hash,
                text(r, "display_name"),
                text(r, "phone"),
                text(r, "space_name"));
    }

    public static final String CONTEXT =
            "SELECT u.id AS user_id,u.phone,u.display_name,u.platform_admin,s.id AS space_id,s.name"
                + " AS space_name,t.id AS tenant_id,t.name AS tenant_name,tm.role AS"
                + " tenant_role,sm.role AS space_role,s.is_default FROM studio_iam_user_view u JOIN"
                + " studio_org_space_member_view sm ON sm.user_id=u.id AND sm.enabled=TRUE JOIN"
                + " studio_org_space_view s ON s.id=sm.space_id AND s.enabled=TRUE JOIN"
                + " studio_org_tenant_view t ON t.id=s.tenant_id AND t.enabled=TRUE JOIN"
                + " studio_org_tenant_member_view tm ON tm.tenant_id=t.id AND tm.user_id=u.id AND"
                + " tm.enabled=TRUE WHERE u.disabled=FALSE";
    public static final long SESSION_IDLE_MS = 1800000;
    public static final String SESSION_CONTEXT =
            CONTEXT.replace("SELECT u.id", "SELECT ls.last_seen,u.id")
                    .replace(
                            " WHERE u.disabled=FALSE",
                            " JOIN studio_auth_session_view ls ON ls.user_id=u.id AND"
                                + " ls.space_id=s.id WHERE u.disabled=FALSE AND ls.token_hash=? AND"
                                + " ls.revoked=FALSE AND ls.expires_at>? AND ls.last_seen>?");

    public static void touchSession(Connection c, String hash, long now, long lastSeen)
            throws Exception {
        if (now - lastSeen >= 60000)
            update(
                    c,
                    "UPDATE studio_auth_session_view SET last_seen=? WHERE token_hash=? AND"
                            + " revoked=FALSE AND last_seen<=?",
                    now,
                    hash,
                    now - 60000);
    }

    public Actor authenticate(String token) throws Exception {
        if (token == null || !token.matches("[a-f0-9]{64}")) return null;
        String hash = Passwords.digest(token);
        long now = System.currentTimeMillis();
        return db.read(
                c -> {
                    var row = one(c, SESSION_CONTEXT, hash, now, now - SESSION_IDLE_MS);
                    if (row == null) return null;
                    touchSession(c, hash, now, number(row, "last_seen"));
                    return actor(row, hash);
                });
    }

    public void rate(String key, int limit) throws Exception {
        long bucket = System.currentTimeMillis() / 60000;
        String id = Passwords.digest(key);
        // A single guarded autocommit update handles the common case across all replicas.
        // Never reset a newer bucket when an older request arrives late.
        boolean accepted =
                db.read(
                        c -> {
                            String sql =
                                    "UPDATE studio_auth_rate SET hits=CASE WHEN rate_bucket=?"
                                            + " THEN hits+1 ELSE 1 END, rate_bucket=? WHERE"
                                            + " auth_rate_id=? AND (rate_bucket<? OR (rate_bucket=?"
                                            + " AND hits<?))";
                            if (update(c, sql, bucket, bucket, id, bucket, bucket, limit) == 1)
                                return true;
                            if (one(
                                            c,
                                            "SELECT 1 FROM studio_auth_rate WHERE auth_rate_id=?"
                                                + " AND rate_bucket>=? AND hits>=?",
                                            id,
                                            bucket,
                                            limit)
                                    != null) return false;
                            try {
                                return update(
                                                c,
                                                "INSERT INTO studio_auth_rate"
                                                        + " (auth_rate_id,rate_bucket,hits) VALUES"
                                                        + " (?,?,1)",
                                                id,
                                                bucket)
                                        == 1;
                            } catch (java.sql.SQLIntegrityConstraintViolationException ex) {
                                if (ex.getErrorCode() != 1062 && !"23505".equals(ex.getSQLState()))
                                    throw ex;
                                // Another request initialized the same bucket. Recheck the
                                // limit atomically.
                                return update(c, sql, bucket, bucket, id, bucket, bucket, limit)
                                        == 1;
                            }
                        });
        if (!accepted) throw fail(429, "RATE_LIMITED");
    }

    Challenge captcha(String previous, String browser, String ip) throws Exception {
        rate("captcha:" + ip, 30);
        String id = Passwords.token(),
                binding =
                        browser != null && browser.matches("[a-f0-9]{64}")
                                ? browser
                                : Passwords.token();
        String alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ", answer = "";
        for (int i = 0; i < 4; i++)
            answer += alphabet.charAt(Passwords.RANDOM.nextInt(alphabet.length()));
        if (testCaptcha) answer = "T3ST";
        String finalAnswer = answer;
        db.tx(
                c -> {
                    if (previous != null)
                        update(
                                c,
                                "UPDATE studio_auth_challenge SET is_consumed=1"
                                        + " WHERE challenge_id=? AND binding_hash=?",
                                previous,
                                Passwords.digest(binding));
                    update(
                            c,
                            "INSERT INTO studio_auth_challenge"
                                + " (challenge_id,answer_hash,binding_hash,expires_at) VALUES"
                                + " (?,?,?,?)",
                            id,
                            Passwords.digest(id + ":" + finalAnswer),
                            Passwords.digest(binding),
                            System.currentTimeMillis() + 120000);
                    return null;
                });
        BufferedImage image = new BufferedImage(130, 42, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(245, 245, 245));
        g.fillRect(0, 0, 130, 42);
        g.setFont(new Font("SansSerif", Font.BOLD, 25));
        for (int i = 0; i < 4; i++) {
            g.setColor(new Color(35 + Passwords.RANDOM.nextInt(60), 40, 40));
            g.drawString(answer.substring(i, i + 1), 12 + i * 28, 29 + Passwords.RANDOM.nextInt(5));
        }
        g.setColor(Color.GRAY);
        for (int i = 0; i < 5; i++)
            g.drawLine(
                    Passwords.RANDOM.nextInt(130),
                    Passwords.RANDOM.nextInt(42),
                    Passwords.RANDOM.nextInt(130),
                    Passwords.RANDOM.nextInt(42));
        g.dispose();
        var output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return new Challenge(
                id,
                binding,
                "data:image/png;base64,"
                        + Base64.getEncoder().encodeToString(output.toByteArray()));
    }

    Login login(JsonNode body, String challengeCookie, String browser, String oldToken, String ip)
            throws Exception {
        fields(body, "phone", "password", "challengeId", "captcha");
        String phone = phone(required(body, "phone", 24)),
                password = secret(body, "password", 128),
                id = required(body, "challengeId", 64),
                answer = required(body, "captcha", 8).toUpperCase(Locale.ROOT);
        try {
            rate("login-ip:" + ip, 20);
            rate("login-phone:" + phone, 8);
        } catch (ConfigurationStore.Failure e) {
            new AccountSecurity(db).rejected("rate_limited");
            throw e;
        }
        var challenge =
                db.tx(
                        c -> {
                            var r =
                                    one(
                                            c,
                                            "SELECT binding_hash,answer_hash,expires_at FROM"
                                                    + " studio_auth_challenge WHERE challenge_id=?"
                                                    + " AND is_consumed=0 FOR UPDATE",
                                            id);
                            if (r != null)
                                update(
                                        c,
                                        "UPDATE studio_auth_challenge SET is_consumed=1"
                                                + " WHERE challenge_id=?",
                                        id);
                            return r;
                        });
        if (challenge == null
                || !id.equals(challengeCookie)
                || number(challenge, "expires_at") < System.currentTimeMillis()
                || !text(challenge, "binding_hash")
                        .equals(Passwords.digest(browser == null ? "" : browser))
                || !text(challenge, "answer_hash").equals(Passwords.digest(id + ":" + answer))) {
            new AccountSecurity(db).rejected("invalid_captcha");
            throw fail(400, "CAPTCHA_INVALID");
        }
        var user =
                db.read(
                        c ->
                                one(
                                        c,
                                        "SELECT id,password_hash,disabled FROM studio_iam_user_view"
                                            + " WHERE phone=?",
                                        phone));
        String expected = user == null ? dummy : text(user, "password_hash");
        boolean valid = Passwords.verify(expected, password);
        if (user == null) {
            new AccountSecurity(db).rejected("login_failed");
            throw fail(401, "LOGIN_FAILED");
        }
        Login result =
                db.tx(
                        c -> {
                            String uid = text(user, "id");
                            var locked =
                                    one(
                                            c,
                                            "SELECT password_hash,disabled FROM"
                                                + " studio_iam_user_view WHERE id=? FOR UPDATE",
                                            uid);
                            boolean disabled = locked == null || yes(locked, "disabled");
                            boolean matches =
                                    valid && text(locked, "password_hash").equals(expected);
                            if (!AccountSecurity.accepted(
                                    c, uid, matches, disabled, System.currentTimeMillis()))
                                return null;
                            var contexts =
                                    rows(
                                            c,
                                            CONTEXT
                                                    + " AND u.id=? ORDER BY s.is_default"
                                                    + " DESC,s.created_at,s.id",
                                            text(user, "id"));
                            if (contexts.isEmpty()) {
                                AccountSecurity.event(c, uid, null, "no_workspace");
                                return new Login(null, null);
                            }
                            if (oldToken != null)
                                AccountSecurity.revokeToken(
                                        c, uid, Passwords.digest(oldToken), "new_login");
                            String device = AccountSecurity.device(c, uid, browser);
                            AccountSecurity.event(c, uid, device, "success");
                            return session(c, contexts.get(0), device);
                        });
        if (result == null) throw fail(401, "LOGIN_FAILED");
        if (result.actor() == null) throw fail(403, "NO_WORKSPACE_ACCESS");
        return result;
    }

    private Login session(Connection c, Map<String, Object> context, String device)
            throws Exception {
        String token = Passwords.token(), hash = Passwords.digest(token);
        long now = System.currentTimeMillis();
        update(
                c,
                "INSERT INTO studio_auth_session"
                        + " (token_hash,user_id,space_id,expires_at,last_seen,device_id)"
                        + " VALUES (?,?,?,?,?,?)",
                hash,
                text(context, "user_id"),
                text(context, "space_id"),
                now + 86400000,
                now,
                device);
        return new Login(token, actor(context, hash));
    }

    public Map<String, Object> me(Actor a) {
        return Map.of(
                "userId",
                a.userId(),
                "workspaceId",
                a.spaceId(),
                "workspaceName",
                a.workspaceName(),
                "tenantId",
                a.tenantId(),
                "tenantRole",
                a.tenantRole(),
                "role",
                a.role(),
                "environment",
                "test",
                "mockEnabled",
                false);
    }

    Map<String, Object> profileRow(WorkspaceScope scope) throws Exception {
        return db.read(
                c -> {
                    long now = System.currentTimeMillis();
                    var args = new ArrayList<Object>();
                    String authority = scope.authority(args, now);
                    var records =
                            rows(
                                    c,
                                    "SELECT"
                                        + " sc.last_seen,sc.user_id,sc.phone,sc.display_name,sc.platform_admin,sc.space_id,sc.space_name,sc.tenant_id,sc.tenant_name,sc.tenant_role,sc.space_role,sc.is_default,u.avatar_json"
                                        + " FROM ("
                                            + authority
                                            + ") sc JOIN studio_iam_user_view u ON u.id=sc.user_id",
                                    args.toArray());
                    scope.verify(c, records, now);
                    return records.get(0);
                });
    }

    Object profile(Actor a) throws Exception {
        return profile(profileRow(WorkspaceScope.member(a)));
    }

    static Object profile(Map<String, Object> u) throws Exception {
        var a = actor(u, "");
        var out = new LinkedHashMap<String, Object>();
        out.put("id", a.userId());
        out.put("displayName", text(u, "display_name"));
        out.put("phone", text(u, "phone"));
        String avatar = text(u, "avatar_json");
        if (avatar.isEmpty()) out.put("avatar", null);
        else {
            String id = ConfigurationStore.JSON.readTree(avatar).path("id").asText();
            out.put("avatar", Map.of("id", id, "url", "/api/me/avatar?v=" + id));
        }
        out.put("role", a.role());
        out.put("workspace", Map.of("id", a.spaceId(), "name", a.workspaceName()));
        return out;
    }

    Object contexts(Actor a) throws Exception {
        return db.read(
                c ->
                        Map.of(
                                "platformAdmin",
                                a.platformAdmin(),
                                "currentWorkspaceId",
                                a.spaceId(),
                                "items",
                                rows(c, CONTEXT + " AND u.id=? ORDER BY t.name,s.name", a.userId())
                                        .stream()
                                        .map(Accounts::context)
                                        .toList()));
    }

    static Object context(Map<String, Object> r) {
        return Map.of(
                "workspaceId",
                text(r, "space_id"),
                "workspaceName",
                text(r, "space_name"),
                "workspaceRole",
                text(r, "space_role"),
                "tenantId",
                text(r, "tenant_id"),
                "tenantName",
                text(r, "tenant_name"),
                "tenantRole",
                text(r, "tenant_role"),
                "legacyUnassigned",
                false,
                "isDefaultWorkspace",
                yes(r, "is_default"));
    }

    Login switchSpace(Actor a, String space) throws Exception {
        return db.tx(
                c -> {
                    WorkspaceScope.lockSession(c, a);
                    var r =
                            one(
                                    c,
                                    CONTEXT + " AND u.id=? AND s.id=? FOR UPDATE",
                                    a.userId(),
                                    space);
                    if (r == null) throw fail(403, "WORKSPACE_FORBIDDEN");
                    String device = AccountSecurity.activeDevice(c, a);
                    audit(c, a, "session.workspace_switched", space);
                    AccountSecurity.revokeToken(c, a.userId(), a.sessionHash(), "switch_space");
                    return session(c, r, device);
                });
    }

    public void logout(Actor a) throws Exception {
        db.tx(
                c -> {
                    AccountSecurity.revokeToken(c, a.userId(), a.sessionHash(), "logout");
                    audit(c, a, "session.logout", a.userId());
                    return null;
                });
    }

    void rename(Actor a, JsonNode body) throws Exception {
        fields(body, "displayName");
        String name = required(body, "displayName", 120);
        db.tx(
                c -> {
                    WorkspaceScope.lockSession(c, a);
                    update(
                            c,
                            "UPDATE studio_iam_user_view SET display_name=? WHERE id=?",
                            name,
                            a.userId());
                    audit(c, a, "profile.updated", a.userId());
                    return null;
                });
    }

    Login password(Actor a, JsonNode body) throws Exception {
        fields(body, "currentPassword", "newPassword", "confirmPassword");
        String old = secret(body, "currentPassword", 128), next = secret(body, "newPassword", 128);
        Passwords.validate(next);
        if (!next.equals(body.path("confirmPassword").asText()) || next.equals(old))
            throw fail(400, "PASSWORD_CONFIRMATION");
        rate("password:" + a.userId(), 5);
        var user =
                db.read(
                        c ->
                                one(
                                        c,
                                        "SELECT password_hash FROM studio_iam_user_view WHERE id=?",
                                        a.userId()));
        if (!Passwords.verify(text(user, "password_hash"), old))
            throw fail(400, "PASSWORD_INVALID");
        String hashed = Passwords.hash(next);
        return db.tx(
                c -> {
                    var ctx = WorkspaceScope.lockSession(c, a);
                    var locked =
                            one(
                                    c,
                                    "SELECT password_hash FROM studio_iam_user_view WHERE id=? FOR"
                                            + " UPDATE",
                                    a.userId());
                    if (!text(locked, "password_hash").equals(text(user, "password_hash")))
                        throw fail(409, "PASSWORD_CHANGED");
                    String device = AccountSecurity.activeDevice(c, a);
                    update(
                            c,
                            "UPDATE studio_auth_credential SET password_hash=? WHERE"
                                    + " user_id=? AND credential_type='password'",
                            hashed,
                            a.userId());
                    AccountSecurity.passwordChanged(c, a.userId());
                    audit(c, a, "password.changed", a.userId());
                    return session(c, ctx, device);
                });
    }

    /** Explicit initialization only; never called by ordinary server startup. */
    public Map<String, String> bootstrap(String phone, String password, String displayName)
            throws Exception {
        Passwords.validate(password);
        String normalized = phone(phone), hash = Passwords.hash(password);
        return db.tx(
                c -> {
                    if (one(c, "SELECT id FROM studio_iam_user_view WHERE phone=?", normalized)
                            != null) throw fail(409, "ACCOUNT_EXISTS");
                    String u = id(), t = id(), s = id();
                    long now = System.currentTimeMillis();
                    db.schema.createAccount(c, u, normalized, hash, displayName, true, now);
                    update(
                            c,
                            "INSERT INTO studio_org_tenant_view"
                                + " (id,name,enabled,revision,created_at) VALUES (?,?,TRUE,1,?)",
                            t,
                            "隔离测试租户",
                            now);
                    update(
                            c,
                            "INSERT INTO studio_org_space_view"
                                    + " (id,tenant_id,name,is_default,enabled,created_at) VALUES"
                                    + " (?,?,?,TRUE,TRUE,?)",
                            s,
                            t,
                            "默认空间",
                            now);
                    update(
                            c,
                            "INSERT INTO studio_org_tenant_member_view"
                                + " (tenant_id,user_id,role,enabled) VALUES (?,?,'admin',TRUE)",
                            t,
                            u);
                    update(
                            c,
                            "INSERT INTO studio_org_space_member_view"
                                + " (space_id,user_id,role,enabled) VALUES (?,?,'admin',TRUE)",
                            s,
                            u);
                    OrgHistory.bootstrap(c, t, s, u);
                    return Map.of("userId", u, "tenantId", t, "workspaceId", s);
                });
    }
}
