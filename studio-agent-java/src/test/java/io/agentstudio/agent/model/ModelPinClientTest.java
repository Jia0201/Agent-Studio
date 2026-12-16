package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ModelPinClientTest {
    @TempDir Path directory;

    @Test
    void bothRuntimesAuthenticateAndVerifyBytesBeforeResolvingCredentials() throws Exception {
        var bytes = """
                {"baseUrl":"http://127.0.0.1:18107/v1","modelName":"example","credentialRef":"platform-version",
                 "parameters":{"temperature":0,"top_p":0},"source":{"tenantId":"t","workspaceId":"w","userId":"u",
                 "deploymentId":"d","deploymentRevision":1,"providerId":"p","providerRevision":1,
                 "credentialId":"c","credentialRevision":1}}
                """.getBytes(StandardCharsets.UTF_8);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        String model = "studio:" + hash;
        var token = "local-test-only-internal-service-token";
        var calls = new AtomicInteger();
        var secrets = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/agent-models/", e -> {
            try (e) {
                calls.incrementAndGet();
                if (!("Bearer " + token).equals(e.getRequestHeaders().getFirst("Authorization"))) {
                    e.sendResponseHeaders(401, -1);
                    return;
                }
                byte[] response;
                if (e.getRequestURI().getPath().endsWith("/pin")) {
                    response = bytes;
                } else {
                    secrets.incrementAndGet();
                    response = ("{\"apiKey\":\"synthetic\",\"fingerprint\":\"" + hash + "\"}")
                            .getBytes(StandardCharsets.UTF_8);
                }
                e.sendResponseHeaders(200, response.length);
                e.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var env = Map.of("STUDIO_MODEL_PIN_DIRECTORY", directory.toString(), "STUDIO_PLATFORM_RESOURCE_URL", "http://127.0.0.1:" + server.getAddress().getPort(),
                    "STUDIO_PLATFORM_RESOURCE_TOKEN", token);
            var allowed = Set.of("http://127.0.0.1:18107/v1");
            var provider = new PinnedModelProvider(allowed, env::get);
            var resolver = new PinnedModelResolver(allowed, env::get);
            assertNotNull(provider.create(model));
            var config = resolver.resolve(model);
            assertEquals(0.0, config.temperature());
            assertEquals(0.0, config.topP());
            assertEquals(2, secrets.get());
            assertThrows(IllegalArgumentException.class, () -> resolver.resolve("studio:" + "0".repeat(64)));
            assertEquals(2, secrets.get());
            assertFalse(Files.exists(directory.resolve(hash + ".json")));
            Files.writeString(directory.resolve(hash + ".json"), "{}");
            int before = calls.get();
            assertNotNull(provider.create(model));
            assertEquals(before + 2, calls.get(), "A historical file cannot replace the broker");
            assertEquals("{}", Files.readString(directory.resolve(hash + ".json")));
        } finally {
            server.stop(0);
        }
    }
}
