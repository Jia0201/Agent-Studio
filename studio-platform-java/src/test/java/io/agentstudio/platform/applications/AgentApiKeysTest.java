package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

class AgentApiKeysTest {
    @Test
    void authorizationReadsTheCurrentKeyAndMembershipTogether() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + id() + ";MODE=MySQL");
        try (var c = source.getConnection()) {
            ProjectionFixture.install(c);
            var db = new Jdbc(source);
            new Accounts(db, true).bootstrap("19900000842", Passwords.token(), "Key owner");
            var owner = Accounts.actor(one(c, Accounts.CONTEXT), "");
            var app = id();
            var apps = List.of(id(), app);
            for (var allowed : apps)
                update(c, "INSERT INTO studio_agent_app_view"
                        + " (tenant_id,workspace_id,agent_id,current_revision,created_by)"
                        + " VALUES (?,?,?,1,?)", owner.tenantId(), owner.spaceId(), allowed, owner.userId());
            var keys = new AgentApiKeys(new Resources(db, Passwords.random(32), Set.of()));
            var key = node(keys.create(owner, id(), node(Map.of(
                    "name", "Test", "applicationIds", apps, "expiresInDays", 7))));
            assertEquals(30, key.path("requestsPerSecond").intValue());
            String token = key.path("secret").asText(), keyId = key.path("id").asText();
            assertEquals(30, number(one(c, "SELECT api_key_requests_per_second FROM studio_res_item_view WHERE id=?",
                    keyId), "api_key_requests_per_second"));
            update(c, "UPDATE studio_res_item_view SET api_key_requests_per_second=NULL WHERE id=?", keyId);
            assertEquals(30, node(keys.list(owner, Map.of())).path("items").get(0).path("requestsPerSecond").intValue());

            AgentApiKeys.StreamGrant grant;
            try (var metrics = JdbcTiming.begin()) {
                grant = keys.authorizeStream(token, owner.spaceId(), app);
                var scope = grant.consumer();
                assertEquals(owner, scope.actor());
                assertEquals(keyId, scope.keyId());
                assertEquals(30, grant.requestsPerSecond());
                assertEquals(1, metrics.borrows());
                assertEquals(1, metrics.statements()); // No second read to hydrate the version.
            }
            assertEquals(owner, keys.authorize(token, owner.spaceId(), apps.get(0)).actor());
            try (var metrics = JdbcTiming.begin()) {
                keys.requireCurrent(grant);
                assertEquals(1, metrics.borrows());
                assertEquals(1, metrics.statements());
            }
            var expired = new AgentApiKeys.StreamGrant(grant.consumer(), grant.versionId(), java.time.Instant.EPOCH);
            assertEquals(401, assertThrows(Failure.class, () -> keys.requireCurrent(expired)).status);
            assertDenied(keys, token, owner.spaceId(), id());
            assertDenied(keys, token, owner.spaceId(), app + " ");
            assertDenied(keys, token, id(), app);
            update(c, "UPDATE studio_res_item_view SET tenant_id=? WHERE id=?", id(), keyId);
            assertDenied(keys, token, owner.spaceId(), app);
            update(c, "UPDATE studio_res_item_view SET tenant_id=? WHERE id=?", owner.tenantId(), keyId);
            update(c, "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE user_id=?", owner.userId());
            assertDenied(keys, token, owner.spaceId(), app);
            assertEquals(403, assertThrows(Failure.class, () -> keys.requireCurrent(grant)).status);
            String invalid = "asv2_" + keyId + "_" + Passwords.token();
            assertEquals(401, assertThrows(Failure.class,
                    () -> keys.authorize(invalid, owner.spaceId(), app)).status);
            update(c, "UPDATE studio_org_space_member_view SET enabled=TRUE WHERE user_id=?", owner.userId());
            keys.revoke(owner, keyId);
            assertEquals(401, assertThrows(Failure.class, () -> keys.requireCurrent(grant)).status);
            var revoked = assertThrows(Failure.class, () -> keys.authorize(token, owner.spaceId(), app));
            assertEquals(401, revoked.status);
            assertEquals("INVALID_API_KEY", revoked.getMessage());
        }
    }

    @Test
    void rateRevisionsApplyOnNextRequestAndKeepLiveStreamsUntilRevocation() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + id() + ";MODE=MySQL");
        try (var c = source.getConnection()) {
            ProjectionFixture.install(c);
            var db = new Jdbc(source);
            new Accounts(db, true).bootstrap("19900000842", Passwords.token(), "Key owner");
            var owner = Accounts.actor(one(c, Accounts.CONTEXT), "");
            for (var app : List.of("demo-order", "demo-service"))
                update(c, "INSERT INTO studio_agent_app_view"
                        + " (tenant_id,workspace_id,agent_id,current_revision,created_by)"
                        + " VALUES (?,?,?,1,?)", owner.tenantId(), owner.spaceId(), app, owner.userId());
            var keys = new AgentApiKeys(new Resources(db, Passwords.random(32), Set.of()));
            var creates = fixture("create");
            for (var invalid : creates.path("invalid"))
                assertEquals("INVALID_KEY_RATE_LIMIT", assertThrows(Failure.class,
                        () -> keys.create(owner, id(), invalid)).getMessage());
            assertTrue(node(keys.list(owner, Map.of())).path("items").isEmpty());
            var changes = fixture("limit");
            for (var input : creates.path("valid")) {
                String issuance = id();
                var created = keys.create(owner, issuance, input);
                var receipt = keys.receipt(owner, issuance, Map.of("operation", "create"));
                assertEquals(created.path("id"), receipt.path("id"));
                assertFalse(receipt.has("secret") || receipt.has("secretHash") || receipt.has("contentHash"));
                assertEquals("KEY_REQUEST_NOT_FOUND", assertThrows(Failure.class,
                        () -> keys.receipt(owner, issuance, Map.of("operation", "rate-limit"))).getMessage());
                var changed = input.deepCopy();
                ((com.fasterxml.jackson.databind.node.ObjectNode) changed).put("name", "Changed");
                assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(Failure.class,
                        () -> keys.create(owner, issuance, changed)).getMessage());
                String keyId = created.path("id").asText(), token = created.path("secret").asText();
                var grant = keys.authorizeStream(token, owner.spaceId(), "demo-order");
                assertEquals(input.path("requestsPerSecond").asInt(30), grant.requestsPerSecond());
                for (var invalid : changes.path("invalid"))
                    assertEquals("INVALID_KEY_RATE_LIMIT", assertThrows(Failure.class,
                            () -> keys.updateRate(owner, keyId, id(), invalid)).getMessage());
                var first = changes.path("valid").get(0);
                var second = changes.path("valid").get(1);
                String request = id();
                assertEquals("IDEMPOTENCY_KEY_REQUIRED", assertThrows(Failure.class,
                        () -> keys.updateRate(owner, keyId, null, first)).getMessage());
                var saved = keys.updateRate(owner, keyId, request, first);
                assertEquals(2, saved.path("revision").intValue());
                assertFalse(saved.has("secret") || saved.has("secretHash"));
                assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(Failure.class,
                        () -> keys.updateRate(owner, keyId, request, second)).getMessage());
                assertEquals("KEY_REVISION_CONFLICT", assertThrows(Failure.class,
                        () -> keys.updateRate(owner, keyId, id(), first)).getMessage());
                var middle = keys.authorizeStream(token, owner.spaceId(), "demo-order");
                assertEquals(30, middle.requestsPerSecond());
                keys.updateRate(owner, keyId, id(), second);
                assertEquals(100, keys.authorizeStream(token, owner.spaceId(), "demo-order").requestsPerSecond());
                assertEquals(receipt, keys.create(owner, issuance, input));
                assertEquals(3, keys.get(owner, keyId).path("revision").asInt());
                var replay = keys.updateRate(owner, keyId, request, first);
                assertEquals(replay, keys.receipt(owner, request, Map.of("operation", "rate-limit")));
                assertEquals(2, replay.path("revision").intValue());
                assertFalse(replay.has("secret") || replay.has("secretHash"));
                var stored = one(c, """
                        SELECT r.api_key_requests_per_second, COUNT(DISTINCT v.body_json) AS roots
                          FROM studio_res_item_view r JOIN studio_res_version_view v ON v.resource_id=r.id
                         WHERE r.id=? GROUP BY r.api_key_requests_per_second
                        """, keyId);
                assertEquals(100, number(stored, "api_key_requests_per_second"));
                assertEquals(1, number(stored, "roots"));
                assertNull(one(c, """
                        SELECT n.id FROM studio_value_node n JOIN studio_res_version_view v ON v.body_json=n.root_id
                        WHERE v.resource_id=? AND n.field_name='requestsPerSecond'
                        """, keyId));
                keys.requireCurrent(grant);
                keys.requireCurrent(middle);
                assertEquals(4, node(keys.revoke(owner, keyId)).path("revision").intValue());
                assertEquals(401, assertThrows(Failure.class, () -> keys.requireCurrent(grant)).status);
                assertEquals(401, assertThrows(Failure.class, () -> keys.requireCurrent(middle)).status);
                assertEquals("API_KEY_INACTIVE", assertThrows(Failure.class,
                        () -> keys.updateRate(owner, keyId, id(), first)).getMessage());
            }
        }
    }

    @Test
    void grantEditsPreserveTheCredentialAndKeepDeletedAndRevokedKeysInactive() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + id() + ";MODE=MySQL");
        try (var c = source.getConnection()) {
            ProjectionFixture.install(c);
            var db = new Jdbc(source);
            new Accounts(db, true).bootstrap("19900000842", Passwords.token(), "Key owner");
            var owner = Accounts.actor(one(c, Accounts.CONTEXT), "");
            for (var app : List.of("demo-order", "demo-service"))
                update(c, "INSERT INTO studio_agent_app_view"
                        + " (tenant_id,workspace_id,agent_id,current_revision,created_by)"
                        + " VALUES (?,?,?,1,?)", owner.tenantId(), owner.spaceId(), app, owner.userId());
            var resources = new Resources(db, Passwords.random(32), Set.of());
            var keys = new AgentApiKeys(resources);
            var created = keys.create(owner, id(), node(Map.of(
                    "name", "订单服务", "applicationIds", List.of("demo-order"), "expiresInDays", 7)));
            String keyId = created.path("id").asText(), token = created.path("secret").asText();
            var original = keys.authorizeStream(token, owner.spaceId(), "demo-order");
            var updates = fixture("update");
            for (var invalid : updates.path("invalid"))
                assertEquals(400, assertThrows(Failure.class,
                        () -> keys.update(owner, keyId, id(), invalid)).status);
            assertEquals(404, assertThrows(Failure.class, () -> keys.update(owner, keyId, id(),
                    node(Map.of("name", "Unauthorized", "applicationIds", List.of("foreign-app"),
                            "revision", 1, "requestsPerSecond", 30)))).status);
            assertEquals(1, keys.get(owner, keyId).path("revision").intValue());
            var limitOnly = keys.update(owner, keyId, id(), updates.at("/valid/0"));
            assertEquals(created.path("expiresAt"), limitOnly.path("expiresAt"));
            keys.requireCurrent(original);
            String request = id();
            var permanent = keys.update(owner, keyId, request, updates.at("/valid/1"));
            assertTrue(permanent.path("expiresAt").isNull());
            assertEquals("长期服务", permanent.path("name").asText());
            assertFalse(permanent.has("secret") || permanent.has("secretHash") || permanent.has("contentHash"));
            assertTrue(json(permanent).equals(json(keys.get(owner, keyId))));
            assertTrue(json(permanent).equals(json(keys.update(owner, keyId, request, updates.at("/valid/1")))));
            assertTrue(json(permanent).equals(json(keys.receipt(owner, request, Map.of("operation", "update")))));
            assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(Failure.class,
                    () -> keys.update(owner, keyId, request, updates.at("/valid/2"))).getMessage());
            assertEquals("KEY_REVISION_CONFLICT", assertThrows(Failure.class,
                    () -> keys.update(owner, keyId, id(), updates.at("/valid/1"))).getMessage());
            assertDenied(keys, token, owner.spaceId(), "demo-order");
            assertEquals(401, assertThrows(Failure.class, () -> keys.requireCurrent(original)).status);
            var grant = keys.authorizeStream(token, owner.spaceId(), "demo-service");
            keys.requireCurrent(grant);
            assertEquals(1, grant.requestsPerSecond());
            assertTrue(node(keys.list(owner, Map.of("status", "active"))).at("/items/0/expiresAt").isNull());
            assertEquals(0, node(keys.list(owner, Map.of("status", "expired"))).path("total").asInt());
            var finite = keys.update(owner, keyId, id(), updates.at("/valid/2"));
            assertTrue(finite.path("expiresAt").isTextual());
            var current = keys.authorizeStream(token, owner.spaceId(), "demo-order");
            assertEquals(30, current.requestsPerSecond());
            keys.delete(owner, keyId);
            assertEquals(401, assertThrows(Failure.class, () -> keys.requireCurrent(current)).status);
            assertEquals(401, assertThrows(Failure.class,
                    () -> keys.authorize(token, owner.spaceId(), "demo-service")).status);
            assertEquals(404, assertThrows(Failure.class, () -> keys.get(owner, keyId)).status);
            assertEquals(404, assertThrows(Failure.class, () -> keys.update(owner, keyId, id(), updates.at("/valid/2"))).status);
            assertEquals(0, node(keys.list(owner, Map.of())).path("total").asInt());
            assertNotNull(one(c, "SELECT id FROM studio_iam_audit_view WHERE target_id=? AND action='api-key.deleted'", keyId));
            assertEquals(4, number(one(c, "SELECT COUNT(*) AS n FROM studio_res_version_view WHERE resource_id=?", keyId), "n"));

            String secret = Passwords.token();
            var expiredBody = ConfigurationStore.JSON.createObjectNode().put("name", "旧密钥")
                    .put("expiresAt", java.time.Instant.EPOCH.toString()).put("secretHash", Passwords.digest(secret))
                    .putNull("revokedAt").putNull("lastUsedAt");
            expiredBody.putArray("applicationIds").add("demo-order");
            var expired = db.tx(tx -> resources.save(tx, owner, "api-key", null, expiredBody, null));
            String expiredId = expired.path("id").asText();
            String expiredToken = "asv2_" + expiredId + "_" + secret;
            assertEquals(1, node(keys.list(owner, Map.of("status", "expired"))).path("total").asInt());
            assertEquals(401, assertThrows(Failure.class,
                    () -> keys.authorize(expiredToken, owner.spaceId(), "demo-order")).status);
            assertEquals("API_KEY_INACTIVE", assertThrows(Failure.class,
                    () -> keys.update(owner, expiredId, id(), updates.at("/valid/0"))).getMessage());
            var renew = node(Map.of("name", "续期", "applicationIds", List.of("demo-order"),
                    "revision", 1, "expiresInDays", 0, "requestsPerSecond", 7));
            assertTrue(keys.update(owner, expiredId, id(), renew).path("expiresAt").isNull());
            assertEquals(7, keys.authorizeStream(expiredToken, owner.spaceId(), "demo-order").requestsPerSecond());
            var revoked = keys.revoke(owner, expiredId);
            assertEquals("API_KEY_SCOPE_LOCKED", assertThrows(Failure.class,
                    () -> keys.update(owner, expiredId, id(), updates.at("/valid/2"))).getMessage());
            var edit = node(Map.of("name", "历史服务", "applicationIds", List.of("demo-order"),
                    "revision", 3, "expiresInDays", 30, "requestsPerSecond", 50));
            var archived = keys.update(owner, expiredId, id(), edit);
            assertEquals(revoked.path("revokedAt"), archived.path("revokedAt"));
            assertEquals(revoked.path("applicationIds"), archived.path("applicationIds"));
            assertEquals("历史服务", archived.path("name").asText());
            assertTrue(archived.path("expiresAt").isTextual());
            assertEquals(50, archived.path("requestsPerSecond").asInt());
            var stored = db.read(tx -> resources.get(tx, owner, "api-key", expiredId, null, false));
            assertTrue(Passwords.digest(secret).equals(stored.path("secretHash").asText()));
            assertEquals(401, assertThrows(Failure.class,
                    () -> keys.authorize(expiredToken, owner.spaceId(), "demo-order")).status);
            assertEquals("API_KEY_INACTIVE", assertThrows(Failure.class, () -> keys.updateRate(owner, expiredId,
                    id(), node(Map.of("revision", 4, "requestsPerSecond", 9)))).getMessage());
            keys.delete(owner, expiredId);
            assertEquals(0, node(keys.list(owner, Map.of("status", "revoked"))).path("total").asInt());
        }
    }

    @Test
    void directoryContractAndPublicMetadataRejectUnexpectedFields() throws Exception {
        var directory = fixture("directory");
        for (String definition : List.of("keyQuery", "optionQuery", "requestKey", "receiptQuery",
                "keyId", "keyPage", "optionPage", "deletedKey")) {
            var validator = new ContractValidator("agent-api-key-directory.v1.schema.json", definition);
            for (var valid : directory.path(definition).path("valid")) assertTrue(validator.valid(valid));
            for (var invalid : directory.path(definition).path("invalid")) assertFalse(validator.valid(invalid));
        }
        var raw = (com.fasterxml.jackson.databind.node.ObjectNode) directory.at("/keyPage/valid/0/items/0");
        raw.put("unknown", "private").put("secretHash", "private").put("contentHash", "private");
        raw.putObject("applicationNames").put("private", "not from an authorized join");
        var projected = Resources.publicView("api-key", raw);
        assertFalse(projected.has("unknown") || projected.has("secretHash") || projected.has("contentHash")
                || projected.has("applicationNames"));
        assertTrue(new ContractValidator("agent-api-key-directory.v1.schema.json", "publicKey").valid(projected));
    }

    private static JsonNode fixture(String name) throws Exception {
        return ConfigurationStore.JSON.readTree(
                Path.of("../studio-contracts/fixtures/agent-api-key-" + name + ".json").toFile());
    }

    private static void assertDenied(AgentApiKeys keys, String token, String space, String app) {
        var denied = assertThrows(Failure.class, () -> keys.authorize(token, space, app));
        assertEquals(403, denied.status);
        assertEquals("API_KEY_SCOPE_DENIED", denied.getMessage());
    }
}
