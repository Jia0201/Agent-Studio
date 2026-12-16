package io.agentstudio.platform.resources;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

/** An unimplemented memory policy must never silently become an ordinary chat. */
class MemoryPolicyBoundaryTest {
    @TempDir Path pins;
    final WorkspacePrincipal principal = new WorkspacePrincipal("t", "w", "u");

    ObjectNode saved(String mode, boolean bound) throws Exception {
        var definition =
                (ObjectNode) ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
        var member = (ObjectNode) definition.path("members").get(0);
        member.put("systemPrompt", "Controlled instructions");
        member.putObject("model").put("id", "controlled").put("revision", "1");
        var options =
                definition
                        .putObject("presentation")
                        .putObject("members")
                        .putObject(member.path("key").asText());
        if (mode != null) options.put("memoryWrite", mode);
        var ids = options.putArray("memoryResourceIds");
        if (bound) ids.add("00000000-0000-0000-0000-000000000001");
        var result =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("id", "app")
                        .put("revision", "1")
                        .put("contentSha256", "controlled");
        result.set("definition", definition);
        return result;
    }

    DefinitionCompiler compiler() {
        var resources = ConfigurationStore.JSON.createObjectNode();
        resources.putArray("vaultIds");
        resources
                .putArray("models")
                .addObject()
                .put("id", "controlled")
                .put("revision", "1")
                .put("tenantId", "t")
                .put("workspaceId", "w")
                .put("userId", "u")
                .putObject("configuration")
                .put("modelName", "controlled")
                .put("credentialRef", "controlled-reference");
        return CompilerFixture.create(resources, pins);
    }

    @Test
    void offAndAbsentRemainExecutableButAppendReplyNeverDisappears() throws Exception {
        assertNotNull(compiler().compile(principal, saved(null, false)));
        assertNotNull(compiler().compile(principal, saved("off", false)));
        for (String mode : List.of("off", "append_reply"))
            for (boolean bound : List.of(false, true)) {
                if (mode.equals("off") && !bound) continue;
                var input = saved(mode, bound);
                assertEquals(
                        "MEMORY_RESOURCE_INTEGRATION_PENDING",
                        assertThrows(
                                        ConfigurationStore.Failure.class,
                                        () -> compiler().compile(principal, input))
                                .getMessage());
            }
    }

    @Test
    void anOldCachedDefinitionCannotBypassTheMemoryPolicyCheck() throws Exception {
        var input = saved("append_reply", false);
        String key = ConfigurationStore.hash("compiler-team-v1/t/w/u/app/1/controlled");
        Files.writeString(
                pins.resolve("definition-" + key + ".json"),
                "{\"name\":\"old compiled definition omitted append_reply\"}");
        assertEquals(
                "MEMORY_RESOURCE_INTEGRATION_PENDING",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> compiler().compile(principal, input))
                        .getMessage());
    }

    @Test
    void aBooleanOrUnknownModeIsNotAcceptedAsTheLegacyEnum() throws Exception {
        for (String mode : List.of("true", "false", "append", "")) {
            var input = saved(mode, false);
            assertEquals(
                    "INVALID_MEMORY_WRITE_MODE",
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () -> compiler().compile(principal, input))
                            .getMessage());
        }
        for (boolean mode : List.of(false, true)) {
            var input = saved("off", false);
            String member = input.at("/definition/members/0/key").asText();
            ((ObjectNode) input.at("/definition/presentation/members").path(member))
                    .put("memoryWrite", mode);
            assertEquals(
                    "INVALID_MEMORY_WRITE_MODE",
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () -> compiler().compile(principal, input))
                            .getMessage());
        }
    }
}
