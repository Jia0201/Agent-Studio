package io.agentstudio.platform.config;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.PrivateFiles;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

class RedisConfigurationTest {
    @TempDir Path temp;

    private ObjectNode settings() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return new ObjectMapper().createObjectNode()
                .put("host", "127.0.0.1")
                .put("port", 6380)
                .put("password", UUID.randomUUID().toString())
                .put("tls", false)
                .put("prefix", "test_fixture")
                .put("keyBase64", Base64.getEncoder().encodeToString(key));
    }

    private Path write(String contents) throws IOException {
        var path = PrivateFiles.temporaryFile(temp, "redis", ".json");
        return Files.writeString(path, contents);
    }

    private void reject(Path path) {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> RedisConfiguration.read(path.toString()));
        assertEquals("Invalid STUDIO_PLATFORM_REDIS_FILE", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test
    void requiresPrivateRegularFileAndNonAmbiguousDocument() throws Exception {
        var file = write(settings().toString());
        assertEquals("test_fixture", RedisConfiguration.read(file.toString()).prefix());
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            reject(Files.createSymbolicLink(temp.resolve("link"), file));
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
            reject(file);
        }
        reject(write(settings() + " {}"));
        reject(write("{\"host\":\"anything\"," + settings().toString().substring(1)));
        reject(write("x".repeat(17000)));
        reject(write(settings().put("other", "ignored").toString()));
    }

    @Test
    void directRedisRequiresScopedTestAccountAndExplicitOptIn() throws Exception {
        var remote = settings().put("host", "redis.test.invalid").put("username", "test_role");
        var implicit = write(remote.toString()).toString();
        assertThrows(IllegalArgumentException.class, () -> RedisConfiguration.read(implicit, "test"));
        var explicit = write(remote.put("allowPlaintextForTest", true).toString()).toString();
        try (var client = RedisConfiguration.read(explicit, "test").open()) {
            assertNotNull(client);
        }
        assertThrows(IllegalArgumentException.class, () -> RedisConfiguration.read(explicit, "production"));
        assertThrows(IllegalArgumentException.class, () -> RedisConfiguration.read(explicit, null));
        var admin = write(remote.put("username", "default").toString()).toString();
        assertThrows(IllegalArgumentException.class, () -> RedisConfiguration.read(admin, "test"));
    }

    @Test
    void requiresScopedKeysCredentialsAndTlsForRemote() throws Exception {
        var remote = settings().put("host", "redis.test.invalid");
        reject(write(remote.toString()));
        assertNotNull(RedisConfiguration.read(
                write(remote.put("tls", true).put("username", "fixture").toString()).toString()));
        reject(write(settings().put("tls", "false").toString()));
        reject(write(settings().put("keyBase64", "AAAA").toString()));
        reject(write(settings().put("password", "").toString()));
        reject(write(settings().put("prefix", "tenant:*").toString()));
        reject(write(settings().put("port", 0).toString()));
        reject(write(settings().put("port", 65536).toString()));
        reject(write(settings().put("port", "6380").toString()));
    }
}
