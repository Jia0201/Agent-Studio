package io.agentstudio.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.engine.SuiteImporter;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.security.EndpointGuard;
import io.agentstudio.eval.security.EvalAccessGuard;
import io.agentstudio.eval.security.SecretScrubber;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SecurityDefensesTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void secretScrubberMasksAllCredentialShapesAndRuntimeSecrets() {
        String raw =
                "key=sk-proj-abc1234567890xyz header=Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signature123456 "
                        + "url=https://admin:SuperPass99!@db.internal/app password=MyDbPassword123 runtime=CustomRuntimeToken999";
        String scrubbed = SecretScrubber.scrubText(raw, List.of("CustomRuntimeToken999"));

        assertFalse(scrubbed.contains("sk-proj-abc1234567890xyz"));
        assertFalse(scrubbed.contains("SuperPass99!"));
        assertFalse(scrubbed.contains("MyDbPassword123"));
        assertFalse(scrubbed.contains("CustomRuntimeToken999"));
        assertFalse(scrubbed.contains("eyJhbGciOiJIUzI1NiJ9"));
        assertTrue(scrubbed.contains(SecretScrubber.MASK));
    }

    @Test
    void secretScrubberMasksSensitiveJsonKeysAndKeyValuePairs() {
        ObjectNode node = JSON.createObjectNode();
        node.put("api_key", "sk-live-secret9876543210");
        node.put("dbPassword", "topsecret");
        node.put("safeField", "hello world");
        ObjectNode kv = JSON.createObjectNode();
        kv.put("name", "Authorization");
        kv.put("value", "Bearer hidden-token-value");
        node.set("header", kv);

        JsonNode scrubbed = SecretScrubber.scrubJson(node);
        assertEquals(SecretScrubber.MASK, scrubbed.path("api_key").asText());
        assertEquals(SecretScrubber.MASK, scrubbed.path("dbPassword").asText());
        assertEquals(SecretScrubber.MASK, scrubbed.path("header").path("value").asText());
        assertEquals("hello world", scrubbed.path("safeField").asText());
    }

    @Test
    void evalPropertiesToStringNeverLeaksSecretsOrPasswords() {
        EvalProperties props =
                new EvalProperties(
                        Map.of(
                                "STUDIO_EVAL_DB_URL", "jdbc:mysql://user:secretpass@10.0.0.5:3306/evaldb",
                                "STUDIO_EVAL_DB_PASSWORD", "UltraSecretDbPass!23",
                                "STUDIO_EVAL_JUDGE_API_KEY", "sk-proj-judgeSecretKey99999",
                                "STUDIO_PLATFORM_TOKEN", "plat-secret-token-88888",
                                "STUDIO_OBSERVABILITY_TOKEN", "obs-secret-token-77777"));

        String rendered = props.toString();
        assertFalse(rendered.contains("UltraSecretDbPass"));
        assertFalse(rendered.contains("secretpass"));
        assertFalse(rendered.contains("sk-proj-judgeSecretKey"));
        assertFalse(rendered.contains("plat-secret-token"));
        assertFalse(rendered.contains("obs-secret-token"));
        assertFalse(rendered.contains("10.0.0.5"));
    }

    @Test
    void endpointGuardBlocksUnsafeUrlsAndCleartextRemoteCredentials() {
        assertTrue(EndpointGuard.isValidEndpoint("http://127.0.0.1:18116", true));
        assertTrue(EndpointGuard.isValidEndpoint("https://api.openai.com/v1", true));
        // Cleartext HTTP with credentials off loopback must be rejected
        assertFalse(EndpointGuard.isValidEndpoint("http://api.openai.com/v1", true));
        // URL userinfo, query, fragment, or non-HTTP schemes must be rejected
        assertFalse(EndpointGuard.isValidEndpoint("https://user:pass@api.openai.com/v1", true));
        assertFalse(EndpointGuard.isValidEndpoint("https://api.openai.com/v1?key=abc", false));
        assertFalse(EndpointGuard.isValidEndpoint("file:///etc/passwd", false));
    }

    @Test
    void safeYamlBlocksArbitraryJavaGadgetDeserialization() {
        String maliciousYaml = "!!javax.script.ScriptEngineManager []";
        assertThrows(
                EvalApiException.class,
                () -> SuiteImporter.parseImport("app-1", "promptfoo_yaml", maliciousYaml, "bad"));
    }

    @Test
    void accessGuardValidatesSha256HexFormat() {
        assertThrows(IllegalArgumentException.class, () -> new EvalAccessGuard("not-a-valid-sha256"));
        String hex = EvalAccessGuard.sha256Hex("my-eval-service-token");
        assertEquals(64, hex.length());
        assertDoesNotThrow(() -> new EvalAccessGuard(hex));
    }
}
