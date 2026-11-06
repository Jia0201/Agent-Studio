package io.agentstudio.platform;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ModelRequestTimeoutTest {
    @TempDir Path pins;

    @Test void oldLongTimeoutResourcesStillCompileWithinTransportAndRunLimits() throws Exception {
        var json = ConfigurationStore.JSON;
        var resources = json.createObjectNode();
        resources.putArray("vaultIds");
        var model = resources.putArray("models").addObject()
            .put("id", "long-timeout").put("revision", "1").put("tenantId", "t").put("workspaceId", "w");
        var configuration = model.putObject("configuration").put("adapter", "openai");
        for (long requested : new long[]{1000, 120000, 300000, 300001, 600000, 600001, 3600000, Long.MAX_VALUE}) {
            configuration.put("requestTimeoutMs", requested);
            for (long runLimit : new long[]{1000, 300000, 600000}) {
                var definition = (ObjectNode) json.readTree(ConfigurationApiTest.DEFINITION);
                ((ObjectNode) definition.path("limits")).put("timeoutMs", runLimit);
                var member = (ObjectNode) definition.path("members").get(0);
                member.put("systemPrompt", "Controlled timeout test");
                member.putObject("model").put("id", "long-timeout").put("revision", "1");
                var saved = json.createObjectNode().put("id", "app").put("revision", requested + "-" + runLimit)
                    .put("contentSha256", "controlled");
                saved.set("definition", definition);
                var compiled = new DefinitionCompiler(resources, pins)
                    .compile(new PlatformServer.Principal("t", "w", "u"), saved);
                var pin = json.readTree(Files.readString(pins.resolve(compiled.path("model").asText().substring(7) + ".json")));
                assertEquals(Math.min(Math.min(requested, 600000), runLimit), pin.path("requestTimeoutMs").asLong());
                assertEquals(requested, configuration.path("requestTimeoutMs").asLong());
            }
        }
    }

    @Test void belowMinimumIsStillRejectedWith422() {
        for (long requested : new long[]{Long.MIN_VALUE, -1, 0, 999}) {
            var failure = assertThrows(ConfigurationStore.Failure.class, () -> ModelRequestTimeout.compatible(requested));
            assertEquals(422, failure.status);
            assertEquals("INVALID_MODEL_REQUEST_TIMEOUT", failure.getMessage());
        }
    }
}
