package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.junit.jupiter.api.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** H2 relational tables and a synthetic in-memory object store. No server access. */
class SkillArchiveMigrationTest {
    private final SkillPackagesApiTest fixture = new SkillPackagesApiTest();
    private Jdbc db;
    private Resources resources;
    private SkillWorkspaceApi workspace;
    private int attempts;
    private int reads;
    private boolean uncertain;
    private final SkillPackagesApi.Blobs blobs =
            new SkillPackagesApi.Blobs() {
                public void put(String key, byte[] bytes) {
                    Assertions.fail("Must never perform an unconditional put");
                }

                public boolean putIfAbsent(String key, byte[] bytes) throws Exception {
                    attempts++;
                    boolean created = fixture.objects.putIfAbsent(key, bytes.clone()) == null;
                    if (uncertain) throw new IOException("simulated unknown result");
                    return created;
                }

                public byte[] get(String key) {
                    reads++;
                    return fixture.objects.get(key);
                }
            };

    @BeforeEach
    void setup() throws Exception {
        fixture.setup();
        db = fixture.db;
        resources = new Resources(db, new byte[32], Set.of());
        workspace =
                new SkillWorkspaceApi(
                        resources, blobs, new SkillWorkspaceChecks(null, Set.of(), true));
    }

    @AfterEach
    void close() throws Exception {
        fixture.db.read(
                c -> {
                    c.createStatement().execute("SHUTDOWN");
                    return null;
                });
    }

    private JsonNode draft() throws Exception {
        var doc =
                SkillWorkspaceApi.document(
                        node(
                                Map.of(
                                        "name",
                                        "draft",
                                        "description",
                                        "test",
                                        "skillType",
                                        "instruction",
                                        "files",
                                        List.of(
                                                SkillWorkspaceFiles.file(
                                                        "SKILL.md", new byte[] {65, 66}),
                                                SkillWorkspaceFiles.file(
                                                        "docs/b.bin",
                                                        new byte[] {0, (byte) 255})))));
        var files = (ArrayNode) doc.path("files");
        String hash =
                SkillArchivesTest.legacyObject(fixture, SkillArchives.WORKSPACE, files);
        String skill = id();
        var body = doc.deepCopy();
        body.set("files", SkillWorkspaceFiles.index(files));
        body.put("skillId", skill)
                .put("archiveHash", hash)
                .put("contentDigest", SkillWorkspaceApi.digest(doc))
                .put("basePublishedRevision", 0L)
                .put("publishedRevision", 0L)
                .put("lastPublishedDigest", "");
        return db.tx(
                c ->
                        workspace.insert(
                                c,
                                fixture.actor,
                                SkillWorkspaceApi.KIND,
                                SkillWorkspaceApi.draftId(skill),
                                body));
    }

    private JsonNode legacyPackage() throws Exception {
        ObjectNode manifest = fixture.input();
        var files = SkillWorkspaceFiles.normalize(manifest.path("files"));
        SkillArchivesTest.legacyObject(fixture, SkillArchives.PACKAGE, files);
        manifest.remove(List.of("idempotencyKey", "files"));
        manifest.put("executionMode", "sandbox").put("scriptsDeclared", true);
        var body =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("type", "skill")
                        .put("name", "order_policy")
                        .put("executionMode", "sandbox")
                        .put("scriptsDeclared", true)
                        .put("readOnly", false)
                        .put("status", "ready");
        body.set("manifest", manifest);
        return db.tx(c -> workspace.insert(c, fixture.actor, "agent-resource", id(), body));
    }

    private List<Map<String, Object>> read(String sql) throws Exception {
        return db.read(c -> rows(c, sql));
    }

    @Test
    void dryRunPreservesAllDataAndApplyKeepsSnapshotAndExistingIndexIds() throws Exception {
        var draft = draft();
        var packageVersion = legacyPackage();
        var snapshots = read("SELECT * FROM studio_res_version_view ORDER BY id");
        var before = read("SELECT * FROM studio_skill_file ORDER BY id");
        var objects = Map.copyOf(fixture.objects);
        var expectedFiles =
                ConfigurationStore.JSON.readTree(
                        objects.get(SkillArchives.WORKSPACE.baseKey(
                                fixture.actor.principal(), draft.path("archiveHash").asText()) + ".json"));
        var packages = new SkillPackagesApi(resources, blobs, List.of(fixture.policy));
        String version = packageVersion.path("versionId").asText();
        assertEquals(
                "SKILL_ARCHIVE_MIGRATION_REQUIRED",
                assertThrows(ConfigurationStore.Failure.class, () -> packages.get(fixture.actor, version))
                        .getMessage());
        assertEquals(0, reads);
        assertEquals(
                new SkillArchiveMigration.Report(2, 0, 0, 2),
                SkillArchiveMigration.migrate(db, blobs, false));
        assertEquals(objects, fixture.objects);
        assertEquals(before, read("SELECT * FROM studio_skill_file ORDER BY id"));
        assertEquals(0, attempts);
        assertEquals(
                new SkillArchiveMigration.Report(2, 0, 2, 2),
                SkillArchiveMigration.migrate(db, blobs, true));
        assertEquals(2, attempts);
        assertEquals(4, fixture.objects.size());
        objects.forEach((k, v) -> assertSame(v, fixture.objects.get(k)));
        assertEquals(snapshots, read("SELECT * FROM studio_res_version_view ORDER BY id"));
        assertTrue(read("SELECT * FROM studio_skill_file ORDER BY id").containsAll(before));
        assertEquals(4, read("SELECT * FROM studio_skill_file").size());
        assertEquals(
                new SkillArchiveMigration.Report(0, 2, 0, 0),
                SkillArchiveMigration.migrate(db, blobs, true));
        assertEquals(2, attempts);
        // Remove only the synthetic old objects: old snapshots now resolve through the file index.
        objects.keySet().forEach(fixture.objects::remove);
        assertEquals(
                expectedFiles,
                SkillArchives.WORKSPACE.read(db, blobs, fixture.actor.principal(), draft));
        var restored = packages.get(fixture.actor, version);
        assertEquals(version, restored.path("versionId").asText());
        assertEquals(packageVersion.path("contentHash"), restored.path("contentHash"));
        assertEquals(fixture.input().path("files"), restored.path("files"));
    }

    @Test
    void legacyDraftAndReleaseShareAnObjectAndPreserveThePinnedRuntimeInput() throws Exception {
        var draft = draft();
        var body =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("name", "draft")
                        .put("type", "skill")
                        .put("executionMode", "instruction_only")
                        .put("scriptsDeclared", false);
        body.putObject("manifest")
                .put("name", "draft")
                .put("description", "test")
                .put("instructions", "AB")
                .put("executionMode", "instruction_only")
                .put("scriptsDeclared", false)
                .put("workspaceArchiveHash", draft.path("archiveHash").asText())
                .put("workspaceContentDigest", draft.path("contentDigest").asText())
                .set("files", draft.path("files"));
        var fixed =
                db.tx(
                        c ->
                                workspace.insert(
                                        c,
                                        fixture.actor,
                                        "agent-resource",
                                        draft.path("skillId").asText(),
                                        body));
        var runtime = new SkillRuntimeFiles(resources, blobs);
        assertEquals(
                "SKILL_ARCHIVE_MIGRATION_REQUIRED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> runtime.resolve(fixture.actor.principal(), fixed))
                        .getMessage());
        assertEquals(0, reads);
        assertEquals(
                new SkillArchiveMigration.Report(2, 0, 1, 0),
                SkillArchiveMigration.migrate(db, blobs, true));
        assertEquals(1, attempts);
        fixture.objects.keySet().removeIf(k -> k.endsWith(".json"));
        assertEquals(
                node(Map.of("docs/b.bin", "base64:AP8=")),
                runtime.resolve(fixture.actor.principal(), fixed));
    }

    @Test
    void noFallbackToLegacyWhenAnUpgradedObjectIsLost() throws Exception {
        var fixed = draft();
        SkillArchiveMigration.migrate(db, blobs, true);
        fixture.objects.keySet().removeIf(k -> k.endsWith(".bin"));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> SkillArchives.WORKSPACE.read(db, blobs, fixture.actor.principal(), fixed));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> SkillArchiveMigration.migrate(db, blobs, false));
        assertEquals(1, attempts);
    }

    @Test
    void mismatchingDestinationAndWrongScopeAreNeverOverwritten() throws Exception {
        var fixed = draft();
        var key =
                SkillArchives.WORKSPACE.key(
                        fixture.actor.principal(), fixed.path("archiveHash").asText());
        byte[] other = {7};
        fixture.objects.put(key, other);
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> SkillArchiveMigration.migrate(db, blobs, true));
        assertSame(other, fixture.objects.get(key));
        db.tx(c -> update(c, "UPDATE studio_res_item_view SET space_id='wrong'"));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> SkillArchiveMigration.migrate(db, blobs, true));
        assertEquals(0, attempts);
        assertTrue(
                read("SELECT * FROM studio_skill_detail WHERE storage_format IS NOT NULL")
                        .isEmpty());
    }

    @Test
    void lostAcknowledgementLeavesDatabaseUnchangedAndRequiresExplicitReconciliation()
            throws Exception {
        legacyPackage();
        uncertain = true;
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> SkillArchiveMigration.migrate(db, blobs, true));
        assertEquals(1, attempts);
        assertTrue(
                read("SELECT * FROM studio_skill_detail WHERE storage_format IS NOT NULL")
                        .isEmpty());
        assertTrue(read("SELECT * FROM studio_skill_file").isEmpty());
        assertEquals(
                new SkillArchiveMigration.Report(1, 0, 0, 2),
                SkillArchiveMigration.migrate(db, blobs, false));
        assertEquals(
                new SkillArchiveMigration.Report(1, 0, 0, 2),
                SkillArchiveMigration.migrate(db, blobs, true));
        assertEquals(1, attempts);
    }

    @Test
    void staleIndexFailsClosedBeforeUpload() throws Exception {
        draft();
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> SkillArchiveMigration.migrate(db, null, true));
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_skill_file SET file_size=file_size+1 WHERE"
                                        + " ordinal_no=0"));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> SkillArchiveMigration.migrate(db, blobs, true));
        assertEquals(0, attempts);
    }

    @Test
    void invalidLegacyPackageCannotReachRawStorage() throws Exception {
        legacyPackage();
        String key = fixture.objects.keySet().iterator().next();
        fixture.objects.put(key, new byte[] {91, 93});
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> SkillArchiveMigration.migrate(db, blobs, true));
        assertEquals(0, attempts);
    }
}
