package io.agentstudio.platform.compilation;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Synthetic JUnit fixtures that inspect the generated model bytes in their own temporary directory. */
public final class CompilerFixture {
    private CompilerFixture() {}

    public static DefinitionCompiler create(JsonNode catalog, Path output) {
        return new DefinitionCompiler(catalog, null, new DefinitionCompiler.SnapshotStore() {
            @Override
            public JsonNode find(WorkspacePrincipal owner, JsonNode saved, String key) throws Exception {
                Path file = output.resolve("definition-" + key + ".json");
                if (!Files.exists(file)) return null;
                return SnapshotStorage.decode(Files.readString(file), null, key);
            }

            @Override
            public void save(WorkspacePrincipal owner, JsonNode saved, String key,
                    String definition, Map<String, String> pins) throws Exception {
                Files.createDirectories(output);
                for (var pin : pins.entrySet())
                    Files.writeString(output.resolve(pin.getKey() + ".json"), pin.getValue());
                Files.writeString(output.resolve("definition-" + key + ".json"),
                        SnapshotStorage.encode(JSON.readTree(definition), null, key));
            }
        });
    }
}
