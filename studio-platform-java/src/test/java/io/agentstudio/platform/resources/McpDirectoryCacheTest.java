package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.channels.MobileExperienceApi;
import io.agentstudio.platform.commons.cache.SnapshotCipher;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.*;

import org.junit.jupiter.api.Test;

class McpDirectoryCacheTest {
    static final class Memory implements McpDirectoryCache.Store {
        final Map<String, byte[]> values = new HashMap<>();
        int reads;
        boolean unavailable;

        public List<byte[]> read(List<byte[]> keys) {
            reads++;
            if (unavailable) throw new IllegalStateException();
            return keys.stream().map(HexFormat.of()::formatHex).map(values::get).toList();
        }

        public void write(Map<byte[], byte[]> entries) {
            entries.forEach((key, value) -> values.put(HexFormat.of().formatHex(key), value));
        }

        public void close() {}
    }

    private final Memory memory = new Memory();
    private final McpDirectoryCache cache =
            new McpDirectoryCache("test", new SnapshotCipher(new byte[32]), memory);

    private JsonNode page(McpWorkspace api, Accounts.Actor owner, int expected) throws Exception {
        try (var timing = JdbcTiming.begin()) {
            var result = api.list(owner, "", 1, 12);
            assertEquals(expected, timing.statements());
            return result;
        }
    }

    @Test
    void oneScopedIndexThenAtMostOneBatchEvenWhenUnavailable() throws Exception {
        var f = new McpWorkspaceTest();
        f.setup();
        var api = new McpWorkspace(f.resources, f.gateway, cache);
        String id = f.create("http");
        api.save(f.owner, null, null, f.config("http").put("name", "other"), "second");
        var expected = f.workspaces.list(f.owner, "", 1, 12);
        assertEquals(expected, page(api, f.owner, 2));
        assertEquals(2, memory.values.size());
        assertEquals(expected, page(api, f.owner, 1));
        // A valid envelope from another resource must never be accepted under this key.
        var keys = List.copyOf(memory.values.keySet());
        memory.values.put(keys.get(0), memory.values.get(keys.get(1)));
        assertEquals(expected, page(api, f.owner, 2));
        assertEquals(expected, page(api, f.owner, 1));
        memory.unavailable = true;
        assertEquals(expected, page(api, f.owner, 2));
        memory.unavailable = false;
        api.save(f.owner, id, Long.valueOf(f.revision(id)), f.config("http").put("name", "changed"), "edit");
        var changed = f.workspaces.list(f.owner, "", 1, 12);
        assertNotEquals(expected, changed);
        assertEquals(changed, page(api, f.owner, 2));
        assertEquals(changed, page(api, f.owner, 1));
        f.db.tx(c -> update(c, "UPDATE studio_res_version_view SET content_hash=? WHERE resource_id=?",
                "0".repeat(64), id));
        assertEquals("MCP_WORKSPACE_HASH_MISMATCH",
                assertThrows(ConfigurationStore.Failure.class, () -> api.list(f.owner, "", 1, 12)).getMessage());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
            named = "STUDIO_PLATFORM_TEST_REDIS_FILE", matches = ".+")
    void realRedisRoundTripBetweenTwoInstances() throws Exception {
        var f = new McpWorkspaceTest();
        f.setup();
        f.create("http");
        String file = System.getenv("STUDIO_PLATFORM_TEST_REDIS_FILE");
        var expected = f.workspaces.list(f.owner, "", 1, 12);
        try (var writer = McpDirectoryCache.open(file)) {
            assertEquals(expected, page(new McpWorkspace(f.resources, f.gateway, writer), f.owner, 2));
        }
        try (var reader = McpDirectoryCache.open(file)) {
            assertEquals(expected, page(new McpWorkspace(f.resources, f.gateway, reader), f.owner, 1));
        }
    }

    @Test
    void restoredSessionSharesSummariesAndStillRejectsRevocation() throws Exception {
        var fixture = new SkillWorkspaceApiTest();
        fixture.setup();
        var store = fixture.fixture;
        var accounts = new Accounts(store.db, true);
        var mobile = new MobileExperienceApi(store.resources, null);
        var api = new McpWorkspace(store.resources, (McpWorkspace.Gateway) null, cache);
        var entry = new ResourceEntry(accounts, fixture.api, new McpWorkspaceApi(api), mobile.homes::directoryRecord);
        var config = new McpWorkspaceTest().config("http");
        var first = api.save(store.actor, null, null, config, "first");
        String id = first.at("/workspace/id").asText();
        var createdAt = java.time.Instant.parse("2025-03-01T13:28:31Z");
        store.db.tx(c -> update(c, "UPDATE studio_res_item_view SET created_at=? WHERE id=?",
                createdAt.toEpochMilli(), id));
        var revised = api.save(store.actor, id, 1L, config.put("name", "Renamed"), "edit");
        assertEquals(createdAt.toString(), revised.at("/workspace/createdAt").asText());
        assertNotEquals(revised.at("/workspace/createdAt"), revised.at("/workspace/updatedAt"));
        var scope = WorkspaceScope.session("d".repeat(64));
        long now = System.currentTimeMillis();
        store.db.read(c -> update(c, "INSERT INTO studio_auth_session_view "
                        + "(token_hash,user_id,space_id,expires_at,last_seen,revoked) VALUES (?,?,?,?,?,FALSE)",
                scope.sessionHash(), store.actor.userId(), store.actor.spaceId(), now + 600000, now));
        var snapshot = node(entry.read(scope));
        assertEquals(1, snapshot.at("/mcp/total").asInt());
        assertEquals(revised.get("workspace"), snapshot.at("/mcp/items/0"));
        assertEquals(snapshot.get("mcp"), page(api, store.actor, 1));
        var direct = new McpWorkspace(store.resources, (McpWorkspace.Gateway) null);
        assertEquals(snapshot.get("mcp"), direct.list(store.actor, "", 1, 12));
        int reads = memory.reads;
        store.db.read(c -> update(c, "UPDATE studio_auth_session_view SET revoked=TRUE WHERE token_hash=?",
                scope.sessionHash()));
        assertEquals(401, assertThrows(ConfigurationStore.Failure.class, () -> entry.read(scope)).status);
        assertEquals(reads, memory.reads);
    }
}
