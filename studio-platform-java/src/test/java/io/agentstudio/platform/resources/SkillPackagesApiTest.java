package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public class SkillPackagesApiTest {
    public Jdbc db;
    public Resources resources;
    public Accounts.Actor actor;
    SkillPackagesApi api;
    ObjectNode policy;
    Map<String, byte[]> objects = new ConcurrentHashMap<>();
    AtomicInteger writes = new AtomicInteger();
    boolean failStore = false;

    public @BeforeEach void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(ds);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    return null;
                });
        var ids =
                new Accounts(db, true)
                        .bootstrap("19900000808", "Controlled-package-test", "Package test");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "Package test",
                        "19900000808",
                        "Test");
        resources = new Resources(db, new byte[32], Set.of());
        policy =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("id", UUID.randomUUID().toString())
                        .put("tenantId", actor.tenantId())
                        .put("workspaceId", actor.spaceId())
                        .put("name", "Controlled archive-only policy")
                        .put("image", "controlled/sandbox@sha256:" + "a".repeat(64))
                        .put("timeoutSeconds", 10)
                        .put("maxOutputBytes", 1024);
        var n =
                policy.putObject("network")
                        .put("versionId", UUID.randomUUID().toString())
                        .put("mode", "deny")
                        .put("maxRequests", 0)
                        .put("maxResponseBytes", 1024);
        n.putArray("allowedHosts");
        api =
                new SkillPackagesApi(
                        resources,
                        new SkillPackagesApi.Blobs() {
                            public void put(String key, byte[] bytes) {
                                writes.incrementAndGet();
                                if (failStore)
                                    throw new IllegalStateException("controlled store error");
                                objects.put(key, bytes.clone());
                            }

                            public byte[] get(String key) {
                                return objects.get(key);
                            }
                        },
                        List.of(policy));
    }

    ObjectNode input() throws Exception {
        var v =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("idempotencyKey", UUID.randomUUID().toString())
                        .put("name", "order_policy")
                        .put("description", "Controlled archive only")
                        .put("instructions", "# Controlled skill\n")
                        .put("policyVersionId", policy.path("id").asText())
                        .put("entrypoint", "scripts/main.py");
        var files = v.putArray("files");
        files.add(file("SKILL.md", v.path("instructions").asText()));
        files.add(file("scripts/main.py", "print('not executed')\n"));
        v.put("packageHash", SkillPackagesApi.packageHash(files));
        return v;
    }

    ObjectNode file(String path, String value) throws Exception {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        return ConfigurationStore.JSON
                .createObjectNode()
                .put("path", path)
                .put("sha256", SkillPackagesApi.digest(bytes))
                .put("contentBase64", Base64.getEncoder().encodeToString(bytes));
    }

    @Test
    void archivesPrivatelyPublishesOnlyAfterReadbackAndReplaysWithoutAnotherUpload()
            throws Exception {
        var input = input();
        var saved = api.create(actor, input);
        assertEquals("ready", saved.path("status").asText());
        assertEquals(1, writes.get());
        assertEquals(saved, api.create(actor, input));
        assertEquals(1, writes.get());
        var read = api.get(actor, saved.path("versionId").asText());
        assertEquals(input.path("files"), read.path("files"));
        assertEquals(input.path("packageHash"), read.path("packageHash"));
        assertEquals("sandbox", read.path("executionMode").asText());
        assertTrue(
                objects.keySet()
                        .iterator()
                        .next()
                        .startsWith(
                                "skills/"
                                        + actor.tenantId()
                                        + "/"
                                        + actor.spaceId()
                                        + "/"
                                        + actor.userId()
                                        + "/"));
        var conflict = input.deepCopy();
        conflict.put("description", "changed");
        assertEquals(
                409,
                assertThrows(ConfigurationStore.Failure.class, () -> api.create(actor, conflict))
                        .status);
        assertEquals(1, writes.get());
        var resource = resources.get(actor, "agent-resource", saved.path("id").asText());
        assertFalse(resource.toString().contains("contentBase64"));
        assertFalse(resource.toString().contains("skills/"));
    }

    @Test
    void archiveFailureDoesNotPublishAResourceOrReceipt() throws Exception {
        failStore = true;
        var input = input();
        assertEquals(
                503,
                assertThrows(ConfigurationStore.Failure.class, () -> api.create(actor, input))
                        .status);
        assertEquals(0, resources.list(actor, "agent-resource").size());
        assertEquals(0, db.read(c -> rows(c, "SELECT * FROM studio_biz_request_view")).size());
        assertEquals(1, writes.get());
        failStore = false;
        assertEquals("ready", api.create(actor, input).path("status").asText());
        assertEquals(2, writes.get());
    }

    @Test
    void noApprovedPolicyIsReportedAndDoesNotFabricateRuntimeReadiness() throws Exception {
        var disabled = new SkillPackagesApi(resources, null, List.of());
        var policies = node(disabled.policies(actor));
        assertTrue(policies.path("items").isEmpty());
        assertEquals("not_configured", policies.path("status").asText());
        assertEquals("not_verified", policies.path("runtimeStatus").asText());
        var input = input();
        assertEquals(
                "SANDBOX_POLICY_NOT_APPROVED",
                assertThrows(ConfigurationStore.Failure.class, () -> disabled.create(actor, input))
                        .getMessage());
        assertEquals(0, writes.get());
        var visible = node(api.policies(actor));
        assertEquals(1, visible.path("items").size());
        assertEquals(0, visible.at("/items/0/network/maxRequests").asInt());
        assertFalse(visible.toString().contains("tenantId"));
    }

    @Test
    void ownershipMembershipAndBlobCorruptionAreCheckedBeforeReturningContent() throws Exception {
        var saved = api.create(actor, input());
        var stranger =
                new Accounts.Actor(
                        UUID.randomUUID().toString(),
                        actor.spaceId(),
                        actor.tenantId(),
                        "admin",
                        "admin",
                        true,
                        "",
                        "other",
                        "19900000999",
                        "Test");
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.get(stranger, saved.path("versionId").asText()))
                        .status);
        String key = objects.keySet().iterator().next();
        assertTrue(key.endsWith(".bin"));
        objects.get(key)[0] ^= 1;
        assertEquals(
                "SKILL_ARCHIVE_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.get(actor, saved.path("versionId").asText()))
                        .getMessage());
        db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE space_id=? AND"
                                + " user_id=?",
                            actor.spaceId(),
                            actor.userId());
                    return null;
                });
        assertEquals(
                403,
                assertThrows(ConfigurationStore.Failure.class, () -> api.policies(actor)).status);
    }

    @Test
    void rejectsTraversalHiddenDuplicateConflictingPathsHashesAndNonCanonicalBase64()
            throws Exception {
        for (String path :
                List.of(
                        "../main.py",
                        "/main.py",
                        "scripts/.hidden",
                        "scripts\\main.py",
                        "C:/main.py",
                        "a//b",
                        "a\u0000b"))
            assertThrows(ConfigurationStore.Failure.class, () -> SkillPackagesApi.path(path));
        var input = input();
        ((ObjectNode) input.path("files").get(0)).put("sha256", "0".repeat(64));
        assertEquals(
                "SKILL_FILE_INVALID",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> SkillPackagesApi.validate(input))
                        .getMessage());
        var duplicate = input();
        ((com.fasterxml.jackson.databind.node.ArrayNode) duplicate.path("files"))
                .add(duplicate.path("files").get(0).deepCopy());
        assertEquals(
                "SKILL_PATH_DUPLICATE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> SkillPackagesApi.validate(duplicate))
                        .getMessage());
        var conflict = input();
        ((com.fasterxml.jackson.databind.node.ArrayNode) conflict.path("files"))
                .add(file("scripts", "directory collision"));
        conflict.put("packageHash", SkillPackagesApi.packageHash(conflict.path("files")));
        assertEquals(
                "SKILL_PATH_CONFLICT",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> SkillPackagesApi.validate(conflict))
                        .getMessage());
        var mismatch = input();
        mismatch.put("instructions", "other instructions");
        assertEquals(
                "SKILL_INSTRUCTIONS_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> SkillPackagesApi.validate(mismatch))
                        .getMessage());
        var encoding = input();
        var f = (ObjectNode) encoding.path("files").get(0);
        f.put("contentBase64", f.path("contentBase64").asText() + "\n");
        assertEquals(
                "SKILL_FILE_INVALID",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> SkillPackagesApi.validate(encoding))
                        .getMessage());
    }

    @Test
    void archivedPackageCannotBeMutatedThroughInstructionEditor() throws Exception {
        var saved = api.create(actor, input());
        var editor = new RuntimeResourcesApi(resources);
        assertEquals(
                "RESOURCE_UPDATE_UNSUPPORTED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        editor.update(
                                                actor,
                                                saved.path("id").asText(),
                                                node(
                                                        Map.of(
                                                                "name",
                                                                "renamed",
                                                                "expectedRevision",
                                                                1))))
                        .getMessage());
    }

    @Test
    void rejectsOversizedDecodedFilesAndTotalPackageWithoutUploading() throws Exception {
        var oversized = input();
        var files = (com.fasterxml.jackson.databind.node.ArrayNode) oversized.path("files");
        files.add(file("data/large.txt", "x".repeat(1048577)));
        oversized.put("packageHash", SkillPackagesApi.packageHash(files));
        assertEquals(
                400,
                assertThrows(ConfigurationStore.Failure.class, () -> api.create(actor, oversized))
                        .status);
        assertEquals(0, writes.get());
        var total = input();
        var entries = (com.fasterxml.jackson.databind.node.ArrayNode) total.path("files");
        entries.add(file("data/one.txt", "x".repeat(1048576)));
        entries.add(file("data/two.txt", "y".repeat(1048576)));
        total.put("packageHash", SkillPackagesApi.packageHash(entries));
        assertEquals(
                "SKILL_PACKAGE_INVALID",
                assertThrows(ConfigurationStore.Failure.class, () -> api.create(actor, total))
                        .getMessage());
        assertEquals(0, writes.get());
    }

    @Test
    void twoConcurrentIdenticalImportsCreateOnlyOneImmutableResource() throws Exception {
        var input = input();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var gate = new java.util.concurrent.CountDownLatch(1);
        try {
            var a =
                    pool.submit(
                            () -> {
                                gate.await();
                                return api.create(actor, input);
                            });
            var b =
                    pool.submit(
                            () -> {
                                gate.await();
                                return api.create(actor, input);
                            });
            gate.countDown();
            assertEquals(
                    a.get(10, java.util.concurrent.TimeUnit.SECONDS),
                    b.get(10, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, resources.list(actor, "agent-resource").size());
            assertEquals(
                    1, db.read(c -> rows(c, "SELECT * FROM studio_biz_request_view")).size());
        } finally {
            pool.shutdownNow();
        }
    }
}
