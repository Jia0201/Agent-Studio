package io.agentstudio.platform.dev;

import io.agentstudio.contracts.PrivateFiles;
import io.agentstudio.contracts.model.GatewayEndpoint;
import io.agentstudio.platform.config.DeploymentSecurity;
import io.agentstudio.platform.config.KnowledgeConnection;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class StudioDevTest {
    @TempDir Path root;

    private Path init(boolean fresh) throws Exception {
        Path source = Path.of("").toAbsolutePath();
        if (source.endsWith("studio-platform-java")) source = source.getParent();
        for (String file : List.of("studio-deploy/application-dev.example.yml",
                "studio-agent-java/src/main/resources/db/runtime/schema.sql")) {
            Files.createDirectories(root.resolve(file).getParent());
            Files.copy(source.resolve(file), root.resolve(file));
        }
        var dir = root.resolve(".local/dev");
        DevSettings.init(root, dir, fresh);
        PrivateFiles.requireDirectory(dir);
        PrivateFiles.requireFile(dir.resolve(DevSettings.FILE));
        return dir;
    }

    private Path configured() throws Exception {
        Path file = init(true).resolve(DevSettings.FILE);
        Files.writeString(file, Files.readString(file).replace("username: ''", "username: 'dev_user'")
                .replace("password: ''", "password: '" + Passwords.token() + "'")
                .replace("enabled: false", "enabled: true"));
        return file;
    }

    @Test void existingDatabaseNeverGetsReplacementKeysOrSql() throws Exception {
        Path dir = init(false);
        Path file = dir.resolve(DevSettings.FILE);
        String original = Files.readString(file);
        assertFalse(Files.exists(dir.resolve("platform.sql")));
        assertFalse(Files.exists(dir.resolve("runtime.sql")));
        assertTrue(original.contains("resourceKey: ''"));
        assertTrue(DevSettings.read(root, dir).flag("knowledge.enabled"));
        assertThrows(DevSettings.InvalidSetting.class, () -> DevSettings.read(root, dir).validate(false));
        assertThrows(DevSettings.InvalidSetting.class, () -> DevSettings.init(root, dir, true));
        assertEquals(original, Files.readString(file));
    }

    @Test void newDatabaseUsesCurrentSchemasAndSeparatePrivateServiceInputs() throws Exception {
        Path dir = configured().getParent();
        String platformSql = Files.readString(dir.resolve("platform.sql"));
        assertTrue(platformSql.contains("CREATE DATABASE agent_studio_test_evt1"));
        assertTrue(platformSql.contains("studio_schema_check"));
        assertTrue(Files.readString(dir.resolve("runtime.sql")).contains("USE studio_runtime_test;"));
        DevSettings settings = DevSettings.read(root, dir);
        settings.validate(true);
        try (var services = new DevServices(root, dir, settings)) {
            services.prepare(true);
            var platform = new PlatformConfiguration(services.platform);
            var account = platform.document("STUDIO_ACCOUNT_CONFIG_FILE");
            assertEquals("http://127.0.0.1:5180", account.path("origins").get(0).asText());
            assertEquals(32, DeploymentSecurity.resourceKey(platform, account).length);
            assertEquals(18100, platform.settings().port());
            var integration = platform.document("STUDIO_OFFICIAL_INTEGRATION_FILE");
            assertEquals(integration.path("token").asText(), services.runtime.get("STUDIO_AGENT_RUNTIME_TOKEN"));
            assertEquals(services.platform.get(GatewayEndpoint.TOKEN_ENV), services.runtime.get(GatewayEndpoint.TOKEN_ENV));
            assertFalse(services.runtime.containsKey("STUDIO_MYSQL_PASSWORD"));
            assertFalse(services.runtime.containsKey("STUDIO_KNOWLEDGE_SERVICE_TOKEN"));
            assertNotNull(platform.value("STUDIO_KNOWLEDGE_SERVICE_TOKEN"));
            assertNotEquals(platform.value("STUDIO_PLATFORM_RESOURCE_TOKEN"),
                    platform.value("STUDIO_KNOWLEDGE_SERVICE_TOKEN"));
            assertFalse(services.platform.containsKey("STUDIO_RUNTIME_STORAGE_FILE"));
            var file = Path.of(services.runtime.get("STUDIO_RUNTIME_STORAGE_FILE"));
            PrivateFiles.requireFile(file);
            var storage = ConfigurationStore.JSON.readTree(file.toFile());
            assertEquals(Set.of("jdbcUrl","username","password","workerId","keyBase64"), storage.properties()
                    .stream().map(java.util.Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()));
            assertEquals(6379, settings.storage("redis").get("port"));
        }
        try (var list = Files.list(dir)) { assertEquals(3, list.count()); }
    }

    @Test void newSettingsEnableKnowledgeIndependentlyOfAgentAndStorage() throws Exception {
        Path file = init(true).resolve(DevSettings.FILE);
        Files.writeString(file, Files.readString(file).replaceFirst("username: ''", "username: 'dev_user'")
                .replaceFirst("password: ''", "password: '" + Passwords.token() + "'"));
        var settings = DevSettings.read(root, file.getParent());
        settings.validate(false);
        try (var services = new DevServices(root, file.getParent(), settings)) {
            services.prepare(false);
            var platform = new PlatformConfiguration(services.platform);
            assertNotNull(platform.value("STUDIO_KNOWLEDGE_SERVICE_TOKEN"));
            assertEquals("http://127.0.0.1:18119", new KnowledgeConnection(platform).origin);
            assertEquals("http://127.0.0.1:18100", services.knowledge.get("STUDIO_PLATFORM_RESOURCE_URL"));
            assertEquals("127.0.0.1", services.knowledge.get("STUDIO_KNOWLEDGE_BIND"));
            assertEquals(platform.value("STUDIO_KNOWLEDGE_PORT"), services.knowledge.get("STUDIO_KNOWLEDGE_PORT"));
            assertEquals(platform.value("STUDIO_KNOWLEDGE_SERVICE_TOKEN"),
                    services.knowledge.get("STUDIO_KNOWLEDGE_SERVICE_TOKEN"));
            assertNotEquals(platform.value(GatewayEndpoint.TOKEN_ENV), platform.value("STUDIO_KNOWLEDGE_SERVICE_TOKEN"));
            assertTrue(services.runtime.isEmpty());
            assertFalse(services.platform.containsKey("STUDIO_ASSET_CONFIG_FILE"));
        }
    }

    @Test void oldAndExplicitlyDisabledSettingsStartNoKnowledgeService() throws Exception {
        Path file = configured();
        String current = Files.readString(file).replace("\r\n", "\n");
        String previous = current.substring(0, current.indexOf("\nknowledge:"));
        for (String yaml : List.of(previous, current.replace("knowledge:\n  enabled: true",
                "knowledge:\n  enabled: false").replace("18119", "18100"))) {
            Files.writeString(file, yaml);
            var settings = DevSettings.read(root, file.getParent());
            settings.validate(true);
            try (var services = new DevServices(root, file.getParent(), settings)) {
                services.prepare(true);
                assertTrue(services.knowledge.isEmpty());
                assertFalse(services.platform.containsKey("STUDIO_KNOWLEDGE_SERVICE_TOKEN"));
                assertFalse(services.platform.containsKey("STUDIO_ASSET_CONFIG_FILE"));
                assertFalse(services.runtime.isEmpty());
            }
            assertEquals(yaml, Files.readString(file));
        }
    }

    @Test void knowledgeUsesCustomPortsAndOnlyPlatformReceivesPrivateBuckets() throws Exception {
        Path file = configured();
        String secret = Passwords.token();
        Files.writeString(file, Files.readString(file).replace("18119", "19119").replace("18100", "19100")
                .replace("endpoint: ''", "endpoint: 'http://127.0.0.1:9000'")
                .replace("accessKey: ''", "accessKey: 'test-user'")
                .replace("secretKey: ''", "secretKey: '" + secret + "'"));
        var settings = DevSettings.read(root, file.getParent());
        settings.validate(true);
        Path storage;
        try (var services = new DevServices(root, file.getParent(), settings)) {
            services.prepare(true);
            var platform = new PlatformConfiguration(services.platform);
            assertEquals("http://127.0.0.1:19119", new KnowledgeConnection(platform).origin);
            assertEquals("http://127.0.0.1:19100", services.knowledge.get("STUDIO_PLATFORM_RESOURCE_URL"));
            assertEquals("19119", services.knowledge.get("STUDIO_KNOWLEDGE_PORT"));
            assertEquals(Set.of("STUDIO_ENV", "STUDIO_KNOWLEDGE_PORT", "STUDIO_KNOWLEDGE_BIND",
                    "STUDIO_KNOWLEDGE_SERVICE_TOKEN", "STUDIO_PLATFORM_RESOURCE_URL"), services.knowledge.keySet());
            assertFalse(services.runtime.containsKey("STUDIO_ASSET_CONFIG_FILE"));
            storage = Path.of(platform.required("STUDIO_ASSET_CONFIG_FILE"));
            PrivateFiles.requireFile(storage);
            var assets = platform.document("STUDIO_ASSET_CONFIG_FILE");
            assertEquals(secret, assets.path("secretKey").asText());
            assertNotEquals(assets.path("bucket").asText(), platform.required("STUDIO_KNOWLEDGE_BUCKET"));
        }
        assertFalse(Files.exists(storage));
    }

    @Test void rejectConflictingKnowledgePortsAndIncompleteOrUnsafeStorage() throws Exception {
        Path file = configured();
        String current = Files.readString(file);
        String marker = Passwords.token();
        String storage = current.replace("accessKey: ''", "accessKey: 'test-user'")
                .replace("secretKey: ''", "secretKey: '" + marker + "'");
        for (String invalid : List.of(current.replace("18119", "18100"), current.replace("18119", "18108"),
                current.replace("18119", "65536"), storage,
                storage.replace("endpoint: ''", "endpoint: 'http://remote.example.invalid'"),
                storage.replace("endpoint: ''", "endpoint: 'https://" + marker + "@storage.invalid'"),
                storage.replace("endpoint: ''", "endpoint: 'https://storage.invalid'")
                        .replace("ai-studio-assets-development", "ai-studio-knowledge-development"))) {
            Files.writeString(file, invalid);
            var error = assertThrows(DevSettings.InvalidSetting.class,
                    () -> DevSettings.read(root, file.getParent()).validate(true));
            assertFalse(error.getMessage().contains(marker));
        }
    }

    @Test void elasticCredentialsAreOptionalAndOnlyReachKnowledge() throws Exception {
        Path file = configured();
        String template = Files.readString(file);
        String secret = Passwords.token();
        String endpoint = template.replace("esUrl: ''", "esUrl: 'https://search.invalid:9200'");
        String api = endpoint.replace("esApiKey: ''", "esApiKey: '" + secret + "'");
        String basic = endpoint.replace("esUser: ''", "esUser: 'dev'")
                .replace("esPassword: ''", "esPassword: '" + secret + "'");
        for (String yaml : List.of(api, basic)) {
            Files.writeString(file, yaml);
            var settings = DevSettings.read(root, file.getParent());
            settings.validate(true);
            try (var services = new DevServices(root, file.getParent(), settings)) {
                services.prepare(true);
                assertTrue(services.platform.keySet().stream().noneMatch(k -> k.startsWith("STUDIO_KNOWLEDGE_ES_")));
                assertFalse(services.runtime.containsValue(secret));
                assertEquals("https://search.invalid:9200", services.knowledge.get("STUDIO_KNOWLEDGE_ES_URL"));
                assertEquals("studio-knowledge-development", services.knowledge.get("STUDIO_KNOWLEDGE_ES_INDEX_PREFIX"));
                if (yaml.equals(api)) {
                    assertEquals(secret, services.knowledge.get("STUDIO_KNOWLEDGE_ES_API_KEY"));
                    assertFalse(services.knowledge.containsKey("STUDIO_KNOWLEDGE_ES_PASSWORD"));
                } else {
                    assertEquals("dev", services.knowledge.get("STUDIO_KNOWLEDGE_ES_USER"));
                    assertEquals(secret, services.knowledge.get("STUDIO_KNOWLEDGE_ES_PASSWORD"));
                    assertFalse(services.knowledge.containsKey("STUDIO_KNOWLEDGE_ES_API_KEY"));
                }
            }
        }
        for (String invalid : List.of(endpoint, api.replace("esUser: ''", "esUser: 'dev'"),
                basic.replace("https://", "http://"), basic.replace("https://search.invalid:9200", ""),
                api.replace("studio-knowledge-development", "invalid*"))) {
            Files.writeString(file, invalid);
            var error = assertThrows(DevSettings.InvalidSetting.class,
                    () -> DevSettings.read(root, file.getParent()).validate(true));
            assertFalse(error.getMessage().contains(secret));
        }
    }

    @Test void platformOnlyDoesNotRequireRedisOrRuntime() throws Exception {
        Path file = init(true).resolve(DevSettings.FILE);
        String platform = Files.readString(file).split("runtime:")[0];
        Files.writeString(file, platform.replace("username: ''", "username: 'dev_user'")
                .replace("password: ''", "password: '" + Passwords.token() + "'"));
        var settings = DevSettings.read(root, file.getParent());
        settings.validate(false);
        try (var services = new DevServices(root, file.getParent(), settings)) {
            services.prepare(false);
            assertTrue(services.runtime.isEmpty());
            assertFalse(services.platform.containsKey("STUDIO_OFFICIAL_INTEGRATION_FILE"));
        }
        assertThrows(DevSettings.InvalidSetting.class, () -> settings.validate(true));
    }

    @Test void malformedOrUnsafeInputsFailWithoutExposingTheirContents() throws Exception {
        Path file = configured();
        String original = Files.readString(file);
        String marker = Passwords.token();
        for (String bad : List.of(original.replace("18100", "18108"),
                original.replace("127.0.0.1", "db.example.invalid"),
                original.replace("tls: false", "tls: false\n  tls: true"),
                original + "  unknown: '" + marker + "'\n", "platform: '" + marker)) {
            Files.writeString(file, bad);
            var error = assertThrows(DevSettings.InvalidSetting.class,
                    () -> DevSettings.read(root, file.getParent()).validate(true));
            assertFalse(error.getMessage().contains(marker));
        }
    }

    @Test void existingOrRemoteDatabaseCannotBeBootstrapped() throws Exception {
        Path file = configured();
        String local = Files.readString(file);
        Files.writeString(file, local.replace("127.0.0.1", "db.example.invalid")
                .replace("sslMode=REQUIRED", "sslMode=VERIFY_IDENTITY"));
        assertThrows(DevSettings.InvalidSetting.class, () -> StudioDev.run(root, "account"));
        Files.writeString(file, local);
        Files.delete(file.getParent().resolve("platform.sql"));
        assertThrows(DevSettings.InvalidSetting.class, () -> StudioDev.run(root, "account"));
    }
}
