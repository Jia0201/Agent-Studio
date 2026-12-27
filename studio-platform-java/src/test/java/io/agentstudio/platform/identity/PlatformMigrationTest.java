package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.migration.PlatformBaseline;
import io.agentstudio.platform.compilation.CompiledSnapshots;
import io.agentstudio.platform.persistence.*;
import io.agentstudio.platform.persistence.shard.ModelEventShards;
import io.agentstudio.platform.resources.Resources;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * No production connection fallback. Provision fresh, random fixture catalogs only. Remote hosts
 * require TLS and explicit opt-in.
 */
public class PlatformMigrationTest {
    private static String file(String name) throws Exception {
        try (var source = PlatformMigrationTest.class.getResourceAsStream("/db/" + name)) {
            return new String(
                    Objects.requireNonNull(source).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void mappedColumnsAndRoleContract() throws Exception {
        var ddl =
                file("platform/schema.sql")
                        + "\n"
                        + file("platform/organization.sql")
                        + "\n"
                        + file("platform/model-attempt.sql")
                        + "\n"
                        + file("platform/values.sql")
                        + "\n"
                        + file("platform/resource-details.sql")
                        + "\n"
                        + file("platform/compiled.sql")
                        + "\n"
                        + file("platform/agent-builder.sql")
                        + "\n"
                        + file("platform/user-model-defaults.sql");
        var tables = ddl.lines().filter(line -> line.startsWith("CREATE TABLE ")).count();
        assertEquals(
                tables,
                ddl.lines()
                        .filter(line -> line.contains("id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键'"))
                        .count());
        assertEquals(
                tables,
                ddl.lines().filter(line -> line.contains("create_time DATETIME(3)")).count());
        assertEquals(
                tables,
                ddl.lines().filter(line -> line.contains("update_time DATETIME(3)")).count());
        assertEquals(
                tables,
                ddl.lines().filter(line -> line.contains("CONSTRAINT pk_id PRIMARY KEY")).count());
        assertFalse(ddl.contains("DROP "));
        assertFalse(ddl.contains("AUTO_INCREMENT"));
        assertFalse(ddl.lines().anyMatch(line -> line.matches(" +[a-z_]+_json +[A-Z]+.*")));
        assertEquals(69, tables);
        assertEquals(29, ddl.lines().filter(line -> line.contains(" VIEW ")).count());
        var sql = PlatformBaseline.ddl("studio_fixture");
        assertTrue(sql.contains("CREATE TABLE studio_skill_detail ("));
        assertFalse(sql.contains("skill_type"));
        assertTrue(sql.startsWith("CREATE DATABASE studio_fixture "));
        assertTrue(sql.contains("CREATE DATABASE studio_fixture_evt1 "));
        assertFalse(sql.contains("IF NOT EXISTS"));
        assertFalse(sql.contains("DROP "));
        assertTrue(sql.indexOf("INSERT INTO studio_schema_check") > sql.lastIndexOf("CREATE TABLE"));
        assertThrows(IllegalArgumentException.class, () -> PlatformBaseline.ddl("bad;sql"));
        var schema = new ContractValidator("iam-role.v1.schema.json");
        var role = role("space", List.of("menu.prompts", "prompt.edit"), List.of("prompt-a"));
        assertTrue(schema.valid(role));
        assertFalse(schema.valid(role.deepCopy().put("scope", "tenant")));
        assertFalse(schema.valid(role.deepCopy().put("tenantId", "other")));
        assertFalse(schema.valid(role("space", List.of("prompt.edit"), List.of())));
        assertFalse(schema.valid(role("space", List.of("platform.tenants.read"), List.of())));
    }

    private static ObjectNode role(String scope, List<String> permissions, List<String> resources) {
        return (ObjectNode)
                node(
                        Map.of(
                                "scope",
                                scope,
                                "name",
                                "审阅",
                                "permissions",
                                permissions,
                                "resourceIds",
                                resources));
    }

    static HikariDataSource pool(String catalog) {
        int port = Integer.parseInt(System.getenv("STUDIO_FIXTURE_MYSQL_PORT"));
        if (port < 1024 || port > 65535) throw new IllegalArgumentException();
        var config = new HikariConfig();
        String host = System.getenv().getOrDefault("STUDIO_FIXTURE_MYSQL_HOST", "127.0.0.1");
        if (!host.matches("[0-9.]{7,15}")) throw new IllegalArgumentException();
        if (!catalog.isEmpty() && !catalog.matches("studio_fixture_[0-9a-f]{32}_(old|new)"))
            throw new IllegalArgumentException();
        config.setJdbcUrl(
                "jdbc:mysql://"
                        + host
                        + ":"
                        + port
                        + "/"
                        + catalog
                        + "?sslMode=REQUIRED&characterEncoding=UTF-8&rewriteBatchedStatements=true&useLocalSessionState=true&connectTimeout=6000&socketTimeout=30000");
        config.setUsername(Objects.requireNonNull(System.getenv("STUDIO_FIXTURE_MYSQL_USER")));
        config.setPassword(Objects.requireNonNull(System.getenv("STUDIO_FIXTURE_MYSQL_PASSWORD")));
        config.setMaximumPoolSize(3);
        return new HikariDataSource(config);
    }

    private static Accounts.Login login(Accounts accounts, String phone, String password)
            throws Exception {
        Accounts.Challenge ch;
        try (var timing = JdbcTiming.begin()) {
            ch = accounts.captcha(null, null, "local");
            assertEquals(1, timing.borrows());
        }
        var body = node(Map.of("phone", phone, "password", password,
                "challengeId", ch.id(), "captcha", "T3ST"));
        try (var timing = JdbcTiming.begin()) {
            var login = accounts.login(body, ch.id(), ch.browser(), null, "local");
            assertEquals(2, timing.borrows());
            return login;
        }
    }

    private static long count(Jdbc db, String source) throws Exception {
        return db.read(c -> number(one(c, "SELECT COUNT(*) AS n FROM " + source), "n"));
    }

    /** Exercise both upgrade phases only in the newly provisioned, empty fixture. */
    private static void verifySkillSchemaTransitions(HikariDataSource pool) throws Exception {
        String scripts = "platform/skill-unification/";
        try (var c = pool.getConnection(); var statement = c.createStatement()) {
            assertTrue(c.getCatalog().matches("studio_fixture_[0-9a-f]{32}_new"));
            assertEquals(0, number(one(c, "SELECT COUNT(*) AS n FROM studio_skill_detail"), "n"));
            assertEquals(PlatformSchema.CURRENT, PlatformSchema.check(pool));
            statement.execute(file(scripts + "rollback-02.sql"));
            statement.execute(file(scripts + "rollback-01.sql"));
            assertEquals(PlatformSchema.LEGACY_SKILL_COLUMN, PlatformSchema.check(pool));
            statement.execute(file(scripts + "01-expand.sql"));
            assertEquals(PlatformSchema.CURRENT, PlatformSchema.check(pool));
            statement.execute(file(scripts + "02-contract.sql"));
            assertEquals(PlatformSchema.CURRENT, PlatformSchema.check(pool));
            assertNull(one(c, "SELECT column_name FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE() AND table_name='studio_skill_detail' "
                    + "AND column_name='skill_type'"));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "STUDIO_FIXTURE_MYSQL_PORT", matches = "[0-9]+")
    void mysqlBaselineAuthAndBusinessHistory() throws Exception {
        String target = "studio_fixture_" + id().replace("-", "") + "_new";
        try (var server = pool("");
                var c = server.getConnection();
                var stmt = c.createStatement()) {
            assertTrue(c.getMetaData().getDatabaseProductVersion().startsWith("8.0."));
            System.out.println("MySQL8 isolated exercise catalog=" + target);
            for (String sql : PlatformBaseline.ddl(target).split(";"))
                if (!sql.isBlank()) stmt.execute(sql);
        }
        try (var next = pool(target)) {
            verifySkillSchemaTransitions(next);
            var db = new Jdbc(next, PlatformSchema.check(next));
            try (var c = db.connection()) {
                ModelEventShards.check(c);
            }
            var accounts = new Accounts(db, true);
            String phone = "19900000601", password = Passwords.token();
            accounts.bootstrap(phone, password, "示例测试");
            var initial = login(accounts, phone, password);
            var a = initial.actor();
            var store = new ConfigurationStore(next);
            store.staticMcp((principal, agentId, pin) -> principal.equals(a.principal())
                    && pin.path("id").asText().equals("tool-A") && pin.path("revision").asText().equals("1"));
            var definition = (ObjectNode) AgentPublicationsTest.definition("历史 📝");
            var main = (ObjectNode) definition.at("/members/0");
            var sub = main.deepCopy().put("key", "sub");
            definition.withArray("members").add(sub);
            main.withArray("allowTargets").add("sub");
            main.withArray("skills").addObject().put("id", "skill-A").put("revision", "2");
            main.withArray("mcpBindings").addObject().put("id", "tool-A").put("revision", "1");
            main.putObject("model").put("id", "base").put("revision", "1");
            definition.putObject("execution")
                    .put("mode", "plan").put("collaboration", "supervisor").put("leader", "")
                    .put("maxIterations", 4).put("timeoutSeconds", 10).put("maxTokens", "")
                    .put("steps", 5).put("replans", 0).put("replan", false)
                    .put("showProgress", false).put("shareProgress", true)
                    .put("discussion", false).put("review", false).put("reassign", false)
                    .put("parallelism", "").put("rounds", "");
            var config = store.save(a.principal(), null, null, "first", definition);
            String agent = config.path("id").asText();
            var resources = new Resources(db, new byte[32], Set.of());
            var prompt =
                    resources.prompt(
                            a,
                            null,
                            node(
                                    Map.of(
                                            "name",
                                            "模板",
                                            "content",
                                            "合成内容",
                                            "supportedOperations",
                                            List.of("chat"))));
            String promptId = prompt.path("id").asText();
            var release =
                    new AgentPublications(
                                    store,
                                    resources,
                                    (p, s) -> AgentPublicationsTest.receipt(s))
                            .publish(
                                    a,
                                    agent,
                                    node(
                                            Map.of(
                                                    "expectedRevision",
                                                    1,
                                                    "expectedDeploymentRevision",
                                                    0)),
                                    "first");
            assertEquals(1, count(db, "studio_agent_config"));
            assertEquals(1, count(db, "studio_agent_delegation"));
            assertEquals(1, count(db, "studio_agent_strategy WHERE execution_mode='plan'"
                    + " AND max_steps=5 AND max_replans=0 AND is_replan_enabled=0 AND max_rounds IS NULL"));
            assertEquals(3, count(db, "studio_agent_binding"));
            assertEquals(a.userId(), accounts.authenticate(initial.token()).userId());
            accounts.rename(a, node(Map.of("displayName", "修改后")));
            var admin = login(accounts, phone, password);
            MigratedResourcesFixture.verify(db, admin.actor());
            verifyConcurrentSnapshot(db, admin.actor(), config);
            verifyRateBucket(db, accounts);
            assertEquals("修改后", admin.actor().displayName());
            assertEquals(definition, store.get(a.principal(), agent, 1L).path("definition"));
            var publish =
                    new AgentPublications(
                            store, resources, (p, s) -> AgentPublicationsTest.receipt(s));
            store.save(a.principal(), agent, 1L, "edit", AgentPublicationsTest.definition("下一版"));
            var input = node(Map.of("expectedRevision", 2, "expectedDeploymentRevision", 1));
            var second = publish.publish(a, agent, input, "next");
            publish.publish(a, agent, input, "next");
            publish.rollback(
                    a,
                    second.at("/deployment/id").asText(),
                    node(
                            Map.of(
                                    "releaseId",
                                    release.at("/release/id").asText(),
                                    "expectedRevision",
                                    2)),
                    "restore");
            assertEquals(3, count(db, "studio_agent_deploy_log"));
            assertEquals(1, count(db, "studio_agent_deploy_log WHERE action_code='rollback'"));
            assertEquals(1, store.get(a.principal(), agent, 1L).path("revision").asInt());
            checkAccess(db, accounts, a, resources, promptId);
            checkSessions(db, accounts, admin, phone, password);
            http(accounts, resources, store);
            AgentCreationFlowTest.exercise(db);
        }
    }

    private static void checkAccess(
            Jdbc db, Accounts accounts, Accounts.Actor a, Resources resources, String prompt)
            throws Exception {
        var roles = new RoleAccess(db);
        var tenants = new Tenants(db);
        String phone = "19900000602", password = Passwords.token();
        tenants.createUser(a, node(Map.of("phone", phone, "password", password, "role", "member")));
        var member = login(accounts, phone, password).actor();
        var other = accounts.bootstrap("19900000603", Passwords.token(), "其他租户");
        var input =
                role(
                        "space",
                        List.of("menu.prompts", "prompt.edit", "space.members.read"),
                        List.of(prompt));
        assertThrows(ConfigurationStore.Failure.class, () -> roles.create(member, input));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> roles.create(a, role("space", List.of("prompt.edit"), List.of("invalid"))));
        String role = node(roles.create(a, input)).path("roleId").asText();
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> roles.change(a, "space", role, other.get("userId"), true));
        var edit = node(Map.of("expectedVersion", 1, "content", "经授权修改"));
        assertThrows(
                ConfigurationStore.Failure.class, () -> resources.prompt(member, prompt, edit));
        roles.change(a, "space", role, member.userId(), true);
        assertTrue(node(roles.mine(member)).path("customMenus").toString().contains("prompts"));
        assertEquals(
                "",
                node(tenants.members(member, a.tenantId(), a.spaceId(), false))
                        .at("/items/0/phone")
                        .asText());
        assertFalse(
                node(tenants.members(a, a.tenantId(), a.spaceId(), false))
                        .at("/items/0/phone")
                        .asText()
                        .isEmpty());
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> tenants.members(member, a.tenantId(), a.spaceId(), true));
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        tenants.members(
                                member, other.get("tenantId"), other.get("workspaceId"), false));
        resources.prompt(member, prompt, edit);
        roles.change(a, "space", role, member.userId(), false);
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        resources.prompt(
                                member,
                                prompt,
                                node(Map.of("expectedVersion", 2, "content", "无权"))));
        // Shared prompt deletion is independent of the revoked edit grant.
        assertTrue(node(resources.delete(member, "prompt", prompt)).path("ok").asBoolean());
        assertThrows(ConfigurationStore.Failure.class, () -> resources.get(a, "prompt", prompt));
        assertThrows(ConfigurationStore.Failure.class, () -> tenants.listTenants(member));
        for (String type : List.of("platform", "tenant")) {
            String code = type.equals("tenant") ? "tenant.members.read" : "platform.tenants.read";
            String id =
                    node(roles.create(a, role(type, List.of(code), List.of())))
                            .path("roleId")
                            .asText();
            roles.change(a, type, id, member.userId(), true);
            if (type.equals("tenant")) tenants.members(member, a.tenantId(), null, false);
            else tenants.listTenants(member);
            roles.change(a, type, id, null, false);
            assertNotEquals(
                    id,
                    node(roles.create(a, role(type, List.of(code), List.of())))
                            .path("roleId")
                            .asText());
        }
        assertThrows(ConfigurationStore.Failure.class, () -> tenants.listTenants(member));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> tenants.members(member, a.tenantId(), null, false));
    }

    private static void http(Accounts accounts, Resources resources, ConfigurationStore store)
            throws Exception {
        String password = Passwords.token(), phone = "19900000604";
        accounts.bootstrap(phone, password, "本地测试");
        var client = new AccountsApiTest();
        var api =
                new io.agentstudio.platform.http.WorkbenchFixture(
                        accounts, resources, Set.of("http://127.0.0.1:5180"), false);
        try (var server =
                new io.agentstudio.platform.http.PlatformServer(
                        0, store, Map.of(), null, api.build())) {
            client.server = server;
            server.start();
            client.resetClient();
            assertEquals(401, client.call("GET", "/me/permissions", null).statusCode());
            client.login(phone, password);
            String base = "/iam/roles";
            var definition = role("tenant", List.of("menu.tenants"), List.of());
            assertEquals(403, client.call("POST", base, definition, false, null).statusCode());
            String id = client.ok(client.call("POST", base, definition)).path("roleId").asText();
            assertFalse(id.isBlank());
            assertEquals(
                    1, client.ok(client.call("GET", base + "/tenant", null)).path("roles").size());
            var me = client.ok(client.call("GET", "/auth/me", null));
            String grant = base + "/tenant/" + id + "/users/" + me.path("userId").asText();
            client.ok(client.call("PUT", grant, null));
            assertEquals(
                    "/spaces",
                    client.ok(client.call("GET", "/me/permissions", null))
                            .at("/customMenus/0")
                            .asText());
            client.ok(client.call("DELETE", grant, null));
            assertTrue(
                    client.ok(client.call("GET", "/me/permissions", null))
                            .path("customMenus")
                            .isEmpty());
            String session =
                    client.ok(client.call("GET", "/me/sessions", null))
                            .at("/items/0/session_id")
                            .asText();
            client.ok(client.call("DELETE", "/me/sessions/" + session, null));
            assertEquals(401, client.call("GET", "/auth/me", null).statusCode());
        }
    }

    private static void verifyRateBucket(Jdbc db, Accounts accounts) throws Exception {
        var key = "bucket-" + id();
        accounts.rate(key, 2);
        accounts.rate(key, 2);
        var rejected = assertThrows(ConfigurationStore.Failure.class, () -> accounts.rate(key, 2));
        assertEquals(429, rejected.status);
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_auth_rate SET rate_bucket=0 WHERE auth_rate_id=?",
                                Passwords.digest(key)));
        accounts.rate(key, 2);
    }

    private static void verifyConcurrentSnapshot(
            Jdbc db, Accounts.Actor actor, com.fasterxml.jackson.databind.JsonNode config)
            throws Exception {
        var snapshots = new CompiledSnapshots(db);
        var saved = config.deepCopy();
        String definition = "{\"revision\":1,\"usage\":null,\"temperature\":0}";
        String key = ConfigurationStore.hash("controlled-compile");
        var pin =
                node(Map.of(
                                "modelName",
                                "fixture",
                                "baseUrl",
                                "https://example.invalid/v1",
                                "credentialRef",
                                "TEST_MODEL",
                                "owner",
                                actor.principal()))
                        .toString();
        var fingerprint = ConfigurationStore.hash(pin);
        var pins = Map.of(fingerprint, pin);
        // Establish a consistent read before the independent writer commits.
        db.tx(
                c -> {
                    String query =
                            "SELECT definition_root_id AS body_json FROM studio_compiled_snapshot"
                                + " WHERE compilation_key=?";
                    assertNull(one(c, query, key));
                    snapshots.save(actor.principal(), saved, key, definition, pins);
                    var latest = one(c, query + " FOR UPDATE", key);
                    assertEquals(definition, text(latest, "body_json"));
                    return null;
                });
        long fields = count(db, "studio_value_node");
        snapshots.save(actor.principal(), saved, key, definition, pins);
        assertEquals(fields, count(db, "studio_value_node"));
        assertEquals(pin, snapshots.model(fingerprint));
        assertEquals(definition, snapshots.find(actor.principal(), saved, key).toString());
        assertNull(
                snapshots.find(
                        new io.agentstudio.platform.context.WorkspacePrincipal(
                                "foreign", "space", "other"),
                        saved,
                        key));
    }

    private static void checkSessions(
            Jdbc db, Accounts accounts, Accounts.Login login, String phone, String password)
            throws Exception {
        var security = new AccountSecurity(db);
        var sessions = node(security.sessions(login.actor())).path("items");
        assertFalse(sessions.toString().contains("token_hash"));
        assertEquals(2, sessions.size());
        String other =
                db.read(
                        c ->
                                text(
                                        one(
                                                c,
                                                "SELECT id FROM studio_auth_session WHERE"
                                                        + " user_id<>? LIMIT 1",
                                                login.actor().userId()),
                                        "id"));
        assertThrows(ConfigurationStore.Failure.class, () -> security.revoke(login.actor(), other));
        var changed = accounts.switchSpace(login.actor(), login.actor().spaceId());
        assertNull(accounts.authenticate(login.token()));
        assertNotNull(accounts.authenticate(changed.token()));
        var current = node(security.sessions(changed.actor())).path("items");
        for (var item : current)
            if (item.path("is_current").asInt() == 1) {
                assertFalse(item.path("device_id").asText("").isBlank());
                security.revoke(changed.actor(), item.path("session_id").asText());
            }
        assertNull(accounts.authenticate(changed.token()));
        for (int i = 0; i < 5; i++)
            assertThrows(
                    ConfigurationStore.Failure.class, () -> login(accounts, phone, "incorrect"));
        assertThrows(ConfigurationStore.Failure.class, () -> login(accounts, phone, password));
        assertEquals(1, count(db, "studio_auth_login_log WHERE result_code='locked'"));
        // Simulate advancing beyond both independent windows without weakening either policy.
        db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_auth_lock SET locked_until=0,window_start=0 WHERE"
                                    + " user_id=?",
                            login.actor().userId());
                    update(
                            c,
                            "UPDATE studio_auth_rate_view SET bucket=0 WHERE id=?",
                            Passwords.digest("login-phone:" + Accounts.phone(phone)));
                    return null;
                });
        var unlocked = login(accounts, phone, password);
        String next = Passwords.token();
        var rotated =
                accounts.password(
                        unlocked.actor(),
                        node(
                                Map.of(
                                        "currentPassword",
                                        password,
                                        "newPassword",
                                        next,
                                        "confirmPassword",
                                        next)));
        assertNotNull(accounts.authenticate(rotated.token()));
        assertNull(accounts.authenticate(unlocked.token()));
    }
}
