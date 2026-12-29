package io.agentstudio.platform.dev;

import io.agentstudio.contracts.PrivateFiles;
import io.agentstudio.contracts.model.GatewayEndpoint;
import io.agentstudio.platform.config.DeploymentSecurity;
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
