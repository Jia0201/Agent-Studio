package io.agentstudio.platform.http;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.RedisConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

@EnabledIfEnvironmentVariable(named = "STUDIO_PLATFORM_TEST_REDIS_FILE", matches = ".+")
class RecentRunsCacheTest {
    private static final String FILE = System.getenv("STUDIO_PLATFORM_TEST_REDIS_FILE");
    private static final String TTL = "recentRunsCacheTtlMs";

    private static ObjectNode snapshot(String text) {
        var node = ConfigurationStore.JSON.createObjectNode();
        node.putArray("recentRuns").addObject().put("input", text);
        return node;
    }

    @Test
    void sharedAcrossPoolsButNeverAcrossScopeOrCorruptCiphertext() throws Exception {
        var config = RedisConfiguration.read(FILE);
        var user = UUID.randomUUID().toString();
        var owner = new WorkspacePrincipal("test", "space", user);
        try (var one = new RecentRunsCache(FILE);
                var two = new RecentRunsCache(FILE);
                var probe = config.open()) {
            byte[] key = one.key(owner);
            assertFalse(new String(key, US_ASCII).contains(user));
            assertEquals(5000, one.read(owner, () -> snapshot(user)).path(TTL).asInt());
            byte[] sealed = probe.getrange(key, 0, 65535);
            assertTrue(sealed.length > 28);
            assertFalse(new String(sealed, US_ASCII).contains(user));
            assertEquals(user, two.read(owner, () -> fail("cache miss")).at("/recentRuns/0/input").asText());
            for (var peer : List.of(
                    new WorkspacePrincipal("other", "space", user),
                    new WorkspacePrincipal("test", "other", user),
                    new WorkspacePrincipal("test", "space", "other-" + user))) {
                byte[] target = two.key(peer);
                assertFalse(java.util.Arrays.equals(key, target));
                probe.set(target, sealed, redis.clients.jedis.params.SetParams.setParams().px(5000));
                assertEquals("own", two.read(peer, () -> snapshot("own")).at("/recentRuns/0/input").asText());
            }
            sealed[sealed.length - 1] ^= 1;
            probe.set(key, sealed, redis.clients.jedis.params.SetParams.setParams().px(5000));
            assertEquals("reloaded", two.read(owner, () -> snapshot("reloaded")).at("/recentRuns/0/input").asText());
            assertEquals("reloaded", one.read(owner, () -> fail("cache miss")).at("/recentRuns/0/input").asText());
        }
    }

    @Test
    void partialResultsExpireAndVeryLargeSnapshotsAreNotStored() throws Exception {
        var actor = new WorkspacePrincipal("test", "space", UUID.randomUUID().toString());
        try (var cache = new RecentRunsCache(FILE)) {
            assertEquals(2000, cache.read(actor, () -> StudioDirectoryApi.unavailableRuns("test"))
                    .path(TTL).asInt());
            assertTrue(cache.read(actor, () -> fail("cache miss")).has("recentRunsError"));
            Thread.sleep(2100);
            assertEquals(0, cache.read(actor, () -> snapshot("x".repeat(256 * 1024))).path(TTL).asInt());
            var calls = new AtomicInteger();
            assertThrows(IllegalStateException.class, () -> cache.read(actor, () -> {
                calls.incrementAndGet();
                throw new IllegalStateException("synthetic source failure");
            }));
            assertEquals(1, calls.get());
            assertEquals("current", cache.read(actor, () -> snapshot("current")).at("/recentRuns/0/input").asText());
        }
    }
}
