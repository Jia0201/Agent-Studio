package io.agentstudio.platform.config;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

class DeploymentSecurityTest {
    @TempDir Path temp;

    @Test
    void productionRequiresApplicationIdentityAndVerifiedDatabase() {
        var settings = new HashMap<>(Map.of("STUDIO_ENV", "production",
                "STUDIO_MYSQL_USER", "studio_service", "STUDIO_MYSQL_URL",
                "jdbc:mysql://db.example/studio?sslMode=VERIFY_IDENTITY&connectTimeout=3000"));
        DeploymentSecurity.database(settings);
        settings.put("STUDIO_MYSQL_USER", "ROOT");
        assertThrows(IllegalArgumentException.class, () -> DeploymentSecurity.database(settings));
        settings.put("STUDIO_MYSQL_USER", "studio_service");
        for (String query : new String[]{"useSSL=true", "sslMode=REQUIRED",
                "sslMode=VERIFY_IDENTITY&allowMultiQueries=true",
                "sslMode=VERIFY_IDENTITY&user=root", "sslMode=VERIFY_IDENTITY&sslMode=DISABLED"}) {
            settings.put("STUDIO_MYSQL_URL", "jdbc:mysql://db.example/studio?" + query);
            assertThrows(IllegalArgumentException.class, () -> DeploymentSecurity.database(settings));
        }
    }

    @Test
    void productionRefusesMockPrincipalsTestDestinationsAndInlineMasterKeys() throws Exception {
        var key = new byte[32];
        new SecureRandom().nextBytes(key);
        var file = temp.resolve("key");
        Files.writeString(file, Base64.getEncoder().encodeToString(key));
        var env = new HashMap<>(Map.of("STUDIO_ENV", "production",
                "STUDIO_RESOURCE_KEY_FILE", file.toString(),
                "STUDIO_MODEL_ALLOWED_ORIGINS", "https://models.example"));
        var config = new PlatformConfiguration(env);
        var account = ConfigurationStore.JSON.createObjectNode().put("secureCookie", true);
        account.putArray("origins").add("https://studio.example");
        DeploymentSecurity.account(config, account);
        assertArrayEquals(key, DeploymentSecurity.resourceKey(config, account));
        var resources = new Resources(null, key, Set.of(), DeploymentSecurity.modelOrigins(config));
        resources.modelEndpoint("https://models.example/v1");
        resources.modelEndpoint("https://MODELS.example:443/v1");
        for (var url : new String[]{"https://other.example/", "https://models.example:9090/v1",
                "https://models.example.other.example/", "http://localhost:8080/"})
            assertThrows(ConfigurationStore.Failure.class, () -> resources.modelEndpoint(url));
        env.put("STUDIO_PRINCIPALS_FILE", "dummy");
        assertThrows(IllegalArgumentException.class,
                () -> DeploymentSecurity.account(new PlatformConfiguration(env), account));
        account.put("encryptionKey", "dummy");
        assertThrows(IllegalArgumentException.class, () -> DeploymentSecurity.account(config, account));
        account.remove("encryptionKey");
        account.putArray("testEndpoints").add("http://localhost:1010");
        assertThrows(IllegalArgumentException.class, () -> DeploymentSecurity.account(config, account));
    }

    @Test
    void productionAcceptsOnlyLoopbackOrTheConfiguredIngress() throws Exception {
        var env = new HashMap<>(Map.of("STUDIO_ENV", "production"));
        var local = DeploymentSecurity.ingress(new PlatformConfiguration(env));
        var peer = java.net.InetAddress.getByName("192.0.2.7");
        assertTrue(local.test(java.net.InetAddress.getLoopbackAddress()));
        assertFalse(local.test(peer));
        env.put("STUDIO_TRUSTED_INGRESS_ADDRESSES", "192.0.2.7,2001:db8::7");
        var pins = DeploymentSecurity.ingress(new PlatformConfiguration(env));
        assertTrue(pins.test(peer));
        assertTrue(pins.test(java.net.InetAddress.getByName("2001:db8::7")));
        assertFalse(pins.test(java.net.InetAddress.getByName("192.0.2.8")));
        for (var bad : new String[]{"0.0.0.0", "*", "::", "external.example", "192.0.2.0/24"}) {
            env.put("STUDIO_TRUSTED_INGRESS_ADDRESSES", bad);
            assertThrows(IllegalArgumentException.class, () -> DeploymentSecurity.ingress(new PlatformConfiguration(env)));
        }
    }
}
