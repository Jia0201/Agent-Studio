package io.agentstudio.observability.config;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.observability.persistence.ObservationSchema;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class ObservabilityProductionConfigTest {
    @Test
    void noRuntimeProfileFallsBackToAnEmbeddedOrSharedDatabase() {
        String url = "jdbc:mysql://db.example/studio_obs_test?sslMode=REQUIRED";
        var props = new ObservabilityProperties();
        props.setNodeId(201);
        props.setDbUser("observer");
        props.setDbPassword(UUID.randomUUID().toString());
        assertFalse(props.isAutoInitSchema());
        assertTrue(props.isVerifySchema());
        for (String profile : new String[]{"development", "test", "production"}) {
            props.setEnv(profile);
            for (String invalid : new String[]{"", "jdbc:h2:mem:observability", "jdbc:h2:file:local",
                    url.replace("studio_obs_test", "agent_studio_test"), url.replace("REQUIRED", "DISABLED"),
                    url + "&sslMode=VERIFY_IDENTITY", url + "&user=root"}) {
                props.setDbUrl(invalid);
                assertThrows(IllegalArgumentException.class, props::afterPropertiesSet);
            }
            props.setDbUrl(url.replace("REQUIRED", "VERIFY_IDENTITY"));
            assertDoesNotThrow(props::afterPropertiesSet);
            props.setAutoInitSchema(true);
            assertThrows(IllegalArgumentException.class, props::afterPropertiesSet);
            props.setAutoInitSchema(false);
            props.setVerifySchema(false);
            assertThrows(IllegalArgumentException.class, props::afterPropertiesSet);
            props.setVerifySchema(true);
        }
        props.setDbUrl(url);
        assertThrows(IllegalArgumentException.class, props::afterPropertiesSet);
        props.setEnv("test");
        assertDoesNotThrow(props::afterPropertiesSet);
        for (String invalid : new String[]{"", "root", "SA"}) {
            props.setDbUser(invalid);
            assertThrows(IllegalArgumentException.class, props::afterPropertiesSet);
        }
        props.setDbUser("observer");
        props.setDbPassword("");
        assertThrows(IllegalArgumentException.class, props::afterPropertiesSet);
    }

    @Test
    void initializationRejectsWrongEnvironmentAndSchemaBeforeConnecting() {
        var props = new ObservabilityProperties();
        props.setNodeId(201);
        props.setDbUser("observer");
        props.setDbPassword(UUID.randomUUID().toString());
        props.setEnv("production");
        props.setDbUrl("jdbc:mysql://unit.invalid/studio_obs_test?sslMode=VERIFY_IDENTITY");
        assertThrows(IllegalArgumentException.class, () -> ObservationSchema.initializeEmptyTestDatabase(props));
        props.setEnv("development");
        assertThrows(IllegalArgumentException.class, () -> ObservationSchema.initializeEmptyTestDatabase(props));
        props.setEnv("test");
        props.setDbUrl("jdbc:mysql://unit.invalid/studio_obs_other?sslMode=VERIFY_IDENTITY");
        assertThrows(IllegalArgumentException.class, () -> ObservationSchema.initializeEmptyTestDatabase(props));
    }

    @Test
    void productionRequiresDedicatedVerifiedMysqlAndNoInitialization() {
        var props = new ObservabilityProperties();
        props.setNodeId(201);
        String url = "jdbc:mysql://db.example/studio_obs_preview?sslMode=VERIFY_IDENTITY";
        props.setEnv("production");
        props.setDbUser("observer");
        props.setDbPassword(UUID.randomUUID().toString());
        props.setDbUrl(url);
        props.setAutoInitSchema(false);
        props.setVerifySchema(true);
        props.setRedactPii(true);
        props.afterPropertiesSet();
        for (int invalidNode : new int[]{0, -1, 1024}) {
            props.setNodeId(invalidNode);
            assertThrows(IllegalArgumentException.class, props::afterPropertiesSet);
        }
        props.setNodeId(201);
        for (String bad : new String[]{"jdbc:h2:mem:test", url + "&sslMode=DISABLED",
                url.replace("VERIFY_IDENTITY", "DISABLED"), url + "&user=root",
                url.replace("studio_obs_preview", "studio_eval_preview")}) {
            props.setDbUrl(bad);
            assertThrows(IllegalArgumentException.class, props::afterPropertiesSet);
        }
        props.setDbUrl(url);
        props.setAutoInitSchema(true);
        assertThrows(IllegalArgumentException.class, props::afterPropertiesSet);
        props.setAutoInitSchema(false);
        props.setDbUser("root");
        assertThrows(IllegalArgumentException.class, props::afterPropertiesSet);
    }
}
