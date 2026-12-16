package io.agentstudio.platform.migration;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LegacySnapshotsTest {
    @Test
    void evenSameUserPinsMustMatchDeploymentAndBothFrozenDependencies() throws Exception {
        var reference = (ObjectNode) JSON.readTree("""
                {"id":"d","revision":"2","dependencies":{"provider":{"id":"p","revision":"4"},
                 "credential":{"id":"c","revision":"6"}}}
                """);
        var pin = (ObjectNode) JSON.readTree("""
                {"source":{"deploymentId":"d","deploymentRevision":2,"providerId":"p",
                 "providerRevision":4,"credentialId":"c","credentialRevision":6}}
                """);
        LegacySnapshots.checkBinding(reference, pin);
        for (var part : List.of("deployment", "provider", "credential")) {
            for (var field : List.of("Id", "Revision")) {
                var altered = pin.deepCopy();
                ((ObjectNode) altered.path("source")).put(part + field, "9");
                var error = assertThrows(ConfigurationStore.Failure.class,
                        () -> LegacySnapshots.checkBinding(reference, altered));
                assertEquals("SNAPSHOT_MODEL_MISMATCH", error.getMessage());
            }
        }
        assertThrows(ConfigurationStore.Failure.class,
                () -> LegacySnapshots.checkBinding(reference, JSON.createObjectNode()));
        // Early definitions have only a deployment reference. Its version still has to match.
        reference.remove("dependencies");
        LegacySnapshots.checkBinding(reference, pin);
        reference.put("revision", "3");
        assertThrows(ConfigurationStore.Failure.class, () -> LegacySnapshots.checkBinding(reference, pin));
    }

    @Test
    void sharedPinsPreserveEveryMemberAndCannotBeSubstitutedAtTheEntry(@TempDir Path directory)
            throws Exception {
        var catalog = JSON.createObjectNode();
        catalog.putArray("vaultIds");
        catalog.putArray("models").addObject().put("tenantId", "t").put("workspaceId", "w")
                .put("id", "demo").put("revision", "1").putObject("configuration")
                .put("modelName", "demo").put("credentialRef", "TEST_ONLY");
        var definition = (ObjectNode) JSON.readTree(ConfigurationApiTest.DEFINITION);
        var entry = (ObjectNode) definition.at("/members/0");
        entry.put("systemPrompt", "Explain").putObject("model").put("id", "demo").put("revision", "1");
        definition.withArray("members").add(entry.deepCopy().put("key", "worker").put("name", "worker"));
        entry.withArray("allowTargets").add("worker");
        var saved = JSON.createObjectNode().put("id", "app").put("revision", 1).put("contentSha256", "test");
        saved.set("definition", definition);
        var compiled = (ObjectNode) CompilerFixture.create(catalog, directory).fixedTeams(true)
                .compile(new WorkspacePrincipal("t", "w", "u"), saved);
        var pins = LegacySnapshots.pins(compiled, definition);
        assertEquals(1, pins.size());
        assertEquals(2, pins.values().iterator().next().size());
        var wrongRoot = compiled.deepCopy().put("model", "studio:" + "0".repeat(64));
        assertThrows(ConfigurationStore.Failure.class, () -> LegacySnapshots.pins(wrongRoot, definition));
        ((ObjectNode) definition.at("/members/1")).put("key", "unknown");
        assertThrows(ConfigurationStore.Failure.class, () -> LegacySnapshots.pins(compiled, definition));
    }
}
