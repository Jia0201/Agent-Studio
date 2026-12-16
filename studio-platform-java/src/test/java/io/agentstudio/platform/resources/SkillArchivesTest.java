package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.function.Executable;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** H2 compatibility views and an isolated in-memory object store. No remote services. */
class SkillArchivesTest {
    private final SkillPackagesApiTest fixture = new SkillPackagesApiTest();
    private Jdbc db;
    private Resources resources;
    private SkillWorkspaceApi workspace;
    private static final byte[] BINARY = {0, (byte) 0xff, (byte) 0x80, 42};

    @BeforeEach
    void setup() throws Exception {
        fixture.setup();
        db = fixture.db;
        resources = new Resources(db, new byte[32], Set.of());
        workspace =
                new SkillWorkspaceApi(
                        resources,
                        fixture.api.blobs,
                        new SkillWorkspaceChecks(null, Set.of(), true));
    }

    static String legacyObject(SkillPackagesApiTest fixture, SkillArchives archive,
                               com.fasterxml.jackson.databind.node.ArrayNode files) throws Exception {
        String hash = archive.hash(files);
        var payload = files.deepCopy();
        if (archive == SkillArchives.PACKAGE)
            for (var file : payload) ((ObjectNode) file).remove("size");
        fixture.api.blobs.put(archive.baseKey(fixture.actor.principal(), hash) + ".json",
                ConfigurationStore.JSON.writeValueAsBytes(payload));
        return hash;
    }

    @AfterEach
    void close() throws Exception {
        fixture.db.read(
                c -> {
                    c.createStatement().execute("SHUTDOWN");
                    return null;
                });
    }

    private ObjectNode document(String marker) throws Exception {
        var doc =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("name", "archive_test")
                        .put("description", "受控文件")
                        .put("skillType", "instruction");
        doc.putArray("files")
                .add(
                        SkillWorkspaceFiles.file(
                                "SKILL.md",
                                ("# Guide " + marker + "\n").getBytes(StandardCharsets.UTF_8)))
                .add(SkillWorkspaceFiles.file("examples/raw.bin", BINARY))
                .add(SkillWorkspaceFiles.file("examples/zero.txt", new byte[0]));
        return doc;
    }

    private JsonNode publish(String skill, String key) throws Exception {
        var current = workspace.detail(fixture.actor, skill);
        return workspace.publish(
                fixture.actor,
                skill,
                node(
                        Map.of(
                                "expectedRevision", current.path("draftRevision").asText(),
                                "contentDigest", current.path("contentDigest").asText())),
                key);
    }

    private JsonNode fixed(JsonNode release) throws Exception {
        return new ExecutionResources(resources)
                .resource(
                        fixture.actor.principal(),
                        "agent-resource",
                        node(
                                Map.of(
                                        "id",
                                        release.path("id").asText(),
                                        "revision",
                                        release.path("version").asText())));
    }

    private void rejects(String message, Executable action) {
        assertEquals(message, assertThrows(ConfigurationStore.Failure.class, action).getMessage());
    }

    @Test
    void draftReleaseAndRuntimeUseTheSameImmutableRawBytesAndPinnedIndex() throws Exception {
        var doc = document("first");
        var saved = workspace.save(fixture.actor, null, doc, "draft-first");
        String skill = saved.path("id").asText();
        assertEquals(saved, workspace.save(fixture.actor, null, doc, "draft-first"));
        assertEquals(1, fixture.writes.get());
        assertEquals(doc.path("files"), workspace.detail(fixture.actor, skill).path("files"));
        var release = publish(skill, "release-first");
        var first = fixed(release);
        assertEquals(1, fixture.writes.get());
        assertEquals("raw-v1", first.at("/manifest/storageFormat").asText());
        var archive = fixture.objects.entrySet().iterator().next();
        assertTrue(archive.getKey().endsWith(".bin"));
        byte[] expected = "# Guide first\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(expected.length + BINARY.length, archive.getValue().length);
        assertArrayEquals(
                BINARY,
                Arrays.copyOfRange(archive.getValue(), expected.length, archive.getValue().length));
        assertEquals(9, db.read(c -> rows(c, "SELECT * FROM studio_skill_file")).size());
        assertEquals(
                3,
                db.read(
                                c ->
                                        rows(
                                                c,
                                                "SELECT * FROM studio_skill_detail WHERE"
                                                        + " storage_format='raw-v1'"))
                        .size());
        var second =
                document("second").put("expectedRevision", release.path("draftRevision").asText());
        workspace.save(fixture.actor, skill, second, "draft-second");
        publish(skill, "release-second");
        var original = workspace.history(fixture.actor, skill, 1L);
        assertEquals(doc.path("files"), original.path("files"));
        var runtime = new SkillRuntimeFiles(resources, fixture.api.blobs);
        var files = runtime.resolve(fixture.actor.principal(), first);
        assertEquals(
                "base64:" + Base64.getEncoder().encodeToString(BINARY),
                files.path("examples/raw.bin").asText());
        assertEquals("", files.path("examples/zero.txt").asText());
        assertFalse(fixture.objects.keySet().stream().anyMatch(k -> k.endsWith(".json")));
    }

    @Test
    void corruptionMissingStorageOrCrossScopeCannotFallBackToHistoricalObject() throws Exception {
        var doc = document("alpha");
        String skill = workspace.save(fixture.actor, null, doc, "save-alpha").path("id").asText();
        var first = fixed(publish(skill, "publish-alpha"));
        var owner = fixture.actor.principal();
        var raw = fixture.objects.entrySet().iterator().next();
        var other = new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), "other");
        rejects(
                "SKILL_FILE_INDEX_MISMATCH",
                () -> SkillArchives.WORKSPACE.read(db, fixture.api.blobs, other, first));
        rejects(
                "SKILL_STORAGE_NOT_CONFIGURED",
                () -> new SkillRuntimeFiles(resources, null).resolve(owner, first));
        String legacyKey = raw.getKey().replace(".bin", ".json");
        fixture.objects.put(
                legacyKey, ConfigurationStore.JSON.writeValueAsBytes(doc.path("files")));
        raw.getValue()[0] ^= 1;
        rejects(
                "SKILL_ARCHIVE_MISMATCH",
                () -> new SkillRuntimeFiles(resources, fixture.api.blobs).resolve(owner, first));
        raw.getValue()[0] ^= 1;
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_skill_file SET file_size=file_size+1 WHERE"
                                        + " version_id=? AND ordinal_no=0",
                                first.path("versionId").asText()));
        rejects(
                "SKILL_FILE_INDEX_MISMATCH",
                () -> new SkillRuntimeFiles(resources, fixture.api.blobs).resolve(owner, first));
    }

    @Test
    void scriptPackageIsBinaryAndCannotBecomeExecutableByBeingStored() throws Exception {
        var packages = new SkillPackagesApi(resources, fixture.api.blobs, List.of(fixture.policy));
        var input = fixture.input();
        var saved = packages.create(fixture.actor, input);
        assertEquals(saved, packages.create(fixture.actor, input));
        assertEquals(1, fixture.writes.get());
        assertTrue(fixture.objects.keySet().iterator().next().endsWith(".bin"));
        var returned = packages.get(fixture.actor, saved.path("versionId").asText());
        assertEquals(input.path("files"), returned.path("files"));
        assertFalse(returned.has("storageFormat"));
        var fixed =
                new ExecutionResources(resources)
                        .resource(
                                fixture.actor.principal(),
                                "agent-resource",
                                node(Map.of("id", saved.path("id").asText(), "revision", "1")));
        rejects(
                "SKILL_EXECUTION_MODE_NOT_AUTHORIZED",
                () ->
                        new SkillRuntimeFiles(resources, fixture.api.blobs)
                                .resolve(fixture.actor.principal(), fixed));
    }

    @Test
    void legacyDraftRequiresOfflineMigrationAndThenPublishesWithoutRewritingObjects()
            throws Exception {
        var doc = SkillWorkspaceApi.document(document("legacy"));
        String skill = id();
        String digest = SkillWorkspaceApi.digest(doc);
        String hash =
                legacyObject(fixture, SkillArchives.WORKSPACE,
                        (com.fasterxml.jackson.databind.node.ArrayNode) doc.path("files"));
        var body = doc.deepCopy();
        body.set("files", SkillWorkspaceFiles.index(doc.path("files")));
        body.put("skillId", skill)
                .put("archiveHash", hash)
                .put("contentDigest", digest)
                .put("basePublishedRevision", 0L)
                .put("publishedRevision", 0L)
                .put("lastPublishedDigest", "");
        var original =
                db.tx(
                        c ->
                                workspace.insert(
                                        c,
                                        fixture.actor,
                                        SkillWorkspaceApi.KIND,
                                        SkillWorkspaceApi.draftId(skill),
                                        body));
        rejects("SKILL_ARCHIVE_MIGRATION_REQUIRED", () -> workspace.detail(fixture.actor, skill));
        rejects(
                "SKILL_ARCHIVE_MIGRATION_REQUIRED",
                () -> workspace.publish(
                        fixture.actor,
                        skill,
                        node(Map.of("expectedRevision", "1", "contentDigest", digest)),
                        "release-legacy"));
        assertEquals(1, fixture.writes.get());
        var store =
                new SkillPackagesApi.Blobs() {
                    public void put(String key, byte[] bytes) {
                        Assertions.fail("Must never perform an unconditional put");
                    }

                    public boolean putIfAbsent(String key, byte[] bytes) {
                        fixture.writes.incrementAndGet();
                        return fixture.objects.putIfAbsent(key, bytes.clone()) == null;
                    }

                    public byte[] get(String key) {
                        return fixture.objects.get(key);
                    }
                };
        assertEquals(
                new SkillArchiveMigration.Report(1, 0, 1, 0),
                SkillArchiveMigration.migrate(db, store, true));
        assertEquals(digest, workspace.detail(fixture.actor, skill).path("contentDigest").asText());
        assertEquals(2, fixture.writes.get());
        var first = fixed(publish(skill, "release-legacy"));
        assertEquals("raw-v1", first.at("/manifest/storageFormat").asText());
        assertEquals(hash, first.at("/manifest/workspaceArchiveHash").asText());
        assertEquals(2, fixture.writes.get());
        assertTrue(fixture.objects.keySet().stream().anyMatch(k -> k.endsWith(".json")));
        assertTrue(fixture.objects.keySet().stream().anyMatch(k -> k.endsWith(".bin")));
        assertEquals(
                doc.path("files"),
                SkillArchives.WORKSPACE.read(
                        db, fixture.api.blobs, fixture.actor.principal(), original));
        assertEquals(doc.path("files"), workspace.history(fixture.actor, skill, 1L).path("files"));
    }

    @Test
    void unavailableOrUncertainStoreNeverCreatesMetadataOrAutomaticallyReplays() throws Exception {
        var unavailable =
                new SkillWorkspaceApi(resources, null, new SkillWorkspaceChecks(null, Set.of()));
        rejects(
                "SKILL_STORAGE_NOT_CONFIGURED",
                () -> unavailable.save(fixture.actor, null, document("a"), "no-storage"));
        fixture.failStore = true;
        rejects(
                "SKILL_ARCHIVE_UNAVAILABLE",
                () -> workspace.save(fixture.actor, null, document("b"), "storage-failed"));
        assertEquals(1, fixture.writes.get());
        assertTrue(db.read(c -> rows(c, "SELECT * FROM studio_skill_detail")).isEmpty());
        assertTrue(db.read(c -> rows(c, "SELECT * FROM studio_biz_request_view")).isEmpty());
    }
}
