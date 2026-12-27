package io.agentstudio.platform.migration;

import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.persistence.shard.ModelEventShards;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/** Emit the single fresh-install SQL script. Never connects to a database. */
public final class PlatformBaseline {
    private PlatformBaseline() {}

    public static String ddl(String catalog) throws Exception {
        // ModelEventShards validates the identifier before any interpolation.
        String shards = ModelEventShards.ddl(catalog);
        var sql = new StringBuilder("CREATE DATABASE ").append(catalog)
                .append(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;\nUSE ")
                .append(catalog).append(";\n");
        for (var name : List.of("schema", "organization", "model-attempt", "values",
                "resource-details", "compiled", "agent-builder", "user-model-defaults",
                "model-gateway", "experience", "experience-preview", "grants")) {
            sql.append(resource(name)).append('\n');
        }
        // The reserved seed ID is distinct from runtime Snowflake nodes.
        return sql.append(shards).append("\nINSERT INTO studio_schema_check (id,schema_code,source_count)")
                .append(" VALUES (1326339588096000100,'").append(PlatformSchema.VERIFIED_VERSION)
                .append("',0);\n").toString();
    }

    private static String resource(String name) throws IOException {
        try (var input = PlatformBaseline.class.getResourceAsStream("/db/platform/" + name + ".sql")) {
            return new String(Objects.requireNonNull(input, name).readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
