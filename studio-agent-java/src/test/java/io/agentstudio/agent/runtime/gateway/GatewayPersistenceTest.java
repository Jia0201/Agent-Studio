package io.agentstudio.agent.runtime.gateway;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

class GatewayPersistenceTest {
    @Test void directDatabaseStillRequiresTlsAndTestScope() {
        String url = "jdbc:mysql://db.example.invalid:3306/studio_runtime_test?sslMode=REQUIRED";
        assertTrue(GatewayPersistence.acceptsDatabase(url, "test"));
        assertFalse(GatewayPersistence.acceptsDatabase(url, "production"));
        assertFalse(GatewayPersistence.acceptsDatabase(url, null));
        assertFalse(GatewayPersistence.acceptsDatabase(url.replace("runtime_test", "runtime_live"), "test"));
        assertFalse(GatewayPersistence.acceptsDatabase(url.replace("REQUIRED", "DISABLED"), "test"));
        assertFalse(GatewayPersistence.acceptsDatabase(url + "&sslMode=DISABLED", "test"));
        assertTrue(GatewayPersistence.acceptsDatabase(url.replace("REQUIRED", "VERIFY_IDENTITY"), "production"));
    }

    @Test void directRedisRequiresExplicitTestSettings(@TempDir Path temp) throws Exception {
        var file = Files.createFile(temp.resolve("redis.json"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        var settings = SessionNode.JSON.createObjectNode().put("tls", false).put("port", 6379)
                .put("host", "redis.example.invalid").put("prefix", "test").put("username", "test_role")
                .put("password", UUID.randomUUID().toString()).put("keyBase64", new byte[32]);
        Files.writeString(file, settings.toString());
        assertThrows(IllegalArgumentException.class, () -> new RedisWakeups(file.toString(), "test"));
        Files.writeString(file, settings.put("allowPlaintextForTest", true).toString());
        assertThrows(IllegalArgumentException.class, () -> new RedisWakeups(file.toString(), "production"));
        try (var client = new RedisWakeups(file.toString(), "test")) {
            assertFalse(client.ready());
        }
        Files.writeString(file, settings.put("username", "default").toString());
        assertThrows(IllegalArgumentException.class, () -> new RedisWakeups(file.toString(), "test"));
    }

    @Test void refusesMissingStoreAndInsecureTargets(@TempDir Path temp) throws Exception {
        assertThrows(IllegalArgumentException.class, () -> GatewayPersistence.open(Map.of()));
        var file = Files.createFile(temp.resolve("private.json"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        var settings = SessionNode.JSON.createObjectNode().put("tls", false).put("port", 6379)
                .put("host", "redis.example.invalid").put("prefix", "test")
                .put("password", UUID.randomUUID().toString()).put("keyBase64", "invalid");
        Files.writeString(file, settings.toString());
        var error = assertThrows(IllegalArgumentException.class, () -> new RedisWakeups(file.toString()));
        assertFalse(error.getMessage().contains(settings.path("password").textValue()));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(IllegalArgumentException.class, () -> new RedisWakeups(file.toString()));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        Files.writeString(file, SessionNode.JSON.createObjectNode()
                .put("username","reader").put("jdbcUrl","jdbc:mysql://other.invalid:3306/studio_runtime_test?sslMode=REQUIRED")
                .put("workerId", 1).toString());
        assertThrows(IllegalArgumentException.class, () -> GatewayPersistence.open(
                Map.of("STUDIO_RUNTIME_STORAGE_FILE", file.toString())));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "STUDIO_TEST_GATEWAY_REDIS_FILE", matches = ".+")
    void redisNotifiesAnotherInstanceWithoutPublishingTheSessionOrBody() throws Exception {
        var file = System.getenv("STUDIO_TEST_GATEWAY_REDIS_FILE");
        try (var receiver = new RedisWakeups(file); var sender = new RedisWakeups(file)) {
            var id = "exec_" + UUID.randomUUID().toString().replace("-", "");
            var expected = receiver.topic(id);
            assertFalse(expected.contains(id));
            assertEquals(64, expected.length());
            var received = new CompletableFuture<String>();
            receiver.start(value -> {
                if (expected.equals(value)) received.complete(value);
            });
            sender.start(value -> {});
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!receiver.ready() && System.nanoTime() < until) Thread.sleep(50);
            assertTrue(receiver.ready());
            sender.publish(sender.topic(id));
            assertEquals(expected, received.get(8, TimeUnit.SECONDS));
        }
    }
}
