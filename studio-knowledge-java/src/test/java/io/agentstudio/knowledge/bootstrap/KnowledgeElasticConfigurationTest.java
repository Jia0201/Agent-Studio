package io.agentstudio.knowledge.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.knowledge.elastic.KnowledgeElastic;

import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

class KnowledgeElasticConfigurationTest {
    /** Refresh just the ES beans, without starting the service or dispatching a request. */
    private static AnnotationConfigApplicationContext open(boolean enabled) {
        var context = new AnnotationConfigApplicationContext();
        var env = context.getEnvironment();
        env.setActiveProfiles("test");
        var sources = env.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        var values = new HashMap<String, Object>();
        values.put("STUDIO_ENV", "test");
        values.put("STUDIO_KNOWLEDGE_SERVICE_TOKEN", UUID.randomUUID().toString());
        values.put("STUDIO_KNOWLEDGE_BIND", "127.0.0.1");
        values.put("STUDIO_KNOWLEDGE_PORT", "18119");
        values.put("STUDIO_PLATFORM_RESOURCE_URL", "http://127.0.0.1:18100");
        values.put("STUDIO_KNOWLEDGE_WORKERS", "2");
        values.put("STUDIO_KNOWLEDGE_QUEUE", "4");
        values.put("STUDIO_KNOWLEDGE_CALLBACK_TIMEOUT_MS", "5000");
        if (enabled) {
            values.put("STUDIO_KNOWLEDGE_ES_URL", "https://search.invalid");
            values.put("STUDIO_KNOWLEDGE_ES_API_KEY", UUID.randomUUID().toString());
            values.put("STUDIO_KNOWLEDGE_ES_INDEX_PREFIX", "studio-test");
            values.put("STUDIO_KNOWLEDGE_ES_TIMEOUT_MS", "2000");
            values.put("STUDIO_KNOWLEDGE_ES_CONNECT_TIMEOUT_MS", "500");
            values.put("STUDIO_KNOWLEDGE_ES_MAX_RESPONSE_BYTES", "65536");
        }
        sources.addFirst(new MapPropertySource("test", Map.copyOf(values)));
        context.registerBean(KnowledgeProperties.class, () -> new KnowledgeProperties(env));
        context.register(KnowledgeElasticConfiguration.class);
        context.refresh();
        return context;
    }

    @Test
    void startsAndClosesOneClientOnlyWhenConfigured() {
        try (var unused = open(false)) {
            assertTrue(unused.getBeansOfType(RestClient.class).isEmpty());
            assertFalse(unused.getBean(KnowledgeElastic.class).configured());
        }
        RestClient managed;
        try (var enabled = open(true)) {
            managed = enabled.getBean(RestClient.class);
            assertTrue(managed.isRunning());
            assertEquals(1, managed.getNodes().size());
            assertTrue(enabled.getBean(KnowledgeElastic.class).configured());
        }
        assertFalse(managed.isRunning());
    }
}
