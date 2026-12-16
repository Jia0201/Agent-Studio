package io.agentstudio.platform.migration;


import com.zaxxer.hikari.HikariDataSource;

import io.agentstudio.platform.config.DatabaseConfiguration;
import io.agentstudio.platform.config.DeploymentSecurity;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.resources.LegacyCredentialUpgrade;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SkillArchiveMigration;
import io.agentstudio.platform.resources.SkillPackagesApi;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.persistence.StudioIds;
import io.agentstudio.platform.persistence.shard.ModelEventShards;

import java.util.*;

/** Explicit, offline maintenance. Ordinary startup performs no DDL. */
public final class PlatformMaintenance {
    private PlatformMaintenance() {}

    public static void main(String[] args) throws Exception {
        // This entry runs outside Spring Boot. Keep pool settings and SQL parameters private.
        if (org.slf4j.LoggerFactory.getILoggerFactory()
                instanceof ch.qos.logback.classic.LoggerContext ctx)
            ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
                    .setLevel(ch.qos.logback.classic.Level.WARN);
        if (args.length == 2 && args[0].equals("schema-ddl")) {
            System.out.print(PlatformBaseline.ddl(args[1]));
            return;
        }
        if (args.length == 2 && args[0].equals("shard-ddl")) {
            System.out.print(ModelEventShards.ddl(args[1]));
            return;
        }
        StudioIds.configure(Integer.parseInt(System.getenv("STUDIO_SNOWFLAKE_NODE")));
        boolean classify = Arrays.equals(args, new String[] {"model-snapshots", "classify"});
        boolean files = classify || args.length == 2 && Set.of("model-snapshots", "skill-archives", "credential-masks", "snapshot-headers").contains(args[0])
                && Set.of("dry-run", "apply-frozen").contains(args[1]);
        if (!files) throw new IllegalArgumentException("Unknown maintenance command");
        try (var pool = new HikariDataSource(DatabaseConfiguration.from(System.getenv()))) {
            var config = new PlatformConfiguration(System.getenv());
            boolean apply = "apply-frozen".equals(args[1]);
            var db = new Jdbc(pool, PlatformSchema.check(pool));
            if ("skill-archives".equals(args[0])) {
                var asset = config.document("STUDIO_ASSET_CONFIG_FILE");
                var blobs = SkillPackagesApi.minio(asset.path("endpoint").asText(),
                        asset.path("accessKey").asText(), asset.path("secretKey").asText(),
                        asset.path("bucket").asText());
                System.out.println(SkillArchiveMigration.migrate(db, blobs, apply));
            } else {
                var resources = new Resources(db, DeploymentSecurity.resourceKey(config,
                        ConfigurationStore.JSON.createObjectNode()), Set.of(),
                        DeploymentSecurity.modelOrigins(config));
                if ("credential-masks".equals(args[0])) {
                    System.out.println(LegacyCredentialUpgrade.migrate(resources, apply));
                } else if ("snapshot-headers".equals(args[0])) {
                    System.out.println(LegacySnapshotUpgrade.migrate(resources, apply));
                } else {
                    var directory = java.nio.file.Path.of(config.required("STUDIO_MODEL_PIN_DIRECTORY"));
                    String file = config.value("STUDIO_LEGACY_PIN_OWNERS_FILE");
                    var bindings = file == null ? null : java.nio.file.Path.of(file);
                    if (classify) {
                        var output = java.nio.file.Path.of(config.required("STUDIO_CLASSIFIED_PIN_DIRECTORY"));
                        System.out.println(LegacySnapshots.classify(resources, directory, output, bindings));
                    } else {
                        System.out.println(LegacySnapshots.migrate(resources, directory, apply, bindings));
                    }
                }
            }
        } catch (Exception error) {
            // Never log JDBC errors or request payloads containing private data.
            System.err.println("Maintenance stopped: " + error.getClass().getSimpleName());
            System.exit(1);
        }
    }
}
