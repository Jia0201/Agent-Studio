package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class SandboxPolicyTest {
    @Test void starterPolicyLoadsAndOnlyExplicitFullRaisesTheCeiling() throws Exception {
        var path = Path.of("studio-sandbox/config/policy.example.json");
        if (!Files.isRegularFile(path)) path = Path.of("..").resolve(path);
        var config = (ObjectNode) JSON.readTree(Files.readAllBytes(path));
        assertEquals("auto", new SkillScripts(config).limit("full"));
        config.remove("maxScriptMode");
        var defaults = new SkillScripts(config);
        assertEquals("auto", defaults.limit("full"));
        assertEquals("confirm", defaults.limit("confirm"));
        assertEquals("disabled", defaults.limit("disabled"));
        assertEquals("full", new SkillScripts(config.put("maxScriptMode", "full")).limit("full"));
    }
}
