package io.agentstudio.platform.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Process Spring configuration files only, without creating a context or starting the platform. */
class PlatformEvaluationPropertiesTest {
    @Test
    void externalYamlOverridesPackagedValuesAndProcessValuesWin(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("application.yaml"), """
                STUDIO_EVAL_PROXY_ENABLED: true
                STUDIO_EVAL_PORT: 19555
                STUDIO_EVAL_MODEL_TIMEOUT_MS: 45000
                STUDIO_EVAL_ROLE_TIMEOUT_MS: 50000
                STUDIO_EVAL_SEED_PROMPT: |
                  seed from file
                  line two
                STUDIO_EVAL_JUDGE_PROMPT: judge from file
                """);
        var env = new StandardEnvironment();
        var sources = env.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.addFirst(new MapPropertySource("controlled", Map.of(
                "spring.config.location", "classpath:/application.yaml",
                "spring.config.additional-location", directory.toUri().toString(),
                "STUDIO_SNOWFLAKE_NODE", "1",
                "STUDIO_EVAL_PORT", "19999",
                "STUDIO_EVAL_JUDGE_PROMPT", "judge from process")));
        ConfigDataEnvironmentPostProcessor.applyTo(env);
        var app = new PlatformApplication();
        var platform = app.platformConfiguration(env);
        var settings = app.evaluationConfiguration(platform);
        assertSame(platform.evaluation(), settings);
        assertTrue(settings.proxyEnabled());
        assertEquals("http://127.0.0.1:19999", settings.url());
        assertEquals(45000, settings.modelTimeoutMs());
        assertEquals(50000, settings.roleTimeoutMs());
        assertEquals(400, settings.pollIntervalMs());
        assertEquals("seed from file\nline two", settings.seedPrompt());
        assertEquals("judge from process", settings.judgePrompt());
        assertNull(platform.value("STUDIO_EVAL_SERVICE_TOKEN"));
        assertEquals("studio-platform-java", env.getProperty("spring.application.name"));
    }
}
