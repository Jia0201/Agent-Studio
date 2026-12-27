package io.agentstudio.platform.bootstrap;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.PlatformConfiguration;

import org.junit.jupiter.api.Test;

import java.util.Map;

/** Validate both boot paths' shared storage selection without connecting to MinIO. */
class KnowledgeBucketTest {
    private final ObjectNode assets = JSON.createObjectNode().put("bucket", "studio-assets");

    @Test
    void isolatesTestAndDevelopmentWithoutChangingTheBusinessBucket() {
        var test = new PlatformConfiguration(Map.of("STUDIO_ENV", "test"));
        var development = new PlatformConfiguration(Map.of("STUDIO_ENV", "development"));
        assertEquals("ai-studio-knowledge-test", WorkbenchConfiguration.knowledgeBucket(test, assets));
        assertEquals("ai-studio-knowledge-development",
                WorkbenchConfiguration.knowledgeBucket(development, assets));
        assertEquals("studio-assets", assets.path("bucket").asText());
        assertNull(WorkbenchConfiguration.knowledgeBlobs(test, null));
        assets.put("bucket", "ai-studio-knowledge-test");
        assertThrows(IllegalArgumentException.class,
                () -> WorkbenchConfiguration.knowledgeBlobs(test, assets));
    }

    @Test
    void enabledProductionRequiresAnExplicitPrivateBucket() {
        var disabled = new PlatformConfiguration(Map.of("STUDIO_ENV", "production"));
        assertNull(WorkbenchConfiguration.knowledgeBlobs(disabled, assets));
        var missing = new PlatformConfiguration(Map.of(
                "STUDIO_ENV", "production", "STUDIO_KNOWLEDGE_SERVICE_TOKEN", "fixture",
                "STUDIO_KNOWLEDGE_BUCKET", ""));
        var rejection = assertThrows(IllegalArgumentException.class,
                () -> WorkbenchConfiguration.knowledgeBlobs(missing, assets));
        assertTrue(rejection.getMessage().contains("STUDIO_KNOWLEDGE_BUCKET"));

        var configured = new PlatformConfiguration(Map.of(
                "STUDIO_ENV", "production", "STUDIO_KNOWLEDGE_BUCKET", "kb-private-prod"));
        assertEquals("kb-private-prod", WorkbenchConfiguration.knowledgeBucket(configured, assets));
        assertEquals("studio-assets", assets.path("bucket").asText());
    }

    @Test
    void rejectsSharedAndMalformedBucketsBeforeConstructingAnyClient() {
        for (String name : new String[] {"studio-assets", "studio-assets/knowledge", "KB",
                "127.0.0.1", ".invalid", "invalid-", "bad..bucket", "a".repeat(64)}) {
            var config = new PlatformConfiguration(Map.of(
                    "STUDIO_ENV", "test", "STUDIO_KNOWLEDGE_BUCKET", name));
            var rejection = assertThrows(IllegalArgumentException.class,
                    () -> WorkbenchConfiguration.knowledgeBlobs(config, assets));
            assertTrue(rejection.getMessage().contains("STUDIO_KNOWLEDGE_BUCKET"));
            assertFalse(rejection.getMessage().contains(name));
        }
    }
}
