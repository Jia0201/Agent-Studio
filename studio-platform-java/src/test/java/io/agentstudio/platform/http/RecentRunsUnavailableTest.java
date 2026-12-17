package io.agentstudio.platform.http;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

class RecentRunsUnavailableTest {
    @Test
    void timedOutCacheNeverReplaysSourceOrFallsBackToLocalStorage(@TempDir Path temp) throws Exception {
        try (var silent = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            var file = Files.createTempFile(temp, "fixture", ".json",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            var config = ConfigurationStore.JSON.createObjectNode()
                    .put("host", "127.0.0.1")
                    .put("port", silent.getLocalPort())
                    .put("tls", false)
                    .put("password", UUID.randomUUID().toString())
                    .put("prefix", "disabled")
                    .put("keyBase64", Base64.getEncoder().encodeToString(key));
            Files.writeString(file, config.toString());
            var actor = new WorkspacePrincipal("test", "space", "user");
            var calls = new AtomicInteger();
            try (var cache = new RecentRunsCache(file.toString())) {
                for (int i = 1; i <= 2; i++) {
                    var result = cache.read(actor, () -> ConfigurationStore.JSON.createObjectNode()
                            .put("revision", calls.incrementAndGet()));
                    assertEquals(i, result.path("revision").asInt());
                    assertEquals(0, result.path("recentRunsCacheTtlMs").asInt(-1));
                }
            }
        }
    }
}
