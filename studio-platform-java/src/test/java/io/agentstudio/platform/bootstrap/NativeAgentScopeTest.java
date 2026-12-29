package io.agentstudio.platform.bootstrap;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import io.agentstudio.contracts.PrivateFiles;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

class NativeAgentScopeTest {
    private static final String FILE = "STUDIO_AGENT_NATIVE_INTEGRATION_FILE";
    private static final String MODEL = "STUDIO_AGENT_NATIVE_RESOURCE_TOKEN";
    private static final String CONTROL = "STUDIO_TRUSTED_NATIVE_GATEWAY_ORIGIN";
    private static final String RUNTIME = "STUDIO_TRUSTED_NATIVE_DATAPLANE_ORIGIN";
    private final Map<String, String> env = new HashMap<>();
    private final String principal = token();
    private final ObjectNode gateway = JSON.createObjectNode()
            .put("baseUrl", "http://127.0.0.1:18001").put("runtimeBaseUrl", "http://127.0.0.1:18001")
            .put("token", token()).put("internalToken", token());
    private final ObjectNode managed = JSON.createObjectNode()
            .put("baseUrl", "http://127.0.0.1:18002").put("runtimeBaseUrl", "http://127.0.0.1:18003")
            .put("token", token()).put("internalToken", token());
    @TempDir Path dir;

    private static String token() {
        return UUID.randomUUID().toString();
    }

    @BeforeEach
    void setup() throws Exception {
        var identities = List.of(Map.of(
                "tenantId", "t", "workspaceId", "w", "userId", "u", "token", principal));
        env.put("STUDIO_PRINCIPALS_FILE", Files.writeString(
                dir.resolve("users.json"), JSON.writeValueAsString(identities)).toString());
        env.put("STUDIO_OFFICIAL_INTEGRATION_FILE", Files.writeString(
                dir.resolve("gateway.json"), gateway.toString()).toString());
        env.put("STUDIO_PLATFORM_RESOURCE_TOKEN", token());
        env.put("STUDIO_SKILL_EXECUTION_TOKEN", token());
        env.put("SKILL_SANDBOX_AUTH_KEY", token());
        env.put(MODEL, token());
        env.put(FILE, dir.resolve("native.json").toString());
    }

    private NativeAgentScope load() throws Exception {
        var config = new PlatformConfiguration(env);
        var inputs = new PlatformApplication().platformInputs(config);
        return NativeAgentScope.load(config, inputs.integration, inputs.principals.keySet());
    }

    private void writePrivateFile(ObjectNode doc) throws Exception {
        Path pending = PrivateFiles.temporaryFile(dir, "pending", ".json");
        Files.writeString(pending, doc.toString());
        Files.move(pending, Path.of(env.get(FILE)), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
    }

    @Test
    void externalNamespaceDoesNotUseAdminRoutesOrReplayAfterDenialAndRotatesSameUser() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new CopyOnWriteArrayList<String>();
        var checks = new AtomicInteger();
        String first = managed.get("token").asText();
        String second = token();
        String admin = token();
        server.createContext("/", exchange -> {
            try (exchange) {
                String bearer = exchange.getRequestHeaders().getFirst("Authorization");
                int status = 200;
                var body = JSON.createObjectNode();
                if (exchange.getRequestURI().getPath().equals("/api/auth/me")) {
                    checks.incrementAndGet();
                    boolean privileged = ("Bearer " + admin).equals(bearer);
                    boolean trusted = ("Bearer " + first).equals(bearer) || ("Bearer " + second).equals(bearer);
                    body.put("userId", trusted || privileged ? "runner" : "someone-else")
                            .put("isAdmin", privileged).putArray("roles").add("user");
                } else {
                    calls.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                    if (!("Bearer " + second).equals(bearer)) status = 401;
                }
                var bytes = JSON.writeValueAsBytes(body);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var owner = new WorkspacePrincipal("t", "w", "u");
            managed.put("baseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
            writePrivateFile(managed);
            var client = load().client;
            String expected = "POST /api/v1/chats?tenant=default&namespace=studio-"
                    + ConfigurationStore.hash("t/w/u").substring(0, 48);
            var chat = JSON.createObjectNode().put("agentId", "synthetic");
            assertThrows(ConfigurationStore.Failure.class,
                    () -> client.request(owner, "POST", "/api/v1/chats", chat));
            assertEquals(List.of(expected), calls);
            writePrivateFile(managed.deepCopy().put("token", second));
            client.request(owner, "POST", "/api/v1/chats", chat);
            assertThrows(ConfigurationStore.Failure.class,
                    () -> client.request(owner, "GET", "/api/v1/namespaces", null));
            assertThrows(ConfigurationStore.Failure.class,
                    () -> client.request("POST", "/api/v1/namespaces", null));
            for (String bad : List.of(admin, token(), principal, env.get(MODEL))) {
                writePrivateFile(managed.deepCopy().put("token", bad));
                assertThrows(ConfigurationStore.Failure.class,
                        () -> client.request(owner, "POST", "/api/v1/chats", chat));
            }
            writePrivateFile(managed.deepCopy().put("baseUrl", "http://127.0.0.1:8088"));
            assertThrows(ConfigurationStore.Failure.class,
                    () -> client.request(owner, "POST", "/api/v1/chats", chat));
            assertEquals(4, checks.get());
            assertEquals(List.of(expected, expected), calls);
        } finally {
            server.stop(0);
        }
    }

    private void reject(String content) throws Exception {
        Files.writeString(Path.of(env.get(FILE)), content);
        var error = assertThrows(IllegalArgumentException.class, this::load);
        assertNotNull(error.getMessage());
        assertFalse(error.getMessage().isBlank());
        assertFalse(error.getMessage().contains(principal));
        assertFalse(error.getMessage().contains(managed.path("token").asText()));
        assertFalse(error.getMessage().contains(managed.path("internalToken").asText()));
        assertNull(error.getCause());
    }

    @Test
    void dedicatedClientUsesOnlyDynamicPerOwnerScopesAndExecutionMode() throws Exception {
        managed.putArray("scopes");
        Files.writeString(Path.of(env.get(FILE)), managed.toString());
        var client = load();
        assertEquals(SessionMode.OFF, client.origins.sessionMode());
        var one = client.client.scope(new WorkspacePrincipal("t", "w", "one"));
        var two = client.client.scope(new WorkspacePrincipal("t", "w", "two"));
        assertTrue(one.path("dynamic").asBoolean());
        assertEquals("default", one.path("officialTenant").asText());
        assertNotEquals(one.path("officialNamespace"), two.path("officialNamespace"));
        for (String mode : List.of("required", "off")) {
            env.put("STUDIO_SESSION_SANDBOX_MODE", mode);
            reject(managed.toString());
        }
        env.remove(FILE);
        assertThrows(IllegalArgumentException.class, this::load);
        env.remove(MODEL);
        assertNull(load());
        env.remove("STUDIO_SESSION_SANDBOX_MODE");
        assertNull(load());
    }

    @Test
    void rejectsReusedAndMalformedTokensAndUntrustedScopeOverrides() throws Exception {
        for (String bad : List.of(principal, gateway.path("token").asText(),
                gateway.path("internalToken").asText(), env.get("STUDIO_PLATFORM_RESOURCE_TOKEN"),
                env.get("STUDIO_SKILL_EXECUTION_TOKEN"), env.get("SKILL_SANDBOX_AUTH_KEY"),
                env.get(MODEL), managed.path("internalToken").asText(), token() + " ",
                "x".repeat(31), "x".repeat(4097), token() + "密"))
            reject(managed.deepCopy().put("token", bad).toString());
        reject(managed.deepCopy().put("internalToken", 1).toString());
        reject(managed.deepCopy().put("scopes", "[]").toString());
        reject(managed.deepCopy().put("admin", true).toString());
        var unsafe = managed.deepCopy();
        unsafe.putArray("scopes").addObject().put("officialNamespace", "admin");
        reject(unsafe.toString());
        reject("{\"token\":\"duplicate\"," + managed.toString().substring(1));
        reject(managed + "{}");
        env.remove(MODEL);
        reject(managed.toString());
    }

    @Test
    void requiresRoleSpecificPinnedHttpsAndSeparateGateway() throws Exception {
        for (String bad : List.of("http://localhost:18001", "http://127.0.0.1:18001/",
                "http://user@localhost:18002", "http://localhost:18002/path",
                "https://localhost:18002/?x=y", "https://localhost:18002/#fragment"))
            reject(managed.deepCopy().put("baseUrl", bad).toString());
        String control = "https://192.0.2.1:18102";
        String runtime = "https://192.0.2.2:18103";
        managed.put("baseUrl", control).put("runtimeBaseUrl", runtime);
        reject(managed.toString());
        env.put(CONTROL, runtime);
        env.put(RUNTIME, control);
        reject(managed.toString());
        env.put(CONTROL, control);
        env.put(RUNTIME, runtime + "/");
        var client = load();
        assertTrue(client.origins.acceptsModelCaller(InetAddress.getByName("192.0.2.2")));
        assertFalse(client.origins.acceptsModelCaller(InetAddress.getByName("192.0.2.1")));
        assertFalse(client.origins.acceptsModelCaller(InetAddress.getLoopbackAddress()));
        assertFalse(client.origins.acceptsSkillCaller(InetAddress.getByName("192.0.2.1")));
        env.put(RUNTIME, "http://192.0.2.2:18103");
        reject(managed.put("runtimeBaseUrl", env.get(RUNTIME)).toString());
    }
}
