package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.Map;

class AuthorizationBoundaryTest {
    private Jdbc db;
    private Accounts accounts;
    private Tenants tenants;
    private Accounts.Actor owner, member;

    @BeforeEach
    void setup() throws Exception {
        var pool = new JdbcDataSource();
        pool.setURL("jdbc:h2:mem:" + id() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(pool, PlatformSchema.CURRENT);
        db.tx(
                c -> {
                    ProjectionFixture.install(c);
                    db.schema.createAccount(c, "owner", "a", "unused", "A", true, 1);
                    db.schema.createAccount(c, "user", "b", "unused", "B", false, 1);
                    db.schema.createAccount(c, "third", "c", "unused", "C", false, 1);
                    String tenantInsert =
                            "INSERT INTO studio_org_tenant_view (id,name,created_at) VALUES"
                                + " (?,?,1)";
                    update(c, tenantInsert, "east", "East");
                    update(c, tenantInsert, "west", "West");
                    String spaceInsert =
                            "INSERT INTO studio_org_space_view"
                                + " (id,tenant_id,name,is_default,created_at) VALUES (?,?,?,?,1)";
                    update(c, spaceInsert, "one", "east", "One", true);
                    update(c, spaceInsert, "two", "east", "Two", false);
                    update(c, spaceInsert, "three", "west", "Three", true);
                    for (String[] member :
                            new String[][] {
                                {"east", "owner", "admin"}, {"east", "user", "member"},
                                {"west", "user", "admin"}, {"west", "third", "member"}
                            }) {
                        update(
                                c,
                                "INSERT INTO studio_org_tenant_member_view (tenant_id,user_id,role)"
                                        + " VALUES (?,?,?)",
                                (Object[]) member);
                    }
                    for (String[] member :
                            new String[][] {
                                {"one", "owner", "admin"}, {"one", "user", "member"},
                                {"two", "owner", "admin"}, {"two", "user", "member"},
                                {"three", "user", "admin"}, {"three", "third", "member"}
                            }) {
                        update(
                                c,
                                "INSERT INTO studio_org_space_member_view (space_id,user_id,role)"
                                        + " VALUES (?,?,?)",
                                (Object[]) member);
                    }
                    return null;
                });
        tenants = new Tenants(db);
        accounts = new Accounts(db, true);
        owner = accounts.authenticate(issue("owner", "one"));
        member = accounts.authenticate(issue("user", "one"));
    }

    private String issue(String user, String space) throws Exception {
        String token = Passwords.token();
        long now = System.currentTimeMillis();
        db.tx(
                c ->
                        update(
                                c,
                                "INSERT INTO studio_auth_session_view"
                                    + " (token_hash,user_id,space_id,expires_at,last_seen) VALUES"
                                    + " (?,?,?,?,?)",
                                Passwords.digest(token),
                                user,
                                space,
                                now + 3600000,
                                now));
        return token;
    }

    private static JsonNode role(String role, boolean enabled) {
        return node(Map.of("role", role, "enabled", enabled));
    }

    private static void denied(int status, String code, Executable call) {
        var failure = assertThrows(Failure.class, call);
        assertEquals(status, failure.status);
        assertEquals(code, failure.getMessage());
    }

    private String memberRole(String space, String user) throws Exception {
        return db.read(
                c ->
                        text(
                                one(
                                        c,
                                        "SELECT role FROM studio_org_space_member_view WHERE"
                                            + " space_id=? AND user_id=?",
                                        space,
                                        user),
                                "role"));
    }

    @Test
    void logoutBetweenAuthenticationAndMutationPreventsAllSessionReuse() throws Exception {
        accounts.logout(owner);
        denied(401, "UNAUTHENTICATED", () -> accounts.switchSpace(owner, "two"));
        denied(
                401,
                "UNAUTHENTICATED",
                () -> accounts.rename(owner, node(Map.of("displayName", "Changed"))));
        denied(
                401,
                "UNAUTHENTICATED",
                () -> tenants.createSpace(owner, "east", node(Map.of("name", "Four")), "key"));
        denied(
                401,
                "UNAUTHENTICATED",
                () ->
                        tenants.createTenant(
                                owner, node(Map.of("name", "Four", "adminUserId", "user")), "key"));
        denied(
                401,
                "UNAUTHENTICATED",
                () -> tenants.setMember(owner, "east", null, "user", role("admin", true)));
        assertTrue(
                db.read(
                                c ->
                                        rows(
                                                c,
                                                "SELECT user_id FROM studio_auth_session_view WHERE"
                                                        + " user_id='owner' AND revoked=FALSE"))
                        .isEmpty());
        var audit = db.read(c -> rows(c, "SELECT action,user_id FROM studio_iam_audit_view"));
        assertEquals(1, audit.size());
        assertEquals("session.logout", text(audit.get(0), "action"));
        assertEquals(owner.userId(), text(audit.get(0), "user_id"));
    }

    @Test
    void expiryIdleAndChangedContextInvalidatePriorAuthority() throws Exception {
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_auth_session_view SET last_seen=1 WHERE"
                                        + " user_id='owner'"));
        denied(401, "UNAUTHENTICATED", () -> accounts.switchSpace(owner, "two"));
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_auth_session_view SET expires_at=1 WHERE"
                                        + " user_id='user'"));
        denied(401, "UNAUTHENTICATED", () -> accounts.switchSpace(member, "three"));
        var active = accounts.authenticate(issue("owner", "one"));
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_auth_session_view SET space_id='two' WHERE"
                                        + " user_id='owner'"));
        denied(
                401,
                "UNAUTHENTICATED",
                () -> tenants.revokeSessions(active, node(Map.of("userId", "user"))));
    }

    @Test
    void administratorClaimsDoNotOutliveDatabaseRoleChanges() throws Exception {
        db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_iam_user_view SET platform_admin=FALSE WHERE"
                                + " id='owner'");
                    update(
                            c,
                            "UPDATE studio_org_tenant_member_view SET role='member' WHERE"
                                    + " user_id='owner'");
                    update(
                            c,
                            "UPDATE studio_org_space_member_view SET role='member' WHERE"
                                    + " user_id='owner'");
                    return null;
                });
        denied(
                403,
                "PLATFORM_ADMIN_REQUIRED",
                () ->
                        tenants.createTenant(
                                owner, node(Map.of("name", "Four", "adminUserId", "user")), "key"));
        denied(
                403,
                "TENANT_FORBIDDEN",
                () -> tenants.setMember(owner, "east", null, "user", role("admin", true)));
        denied(
                403,
                "SPACE_ADMIN_REQUIRED",
                () -> tenants.setMember(owner, "east", "one", "user", role("admin", true)));
        denied(403, "TENANT_FORBIDDEN", () -> tenants.createUser(member, node(Map.of())));
        assertEquals("member", memberRole("one", "user"));
    }

    @Test
    void selfServiceDoesNotGrantOtherSpacesOrTenants() throws Exception {
        var created =
                node(tenants.createSpace(member, "east", node(Map.of("name", "Four")), "key"));
        assertEquals("admin", memberRole(created.path("id").asText(), "user"));
        denied(
                403,
                "SPACE_ADMIN_REQUIRED",
                () -> tenants.setMember(member, "east", "two", "user", role("admin", true)));
        denied(
                403,
                "TENANT_FORBIDDEN",
                () -> tenants.setMember(owner, "west", null, "third", role("admin", true)));
        denied(
                404,
                "SPACE_NOT_FOUND",
                () -> tenants.setMember(owner, "east", "three", "user", role("member", true)));
        denied(
                404,
                "TENANT_MEMBER_NOT_FOUND",
                () -> tenants.setMember(owner, "east", "one", "third", role("admin", true)));
        assertEquals("member", memberRole("two", "user"));
        assertEquals("admin", memberRole("three", "user"));
    }

    @Test
    void suspendedAccountsAndInactiveMembersCannotCountAsBackupAdmins() throws Exception {
        db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_org_tenant_member_view SET role='admin' WHERE"
                                + " tenant_id='east' AND user_id='user'");
                    update(
                            c,
                            "UPDATE studio_org_space_member_view SET role='admin' WHERE"
                                + " space_id='one' AND user_id='user'");
                    update(c, "UPDATE studio_iam_user_view SET disabled=TRUE WHERE id='user'");
                    return null;
                });
        denied(
                404,
                "TENANT_MEMBER_NOT_FOUND",
                () -> tenants.setMember(owner, "east", "two", "user", role("admin", true)));
        denied(
                409,
                "LAST_ADMIN_REQUIRED",
                () -> tenants.setMember(owner, "east", null, "owner", role("member", true)));
        denied(
                409,
                "LAST_ADMIN_REQUIRED",
                () -> tenants.setMember(owner, "east", "one", "owner", role("member", true)));
        db.tx(
                c -> {
                    update(c, "UPDATE studio_iam_user_view SET disabled=FALSE WHERE id='user'");
                    update(
                            c,
                            "UPDATE studio_org_tenant_member_view SET enabled=FALSE WHERE"
                                    + " tenant_id='east' AND user_id='user'");
                    return null;
                });
        denied(
                409,
                "LAST_ADMIN_REQUIRED",
                () -> tenants.setMember(owner, "east", "one", "owner", role("member", true)));
        tenants.setMember(owner, "east", null, "user", role("member", true));
        assertEquals("member", memberRole("one", "user"));
    }

    @Test
    void membershipPromotionRevokesOnlyAffectedSessionsAndReentryRequiresFreshGrants()
            throws Exception {
        String other = issue("user", "two"), outside = issue("user", "three");
        tenants.setMember(owner, "east", "one", "user", role("admin", true));
        denied(401, "UNAUTHENTICATED", () -> accounts.switchSpace(member, "three"));
        assertNotNull(accounts.authenticate(other));
        assertNotNull(accounts.authenticate(outside));
        assertEquals("admin", memberRole("one", "user"));
        tenants.setMember(owner, "east", null, "user", role("member", false));
        tenants.setMember(owner, "east", null, "user", role("member", true));
        assertEquals("member", memberRole("one", "user"));
        assertEquals("admin", memberRole("three", "user"));
        assertNull(accounts.authenticate(other));
        assertNotNull(accounts.authenticate(outside));
    }

    @Test
    void soleSpaceOwnerMustTransferBeforeTenantMembershipIsDisabled() throws Exception {
        var created =
                node(tenants.createSpace(member, "east", node(Map.of("name", "Four")), "key"));
        String space = created.path("id").asText();
        denied(
                409,
                "LAST_ADMIN_REQUIRED",
                () -> tenants.setMember(owner, "east", null, "user", role("member", false)));
        assertEquals("admin", memberRole(space, "user"));
        tenants.setMember(owner, "east", space, "owner", role("admin", true));
        var fresh = accounts.authenticate(issue("owner", "one"));
        tenants.setMember(fresh, "east", null, "user", role("member", false));
        assertEquals("member", memberRole(space, "user"));
    }
}
