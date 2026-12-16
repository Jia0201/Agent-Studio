package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.junit.jupiter.api.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

class SkillWorkspaceApiTest {
    SkillPackagesApiTest fixture;
    SkillWorkspaceApi api;

    @BeforeEach
    void setup() throws Exception {
        fixture = new SkillPackagesApiTest();
        fixture.setup();
        fixture.db.read(
                c -> {
                    c.createStatement().execute(io.agentstudio.platform.persistence.H2Json.INSTALL);
                    return null;
                });
        api =
                new SkillWorkspaceApi(
                        fixture.resources,
                        fixture.api.blobs,
                        new SkillWorkspaceChecks(null, Set.of()));
    }

    ObjectNode doc(String type) throws Exception {
        var d =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("name", "controlled_policy")
                        .put("description", "用途")
                        .put("skillType", type);
        d.putArray("files")
                .add(
                        SkillWorkspaceFiles.file(
                                "SKILL.md",
                                "# Safe instructions\n".getBytes(StandardCharsets.UTF_8)));
        return d;
    }

    JsonNode save(JsonNode d, String key) throws Exception {
        return api.save(fixture.actor, null, d, key);
    }

    JsonNode detail(JsonNode saved) throws Exception {
        return api.detail(fixture.actor, saved.path("id").asText());
    }

    ObjectNode pubInput(JsonNode state) {
        return ConfigurationStore.JSON
                .createObjectNode()
                .put("expectedRevision", state.path("draftRevision").asText())
                .put("contentDigest", state.path("contentDigest").asText());
    }

    JsonNode validate(JsonNode state) throws Exception {
        return api.validate(
                fixture.actor,
                state.path("id").asText(),
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("contentDigest", state.path("contentDigest").asText()));
    }

    @Test
    void unfinishedScriptsAndBinaryFilesPersistAsDraftWithoutSandboxOrPublishedVersion()
            throws Exception {
        var d = doc("script");
        d.put("entrypoint", "scripts/main.py");
        ((ArrayNode) d.path("files"))
                .add(
                        SkillWorkspaceFiles.file(
                                "examples/raw.bin", new byte[] {0, (byte) 255, 1, (byte) 128}));
        var saved = save(d, "draft");
        assertEquals("1", saved.path("draftRevision").asText());
        assertEquals("0", saved.path("publishedRevision").asText());
        assertEquals(saved, save(d, "draft"));
        var state = detail(saved);
        assertArrayEquals(
                new byte[] {0, (byte) 255, 1, (byte) 128},
                SkillWorkspaceFiles.bytes(state.path("files").get(1)));
        assertEquals(0, fixture.resources.list(fixture.actor, "agent-resource").size());
        var checked = validate(state);
        assertFalse(checked.path("valid").asBoolean());
        assertTrue(checked.toString().contains("SANDBOX_RUNTIME_NOT_AVAILABLE"));
        assertEquals(
                422,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.publish(
                                                fixture.actor,
                                                saved.path("id").asText(),
                                                pubInput(state),
                                                "publish"))
                        .status);
        assertEquals(state, detail(saved));
    }

    @Test
    void publishRevalidatesDigestKeepsSameSkillIdentityAndOldPinnedVersion() throws Exception {
        var saved = save(doc("instruction"), "new");
        var firstState = detail(saved);
        var first =
                api.publish(
                        fixture.actor,
                        saved.path("id").asText(),
                        pubInput(firstState),
                        "publish-1");
        assertEquals("1", first.path("version").asText());
        assertEquals(
                first,
                api.publish(
                        fixture.actor,
                        saved.path("id").asText(),
                        pubInput(firstState),
                        "publish-1"));
        var current = detail(saved);
        var changed = SkillWorkspaceApi.extract(current);
        changed.put("expectedRevision", current.path("draftRevision").asText());
        ((ObjectNode) changed.path("files").get(0)).remove(List.of("sha256", "size"));
        ((ObjectNode) changed.path("files").get(0))
                .put(
                        "contentBase64",
                        Base64.getEncoder()
                                .encodeToString(
                                        "# New instructions\n".getBytes(StandardCharsets.UTF_8)));
        api.save(fixture.actor, saved.path("id").asText(), changed, "edit");
        var secondState = detail(saved);
        assertEquals("modified", secondState.path("status").asText());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.validate(
                                                fixture.actor,
                                                saved.path("id").asText(),
                                                ConfigurationStore.JSON
                                                        .createObjectNode()
                                                        .put(
                                                                "contentDigest",
                                                                firstState
                                                                        .path("contentDigest")
                                                                        .asText())))
                        .status);
        var second =
                api.publish(
                        fixture.actor,
                        saved.path("id").asText(),
                        pubInput(secondState),
                        "publish-2");
        assertEquals(saved.path("id"), second.path("id"));
        assertEquals("2", second.path("version").asText());
        assertEquals(
                "# Safe instructions\n",
                SkillWorkspaceFiles.text(
                        SkillWorkspaceFiles.bytes(
                                api.history(fixture.actor, saved.path("id").asText(), 1L)
                                        .path("files")
                                        .get(0))));
        assertEquals("published", detail(saved).path("status").asText());
        assertEquals(
                2,
                api.history(fixture.actor, saved.path("id").asText(), null).path("items").size());
    }

    @Test
    void optimisticConflictScopeAndArchiveFailuresNeverOverwriteSavedDraft() throws Exception {
        var saved = save(doc("instruction"), "first");
        var initial = detail(saved);
        var advance = SkillWorkspaceApi.extract(initial);
        advance.put("expectedRevision", initial.path("draftRevision").asText())
                .put("description", "Saved second revision");
        api.save(fixture.actor, saved.path("id").asText(), advance, "second");
        var current = detail(saved);
        assertEquals("2", current.path("draftRevision").asText());
        // A real stale positive revision must conflict; revision zero is the separate first-draft
        // contract.
        var edit = SkillWorkspaceApi.extract(initial);
        edit.put("expectedRevision", initial.path("draftRevision").asText());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.save(
                                                fixture.actor,
                                                saved.path("id").asText(),
                                                edit,
                                                "stale"))
                        .status);
        fixture.failStore = true;
        edit.put("expectedRevision", current.path("draftRevision").asText())
                .put("name", "different");
        assertEquals(
                503,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.save(
                                                fixture.actor,
                                                saved.path("id").asText(),
                                                edit,
                                                "failed"))
                        .status);
        fixture.failStore = false;
        assertEquals(current, detail(saved));
        var stranger =
                new Accounts.Actor(
                        UUID.randomUUID().toString(),
                        fixture.actor.spaceId(),
                        fixture.actor.tenantId(),
                        "admin",
                        "admin",
                        true,
                        "",
                        "other",
                        "19900000001",
                        "Test");
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.detail(stranger, saved.path("id").asText()))
                        .status);
        fixture.db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE space_id=? AND"
                                    + " user_id=?",
                            fixture.actor.spaceId(),
                            fixture.actor.userId());
                    return null;
                });
        assertEquals(
                403, assertThrows(ConfigurationStore.Failure.class, () -> detail(saved)).status);
    }

    static String zip(Map<String, byte[]> files) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (var f : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(f.getKey()));
                zip.write(f.getValue());
                zip.closeEntry();
            }
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    @Test
    void zipPreviewDoesNotWriteAndConflictsRequireExplicitDecisionsBeforeApply() throws Exception {
        var saved = save(doc("instruction"), "new");
        String id = saved.path("id").asText();
        var input =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("format", "zip")
                        .put(
                                "contentBase64",
                                zip(
                                        Map.of(
                                                "SKILL.md",
                                                "# Import\n".getBytes(StandardCharsets.UTF_8),
                                                "examples/image.bin",
                                                new byte[] {(byte) 255, 0, 1})));
        int writes = fixture.writes.get();
        var preview = api.importPreview(fixture.actor, id, input);
        assertEquals(writes, fixture.writes.get());
        assertEquals("SKILL.md", preview.path("conflicts").get(0).asText());
        var apply = input.deepCopy();
        apply.put("expectedRevision", "1")
                .put("previewDigest", preview.path("previewDigest").asText())
                .putArray("decisions");
        assertEquals(
                "SKILL_IMPORT_CONFLICT_REQUIRES_DECISION",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.importApply(fixture.actor, id, apply, "import"))
                        .getMessage());
        ((ArrayNode) apply.path("decisions"))
                .addObject()
                .put("path", "SKILL.md")
                .put("action", "replace");
        var imported = api.importApply(fixture.actor, id, apply, "import");
        assertEquals("2", imported.path("draftRevision").asText());
        assertEquals(imported, api.importApply(fixture.actor, id, apply, "import"));
        assertEquals(2, detail(saved).path("files").size());
        assertEquals(0, fixture.resources.list(fixture.actor, "agent-resource").size());
    }

    @Test
    void uploadPreservesBinaryAndRequiresConflictDecisionAndIdempotency() throws Exception {
        var saved = save(doc("instruction"), "new");
        String id = saved.path("id").asText();
        var input =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("path", "examples/binary.bin")
                        .put("contentBase64", "AP8=")
                        .put("expectedRevision", "1");
        var first = api.upload(fixture.actor, id, input, "upload");
        assertEquals(first, api.upload(fixture.actor, id, input, "upload"));
        input.put("expectedRevision", "2");
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.upload(fixture.actor, id, input, "conflict"))
                        .status);
        input.put("action", "rename").put("targetPath", "examples/other.bin");
        api.upload(fixture.actor, id, input, "rename");
        assertEquals(3, detail(saved).path("files").size());
    }

    @Test
    void listPaginatesAndFiltersAllDataIncludingLegacyInstructionSkills() throws Exception {
        for (int i = 0; i < 13; i++) {
            var d = doc(i % 2 == 0 ? "instruction" : "script");
            d.put("name", "skill_" + i);
            save(d, "create-" + i);
        }
        var legacy =
                fixture.resources.agentResource(
                        fixture.actor,
                        node(
                                Map.of(
                                        "type",
                                        "skill",
                                        "name",
                                        "legacy",
                                        "manifest",
                                        Map.of(
                                                "name",
                                                "legacy",
                                                "instructions",
                                                "Existing instructions",
                                                "executionMode",
                                                "instruction_only",
                                                "scriptsDeclared",
                                                false))));
        var page = api.list(fixture.actor, 1, 12, "", "all");
        assertEquals(14, page.path("total").asLong());
        assertEquals(12, page.path("items").size());
        assertEquals(2, api.list(fixture.actor, 2, 12, "", "all").path("items").size());
        assertEquals(6, api.list(fixture.actor, 1, 12, "", "script").path("total").asInt());
        assertEquals(
                1, api.list(fixture.actor, 1, 12, "legacy", "instruction").path("total").asInt());
        var state = api.detail(fixture.actor, legacy.path("id").asText());
        assertEquals("0", state.path("draftRevision").asText());
        var changed = SkillWorkspaceApi.extract(state);
        changed.put("expectedRevision", "0")
                .put("basePublishedRevision", state.path("publishedRevision").asText())
                .put("description", "Updated draft only");
        api.save(fixture.actor, legacy.path("id").asText(), changed, "legacy-edit");
        assertEquals(14, api.list(fixture.actor, 1, 12, "", "all").path("total").asInt());
        assertEquals(1, fixture.resources.list(fixture.actor, "agent-resource").size());
    }

    @Test
    void directoryUsesLiveSessionScopeIncludingEmptyAndOverflowPages() throws Exception {
        var db = fixture.db;
        var actor = fixture.actor;
        String token = "a".repeat(64), hash = Passwords.digest(token);
        var scope = WorkspaceScope.session(token);
        long now = System.currentTimeMillis();
        db.read(
                c ->
                        update(
                                c,
                                "INSERT INTO studio_auth_session_view (token_hash,user_id,space_id,expires_at,last_seen,revoked) VALUES (?,?,?,?,?,FALSE)",
                                hash,
                                actor.userId(),
                                actor.spaceId(),
                                now + 600000,
                                now - 70000));
        assertEquals(0, api.list(scope, 1, 12, "", "all").path("total").asInt());
        assertTrue(
                db.read(
                                c ->
                                        number(
                                                one(
                                                        c,
                                                        "SELECT last_seen FROM"
                                                                + " studio_auth_session_view WHERE"
                                                                + " token_hash=?",
                                                        hash),
                                                "last_seen"))
                        >= now);
        save(doc("instruction"), "session-list");
        assertEquals(1, api.list(scope, 1, 12, "", "all").path("items").size());
        var overflow = api.list(scope, 2, 12, "", "all");
        assertEquals(1, overflow.path("total").asInt());
        assertEquals(0, overflow.path("items").size());
        db.read(
                c ->
                        update(
                                c,
                                "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE user_id=?"
                                        + " AND space_id=?",
                                actor.userId(),
                                actor.spaceId()));
        assertEquals(
                401,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.list(scope, 1, 12, "", "all"))
                        .status);
        db.read(
                c ->
                        update(
                                c,
                                "UPDATE studio_org_space_member_view SET enabled=TRUE WHERE user_id=? AND"
                                        + " space_id=?",
                                actor.userId(),
                                actor.spaceId()));
        db.read(
                c ->
                        update(
                                c,
                                "UPDATE studio_auth_session_view SET revoked=TRUE WHERE"
                                        + " token_hash=?",
                                hash));
        assertEquals(
                401,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.list(scope, 2, 12, "", "all"))
                        .status);
    }

    @Test
    void listingUsesConstantMetadataQueriesAndNeverReadsMinioBundles() throws Exception {
        for (int i = 0; i < 13; i++)
            save(doc("instruction").put("name", "metadata_" + i), "metadata-" + i);
        var queries = new java.util.concurrent.atomic.AtomicInteger();
        var source =
                (javax.sql.DataSource)
                        java.lang.reflect.Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[] {javax.sql.DataSource.class},
                                (proxy, method, args) -> {
                                    try {
                                        Object result = method.invoke(fixture.db.source, args);
                                        if (!(result instanceof java.sql.Connection connection))
                                            return result;
                                        return java.lang.reflect.Proxy.newProxyInstance(
                                                getClass().getClassLoader(),
                                                new Class<?>[] {java.sql.Connection.class},
                                                (cp, cm, ca) -> {
                                                    try {
                                                        Object value = cm.invoke(connection, ca);
                                                        if (!(value
                                                                instanceof
                                                                java.sql.Statement statement))
                                                            return value;
                                                        Class<?> type =
                                                                value
                                                                                instanceof
                                                                                java.sql
                                                                                        .PreparedStatement
                                                                        ? java.sql.PreparedStatement
                                                                                .class
                                                                        : java.sql.Statement.class;
                                                        return java.lang.reflect.Proxy
                                                                .newProxyInstance(
                                                                        getClass().getClassLoader(),
                                                                        new Class<?>[] {type},
                                                                        (sp, sm, sa) -> {
                                                                            if (sm.getName()
                                                                                    .startsWith(
                                                                                            "execute"))
                                                                                queries
                                                                                        .incrementAndGet();
                                                                            try {
                                                                                return sm.invoke(
                                                                                        statement,
                                                                                        sa);
                                                                            } catch (
                                                                                    java.lang
                                                                                                    .reflect
                                                                                                    .InvocationTargetException
                                                                                            failure) {
                                                                                throw failure
                                                                                        .getCause();
                                                                            }
                                                                        });
                                                    } catch (
                                                            java.lang.reflect
                                                                            .InvocationTargetException
                                                                    failure) {
                                                        throw failure.getCause();
                                                    }
                                                });
                                    } catch (java.lang.reflect.InvocationTargetException failure) {
                                        throw failure.getCause();
                                    }
                                });
        var metadata =
                new SkillWorkspaceApi(
                        new Resources(new Jdbc(source), new byte[32], Set.of()),
                        new SkillPackagesApi.Blobs() {
                            public void put(String key, byte[] data) {
                                fail("List must not write MinIO");
                            }

                            public byte[] get(String key) {
                                fail("List must not read MinIO");
                                return null;
                            }
                        },
                        new SkillWorkspaceChecks(null, Set.of()));
        var first = metadata.list(fixture.actor, 1, 12, "", "all");
        assertEquals(12, first.path("items").size());
        assertEquals(1, queries.get(), "membership and paginated metadata with total in one query");
        assertFalse(first.toString().contains("contentBase64"));
        queries.set(0);
        assertEquals(1, metadata.list(fixture.actor, 2, 12, "", "all").path("items").size());
        assertEquals(1, queries.get());
        queries.set(0);
        assertEquals(
                1,
                metadata.list(fixture.actor, 1, 12, "metadata_12", "instruction")
                        .path("total")
                        .asInt());
        assertEquals(1, queries.get());
    }

    @Test
    void
            markdownWarningsDoNotRequireFrontMatterButMissingAndUnsupportedRuntimeReferencesBlockPublish()
                    throws Exception {
        var checks = new SkillWorkspaceChecks(null, Set.of());
        var d = doc("instruction");
        d.set(
                "files",
                ConfigurationStore.JSON
                        .createArrayNode()
                        .add(
                                SkillWorkspaceFiles.file(
                                        "SKILL.md",
                                        "# Header\n### Jump  \n"
                                                .getBytes(StandardCharsets.UTF_8))));
        assertTrue(checks.validate(d, "a".repeat(64)).path("valid").asBoolean());
        d.set(
                "files",
                ConfigurationStore.JSON
                        .createArrayNode()
                        .add(
                                SkillWorkspaceFiles.file(
                                        "SKILL.md",
                                        "[Missing](examples/missing.json)"
                                                .getBytes(StandardCharsets.UTF_8))));
        assertTrue(
                checks.validate(d, "a".repeat(64)).toString().contains("SKILL_REFERENCE_MISSING"));
        ((ArrayNode) d.path("files"))
                .add(
                        SkillWorkspaceFiles.file(
                                "examples/missing.json", "{}".getBytes(StandardCharsets.UTF_8)));
        assertTrue(
                checks.validate(d, "a".repeat(64))
                        .toString()
                        .contains("SKILL_RUNTIME_ATTACHMENT_UNAVAILABLE"));
    }

    @Test
    void firstLegacyDraftRequiresViewedPublishedBaselineAndRejectsChangesDuringArchiveUpload()
            throws Exception {
        var legacy =
                fixture.resources.agentResource(
                        fixture.actor,
                        node(
                                Map.of(
                                        "type",
                                        "skill",
                                        "name",
                                        "legacy",
                                        "manifest",
                                        Map.of(
                                                "name",
                                                "legacy",
                                                "instructions",
                                                "Version one",
                                                "executionMode",
                                                "instruction_only",
                                                "scriptsDeclared",
                                                false))));
        String id = legacy.path("id").asText();
        var viewed = api.detail(fixture.actor, id);
        var input = SkillWorkspaceApi.extract(viewed);
        input.put("expectedRevision", "0");
        assertEquals(
                "BASE_PUBLISHED_REVISION_REQUIRED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.save(fixture.actor, id, input, "missing-base"))
                        .getMessage());
        input.put("basePublishedRevision", "1");
        var switched = new java.util.concurrent.atomic.AtomicBoolean();
        var race =
                new SkillWorkspaceApi(
                        fixture.resources,
                        new SkillPackagesApi.Blobs() {
                            public void put(String key, byte[] bytes) throws Exception {
                                fixture.api.blobs.put(key, bytes);
                                if (switched.compareAndSet(false, true))
                                    new RuntimeResourcesApi(fixture.resources)
                                            .update(
                                                    fixture.actor,
                                                    id,
                                                    node(
                                                            Map.of(
                                                                    "expectedRevision",
                                                                    1,
                                                                    "manifest",
                                                                    Map.of(
                                                                            "name",
                                                                            "legacy",
                                                                            "instructions",
                                                                            "Version two",
                                                                            "executionMode",
                                                                            "instruction_only",
                                                                            "scriptsDeclared",
                                                                            false))));
                            }

                            public byte[] get(String key) throws Exception {
                                return fixture.api.blobs.get(key);
                            }
                        },
                        new SkillWorkspaceChecks(null, Set.of()));
        assertEquals(
                "SKILL_PUBLISHED_VERSION_CHANGED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> race.save(fixture.actor, id, input, "raced-save"))
                        .getMessage());
        assertEquals("0", api.detail(fixture.actor, id).path("draftRevision").asText());
        assertEquals("2", api.detail(fixture.actor, id).path("publishedRevision").asText());
        assertEquals(
                "SKILL_PUBLISHED_VERSION_CHANGED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.save(fixture.actor, id, input, "stale-view"))
                        .getMessage());
        var latest = api.detail(fixture.actor, id);
        var acknowledged = SkillWorkspaceApi.extract(latest);
        acknowledged.put("expectedRevision", "0").put("basePublishedRevision", "2");
        assertEquals(
                "published",
                api.save(fixture.actor, id, acknowledged, "explicit-latest")
                        .path("status")
                        .asText());
    }

    @Test
    void publishedWorkspaceInstructionsReachOfficialCompilerWithImmutableVersionPins()
            throws Exception {
        var skill = save(doc("instruction"), "compiler-skill");
        String id = skill.path("id").asText();
        var released = api.publish(fixture.actor, id, pubInput(detail(skill)), "release-1");
        var definition =
                (ObjectNode) ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
        var member = (ObjectNode) definition.path("members").get(0);
        member.put(
                "systemPrompt",
                "Use the explicitly configured instruction Skill for this controlled compilation"
                        + " test.");
        member.set("model", node(Map.of("id", "controlled", "revision", "1")));
        member.withArray("skills")
                .add(node(Map.of("id", id, "revision", released.path("version").asText())));
        var configs = new ConfigurationStore(fixture.db.source);
        var first = configs.save(fixture.actor.principal(), null, null, "fixed-config", definition);
        var scope =
                node(
                        Map.of(
                                "environmentId",
                                "controlled",
                                "vaultIds",
                                List.of(),
                                "models",
                                List.of(
                                        Map.of(
                                                "id",
                                                "controlled",
                                                "revision",
                                                "1",
                                                "tenantId",
                                                fixture.actor.tenantId(),
                                                "workspaceId",
                                                fixture.actor.spaceId(),
                                                "configuration",
                                                Map.of(
                                                        "baseUrl",
                                                        "http://127.0.0.1:18107/v1",
                                                        "modelName",
                                                        "controlled",
                                                        "credentialRef",
                                                        "CONTROLLED_MODEL_KEY"))),
                                "mcpBindings",
                                List.of()));
        var current = detail(skill);
        var edit = SkillWorkspaceApi.extract(current);
        edit.put("expectedRevision", current.path("draftRevision").asText());
        edit.set(
                "files",
                ConfigurationStore.JSON
                        .createArrayNode()
                        .add(
                                SkillWorkspaceFiles.file(
                                        "SKILL.md",
                                        "# NEW immutable instructions\n"
                                                .getBytes(StandardCharsets.UTF_8))));
        api.save(fixture.actor, id, edit, "edit-for-v2");
        api.publish(fixture.actor, id, pubInput(detail(skill)), "release-2");
        var compiler = new DefinitionCompiler(scope, fixture.resources);
        var old = compiler.compile(fixture.actor.principal(), first);
        assertTrue(
                old.path("definitionFiles")
                        .path("skills/controlled_policy/SKILL.md")
                        .asText()
                        .contains("Safe instructions"));
        assertFalse(old.toString().contains("NEW immutable"));
        ((ObjectNode) member.path("skills").get(0)).put("revision", "2");
        var second =
                configs.save(
                        fixture.actor.principal(),
                        first.path("id").asText(),
                        1L,
                        "next-config",
                        definition);
        var updated = compiler.compile(fixture.actor.principal(), second);
        assertTrue(
                updated.path("definitionFiles")
                        .path("skills/controlled_policy/SKILL.md")
                        .asText()
                        .contains("NEW immutable instructions"));
        assertEquals(old, compiler.compile(fixture.actor.principal(), first));
    }

    @Test
    void inlineCodeLinksAndFencedExamplesDoNotTriggerMissingResourceErrors() throws Exception {
        var d = doc("instruction");
        d.set(
                "files",
                ConfigurationStore.JSON
                        .createArrayNode()
                        .add(
                                SkillWorkspaceFiles.file(
                                        "SKILL.md",
                                        "# Explanation\nExample: `[example](missing.json)` and `` `[example](absent.json)` ``.\n```md\n[Example](not-a-resource.txt)\n```\n"
                                                .getBytes(StandardCharsets.UTF_8))));
        var result = new SkillWorkspaceChecks(null, Set.of()).validate(d, "a".repeat(64));
        assertTrue(result.path("valid").asBoolean(), result.toString());
    }

    @Test
    void excessiveWarningsCannotHideBlockingErrorsAndReferenceDefinitionsAreChecked()
            throws Exception {
        var issues = ConfigurationStore.JSON.createArrayNode();
        for (int i = 0; i < 1001; i++)
            SkillWorkspaceChecks.issue(issues, "SKILL.md", 1, 1, "MD009", "warning", "space");
        assertEquals(1000, issues.size());
        assertEquals("error", issues.get(999).path("severity").asText());
        var d = doc("instruction");
        d.set(
                "files",
                ConfigurationStore.JSON
                        .createArrayNode()
                        .add(
                                SkillWorkspaceFiles.file(
                                        "SKILL.md",
                                        "[Example][data]\n\n[data]: examples/missing.json\n"
                                                .getBytes(StandardCharsets.UTF_8))));
        assertTrue(
                new SkillWorkspaceChecks(null, Set.of())
                        .validate(d, "a".repeat(64))
                        .toString()
                        .contains("SKILL_REFERENCE_MISSING"));
    }

    @Test
    void oldExportPackageImportsOnlyFilesAndChecksItsDeclaredDigests() throws Exception {
        var old = fixture.input();
        old.put("id", UUID.randomUUID().toString())
                .put("status", "ready")
                .put("ownerId", "untrusted");
        String encoded =
                Base64.getEncoder().encodeToString(ConfigurationStore.JSON.writeValueAsBytes(old));
        var files = SkillWorkspaceFiles.parse("json", encoded);
        assertEquals(2, files.size());
        assertFalse(files.toString().contains("ownerId"));
        old.put("packageHash", "0".repeat(64));
        String invalid =
                Base64.getEncoder().encodeToString(ConfigurationStore.JSON.writeValueAsBytes(old));
        assertEquals(
                "SKILL_PACKAGE_HASH_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> SkillWorkspaceFiles.parse("json", invalid))
                        .getMessage());
    }

    @Test
    void concurrentSamePublicationKeyCreatesOnlyOneVersionAndConflictingDraftEditsDoNotOverwrite()
            throws Exception {
        var saved = save(doc("instruction"), "concurrent");
        String id = saved.path("id").asText();
        var initial = detail(saved);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var latch = new java.util.concurrent.CountDownLatch(1);
        try {
            var first =
                    pool.submit(
                            () -> {
                                latch.await();
                                return api.publish(
                                        fixture.actor, id, pubInput(initial), "same-publication");
                            });
            var second =
                    pool.submit(
                            () -> {
                                latch.await();
                                return api.publish(
                                        fixture.actor, id, pubInput(initial), "same-publication");
                            });
            latch.countDown();
            assertEquals(
                    first.get(10, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(10, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, api.history(fixture.actor, id, null).path("items").size());
            var current = detail(saved);
            var a = SkillWorkspaceApi.extract(current);
            a.put("expectedRevision", current.path("draftRevision").asText()).put("name", "edit_a");
            var b = a.deepCopy().put("name", "edit_b");
            var edits = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            edits.add(
                    pool.submit(
                            () -> {
                                try {
                                    api.save(fixture.actor, id, a, "edit-a");
                                    return 200;
                                } catch (ConfigurationStore.Failure e) {
                                    return e.status;
                                }
                            }));
            edits.add(
                    pool.submit(
                            () -> {
                                try {
                                    api.save(fixture.actor, id, b, "edit-b");
                                    return 200;
                                } catch (ConfigurationStore.Failure e) {
                                    return e.status;
                                }
                            }));
            var statuses = new java.util.ArrayList<Integer>();
            for (var e : edits) statuses.add(e.get(10, java.util.concurrent.TimeUnit.SECONDS));
            java.util.Collections.sort(statuses);
            assertEquals(java.util.List.of(200, 409), statuses);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void draftHistoryIsEmptyAndExportReimportsWithoutIdentityOrExecutionPolicy() throws Exception {
        var doc = doc("instruction");
        doc.put("policyVersionId", UUID.randomUUID().toString());
        var saved = save(doc, "export-new");
        String id = saved.path("id").asText();
        assertTrue(api.history(fixture.actor, id, null).path("items").isEmpty());
        var exported = api.export(fixture.actor, id, null);
        assertFalse(exported.has("id"));
        assertFalse(exported.has("policyVersionId"));
        assertFalse(exported.has("status"));
        var roundTrip =
                SkillWorkspaceFiles.parse(
                        "json",
                        Base64.getEncoder()
                                .encodeToString(
                                        ConfigurationStore.JSON.writeValueAsBytes(exported)));
        assertEquals(detail(saved).path("files"), roundTrip);
    }

    @Test
    void corruptArchivesAndUnsafeZipPathsLinksAndBombsAreRejected() throws Exception {
        var saved = save(doc("instruction"), "new");
        String object = fixture.objects.keySet().iterator().next();
        fixture.objects.put(object, "[]".getBytes(StandardCharsets.UTF_8));
        assertEquals(
                "SKILL_ARCHIVE_MISMATCH",
                assertThrows(ConfigurationStore.Failure.class, () -> detail(saved)).getMessage());
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> SkillWorkspaceFiles.parse("zip", zip(Map.of("../escape", new byte[] {1}))));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> SkillWorkspaceFiles.parse("zip", zip(Map.of("bomb.txt", new byte[1048577]))));
        byte[] link = Base64.getDecoder().decode(zip(Map.of("link", new byte[] {1})));
        for (int i = 0; i < link.length - 46; i++)
            if (SkillWorkspaceFiles.u32(link, i) == 0x02014b50L) {
                int mode = 0120777;
                link[i + 40] = (byte) mode;
                link[i + 41] = (byte) (mode >> 8);
                break;
            }
        assertEquals(
                "SKILL_ZIP_LINK_FORBIDDEN",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        SkillWorkspaceFiles.parse(
                                                "zip", Base64.getEncoder().encodeToString(link)))
                        .getMessage());
        var empty =
                SkillWorkspaceFiles.normalize(
                        ConfigurationStore.JSON
                                .createArrayNode()
                                .add(SkillWorkspaceFiles.file("examples/empty.txt", new byte[0])));
        assertEquals(0, SkillWorkspaceFiles.bytes(empty.get(0)).length);
    }

    @Test
    void trustedRuffChecksAndFormatsWithoutExecutingUploadedPython() throws Exception {
        String tool = System.getProperty("studio.test.ruff", "");
        Assumptions.assumeFalse(
                tool.isBlank(), "Pass -Dstudio.test.ruff to run pinned Ruff integration");
        var checks = new SkillWorkspaceChecks(Path.of(tool), Set.of("context"));
        Path marker = Files.createTempDirectory("skill-not-executed-").resolve("marker");
        try {
            var d = doc("script");
            d.put("entrypoint", "scripts/main.py").put("pythonTarget", "py311");
            String source =
                    "from pathlib import Path\nPath("
                            + ConfigurationStore.JSON.writeValueAsString(marker.toString())
                            + ").write_text('executed')\n"
                            + "x={'a':1}\n"
                            + "print(missing_name)\n"
                            + "print(context)\n";
            ((ArrayNode) d.path("files"))
                    .add(
                            SkillWorkspaceFiles.file(
                                    "scripts/main.py", source.getBytes(StandardCharsets.UTF_8)));
            var checked = checks.validate(d, "a".repeat(64));
            assertTrue(checked.toString().contains("F821"), checked.toString());
            assertFalse(checked.toString().contains("Undefined name `context`"));
            assertFalse(Files.exists(marker));
            var candidate = checks.format(d, "a".repeat(64), "scripts/main.py");
            assertTrue(candidate.path("changed").asBoolean());
            assertFalse(candidate.path("applied").asBoolean());
            assertFalse(Files.exists(marker));
            assertEquals(
                    source,
                    SkillWorkspaceFiles.text(SkillWorkspaceFiles.bytes(d.path("files").get(1))));
            ((ArrayNode) d.path("files"))
                    .set(
                            1,
                            SkillWorkspaceFiles.file(
                                    "scripts/main.py",
                                    "def invalid(:\n".getBytes(StandardCharsets.UTF_8)));
            assertTrue(checks.validate(d, "b".repeat(64)).toString().contains("invalid-syntax"));
        } finally {
            Files.deleteIfExists(marker);
            Files.deleteIfExists(marker.getParent());
        }
    }
}
