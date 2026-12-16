package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

class OrgHistoryTest {
    private final Accounts.Actor admin =
            new Accounts.Actor(
                    "operator",
                    "first",
                    "initial",
                    "admin",
                    "admin",
                    true,
                    Passwords.digest("synthetic-operator"),
                    "",
                    "",
                    "");
    private Jdbc db;
    private Tenants tenants;

    @BeforeEach
    void setup() throws Exception {
        var pool = new JdbcDataSource();
        pool.setURL("jdbc:h2:mem:" + id() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(pool, PlatformSchema.CURRENT);
        tenants = new Tenants(db);
        db.tx(
                c -> {
                    ProjectionFixture.install(c);
                    db.schema.createAccount(c, "operator", "a", "unused", "A", true, 1);
                    db.schema.createAccount(c, "delegate", "b", "unused", "B", false, 1);
                    update(
                            c,
                            "INSERT INTO studio_org_tenant_view (id,name,created_at) VALUES"
                                    + " ('initial','原租户',1)");
                    update(
                            c,
                            "INSERT INTO studio_org_space_view"
                                    + " (id,tenant_id,name,is_default,created_at) VALUES"
                                    + " ('first','initial','原空间',TRUE,1)");
                    update(
                            c,
                            "INSERT INTO studio_org_tenant_member_view (tenant_id,user_id,role)"
                                    + " VALUES ('initial','operator','admin')");
                    update(
                            c,
                            "INSERT INTO studio_org_space_member_view (space_id,user_id,role)"
                                    + " VALUES ('first','operator','admin')");
                    long now = System.currentTimeMillis();
                    update(
                            c,
                            "INSERT INTO studio_auth_session_view"
                                    + " (token_hash,user_id,space_id,expires_at,last_seen)"
                                    + " VALUES (?,'operator','first',?,?)",
                            admin.sessionHash(),
                            now + 3600000,
                            now);
                    return null;
                });
    }

    private List<Map<String, Object>> records(String sql) throws Exception {
        return db.read(c -> rows(c, sql));
    }

    @Test
    void baselineDoesNotInventPriorStateOrAnActor() throws Exception {
        db.tx(
                c -> {
                    OrgHistory.baseline(c);
                    return null;
                });
        var rows =
                records(
                        "SELECT"
                            + " actor_id,operation_id,old_role,is_old_enabled,new_role,is_new_enabled"
                            + " FROM studio_org_member_log WHERE action_code='baseline'");
        assertEquals(2, rows.size());
        for (var row : rows) {
            for (String field : List.of("actor_id", "operation_id", "old_role", "is_old_enabled"))
                assertNull(row.get(field));
            assertEquals("admin", text(row, "new_role"));
            assertTrue(yes(row, "is_new_enabled"));
        }
        assertEquals(
                2,
                records("SELECT id FROM studio_org_change_log WHERE action_code='baseline'")
                        .size());
    }

    @Test
    void newTenantAndItsDefaultMembershipsShareOneActualTargetAndOperation() throws Exception {
        var input = node(Map.of("name", "客户", "adminUserId", "delegate"));
        var created = node(tenants.createTenant(admin, input, "one"));
        assertEquals(created, node(tenants.createTenant(admin, input, "one")));
        var members =
                records(
                        "SELECT tenant_id,space_id,user_id,actor_id,new_role,operation_id"
                                + " FROM studio_org_member_log ORDER BY id");
        assertEquals(2, members.size());
        var units = records("SELECT operation_id FROM studio_org_change_log ORDER BY id");
        assertEquals(2, units.size());
        String operation = text(members.get(0), "operation_id");
        assertFalse(operation.isBlank());
        assertNull(members.get(0).get("space_id"));
        assertEquals(created.path("workspaceId").asText(), text(members.get(1), "space_id"));
        for (var member : members) {
            assertEquals(operation, text(member, "operation_id"));
            assertEquals(created.path("id").asText(), text(member, "tenant_id"));
            assertEquals("operator", text(member, "actor_id"));
            assertEquals("delegate", text(member, "user_id"));
            assertEquals("admin", text(member, "new_role"));
        }
        for (var unit : units) assertEquals(operation, text(unit, "operation_id"));
    }

    @Test
    void renameAndRollbackRecordOnlyCommittedEffects() throws Exception {
        var space = node(tenants.createSpace(admin, "initial", node(Map.of("name", "原名")), "new"));
        String id = space.path("id").asText();
        for (int i = 0; i < 2; i++)
            tenants.rename(admin, "initial", id, node(Map.of("name", "新名")));
        var changes =
                records(
                        "SELECT space_id,old_name,new_name FROM studio_org_change_log"
                                + " WHERE action_code='space_renamed'");
        assertEquals(1, changes.size());
        assertEquals(id, text(changes.get(0), "space_id"));
        assertEquals("原名", text(changes.get(0), "old_name"));
        assertEquals("新名", text(changes.get(0), "new_name"));
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        db.tx(
                                c -> {
                                    update(
                                            c,
                                            "UPDATE studio_org_space_view SET name='未提交' WHERE"
                                                + " id=?",
                                            id);
                                    new OrgHistory(c, "operator", "initial")
                                            .unit(id, "space_renamed", "新名", "未提交");
                                    throw fail(409, "SIMULATED_CONFLICT");
                                }));
        assertEquals(2, records("SELECT id FROM studio_org_change_log").size());
        assertTrue(records("SELECT id FROM studio_org_space_view WHERE name='未提交'").isEmpty());
    }

    @Test
    void roleAndStatusDeltasPreserveBothValuesAndSkipUnchangedMemberships() throws Exception {
        db.tx(
                c -> {
                    OrgHistory.bootstrap(c, "initial", "first", "operator");
                    var history = new OrgHistory(c, "operator", "initial");
                    var old = Map.<String, Object>of("role", "member", "enabled", 1);
                    history.changed(null, "delegate", old, "member", true);
                    history.changed(null, "delegate", old, "admin", true);
                    history.changed("first", "delegate", old, "admin", false);
                    return null;
                });
        var changes =
                records(
                        "SELECT action_code,old_role,new_role,is_old_enabled,is_new_enabled FROM"
                                + " studio_org_member_log WHERE actor_id='operator' ORDER BY id");
        assertEquals(2, changes.size());
        assertEquals("role_changed", text(changes.get(0), "action_code"));
        assertEquals("disabled", text(changes.get(1), "action_code"));
        assertEquals("member", text(changes.get(1), "old_role"));
        assertEquals("admin", text(changes.get(1), "new_role"));
        assertTrue(yes(changes.get(1), "is_old_enabled"));
        assertFalse(yes(changes.get(1), "is_new_enabled"));
    }

    @Test
    void tenantRoleChangeAddsMissingDefaultSpaceAndRevokesOnlyItsOwnSessions() throws Exception {
        db.tx(
                c -> {
                    update(
                            c,
                            "INSERT INTO studio_org_tenant_member_view (tenant_id,user_id,role)"
                                    + " VALUES ('initial','delegate','member')");
                    for (String scope : List.of("first", "another"))
                        update(
                                c,
                                "INSERT INTO studio_auth_session"
                                    + " (token_hash,user_id,space_id,expires_at,last_seen) VALUES"
                                    + " (?,'delegate',?,100,1)",
                                scope.equals("first") ? "inside" : "outside",
                                scope);
                    return null;
                });
        tenants.setMember(
                admin, "initial", null, "delegate", node(Map.of("role", "admin", "enabled", true)));
        var history =
                records(
                        "SELECT operation_id,action_code,space_id,new_role"
                                + " FROM studio_org_member_log ORDER BY id");
        assertEquals(2, history.size());
        assertEquals("role_changed", text(history.get(0), "action_code"));
        assertEquals("default_join", text(history.get(1), "action_code"));
        assertEquals("member", text(history.get(1), "new_role"));
        assertEquals("first", text(history.get(1), "space_id"));
        assertEquals(text(history.get(0), "operation_id"), text(history.get(1), "operation_id"));
        var revoked =
                records(
                        "SELECT space_id,revoked_by,revoke_reason FROM studio_auth_session WHERE"
                                + " is_revoked=1");
        assertEquals(1, revoked.size());
        assertEquals("first", text(revoked.get(0), "space_id"));
        assertEquals("operator", text(revoked.get(0), "revoked_by"));
        assertEquals("membership_changed", text(revoked.get(0), "revoke_reason"));
    }

    @Test
    void deviceActionsRequireSameSpaceAndAnActiveCallerSession() throws Exception {
        var security = new AccountSecurity(db);
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_auth_session SET space_id='other',device_id='device'"
                                    + " WHERE token_hash=?",
                                admin.sessionHash()));
        var wrongSpace =
                assertThrows(
                        ConfigurationStore.Failure.class,
                        () -> db.tx(c -> AccountSecurity.activeDevice(c, admin)));
        assertEquals(401, wrongSpace.status);
        db.tx(c -> update(c, "UPDATE studio_auth_session SET space_id='first'"));
        assertEquals("device", db.tx(c -> AccountSecurity.activeDevice(c, admin)));
        String id = text(records("SELECT id FROM studio_auth_session").get(0), "id");
        db.tx(c -> update(c, "UPDATE studio_auth_session_view SET revoked=TRUE"));
        var expired =
                assertThrows(ConfigurationStore.Failure.class, () -> security.revoke(admin, id));
        assertEquals(401, expired.status);
        assertEquals(
                1,
                records(
                                "SELECT id FROM studio_auth_session WHERE is_revoked=1"
                                        + " AND revoked_by IS NULL AND revoke_reason IS NULL")
                        .size());
    }

    @Test
    void platformGrantUsesCurrentAuthorityAndPreservesBooleanContract() throws Exception {
        var summary = node(tenants.listTenants(admin)).at("/items/0");
        assertTrue(summary.path("enabled").isBoolean());
        assertEquals("1970-01-01T00:00:00.001Z", summary.path("createdAt").asText());
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_iam_user_view SET platform_admin=FALSE WHERE"
                                    + " id='operator'"));
        assertThrows(ConfigurationStore.Failure.class, () -> tenants.listTenants(admin));
    }
}
