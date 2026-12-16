package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.knowledge.KnowledgeService;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

class KnowledgeServiceTest {
    final SkillPackagesApiTest fixture = new SkillPackagesApiTest();
    Actor owner;
    KnowledgeService service;
    String base;
    ObjectNode create, file;
    JsonNode pins;

    @BeforeEach
    void setup() throws Exception {
        fixture.setup();
        owner = fixture.actor;
        service = new KnowledgeService(fixture.resources, fixture.api.blobs, null);
        create = JSON.createObjectNode().put("name", "售后制度").put("description", "受控演示");
        String key = id();
        var created = service.create(owner, key, create);
        base = created.path("id").asText();
        assertEquals(json(created), json(service.create(owner, key, create)));
        assertEquals("tenant", created.path("visibility").asText());
        pins =
                JSON.createArrayNode()
                        .add(JSON.createObjectNode().put("id", base).put("revision", "1"));
        file = upload("售后.md", "# 普通商品\n标准商品 7 天内退货。\n# 定制商品\n型号 AX-700 不支持退货。");
    }

    private ObjectNode upload(String name, String content) {
        return JSON.createObjectNode()
                .put("name", name)
                .put("folder", "售后/中国")
                .put(
                        "contentBase64",
                        Base64.getEncoder()
                                .encodeToString(content.getBytes(StandardCharsets.UTF_8)));
    }

    private void rejects(String code, org.junit.jupiter.api.function.Executable action) {
        assertEquals(code, assertThrows(Failure.class, action).getMessage());
    }

    private void conforms(String definition, JsonNode value) {
        assertTrue(
                new ContractValidator("knowledge.v1.schema.json", definition).valid(value),
                definition);
    }

    @Test
    void multipleBindingsMergeDuplicatesAndHonorLiveVersions() throws Exception {
        String second =
                service.create(owner, id(), JSON.createObjectNode().put("name", "退货流程"))
                        .path("id")
                        .asText();
        var two =
                JSON.createArrayNode()
                        .add(pins.get(0))
                        .add(JSON.createObjectNode().put("id", second).put("revision", "1"));
        service.require(owner.principal(), two);
        service.upload(owner, base, id(), file);
        service.upload(owner, second, id(), file);
        assertEquals(1, service.search(owner.principal(), two, "AX-700").size());
        service.upload(owner, second, id(), upload("例外.txt", "AX-700 保修由售后专员核验。"));
        assertEquals(2, service.search(owner.principal(), two, "AX-700").size());
        assertEquals(1, service.search(owner.principal(), pins, "AX-700").size());
        service.delete(owner, second, null, id());
        rejects("KNOWLEDGE_BASE_NOT_FOUND", () -> service.search(owner.principal(), two, "AX-700"));
        assertEquals(1, service.search(owner.principal(), pins, "AX-700").size());
    }

    @Test
    void immutableVersionReplayRefreshAndRemoval() throws Exception {
        assertTrue(service.search(owner.principal(), pins, "商品").isEmpty());
        String key = id();
        var first = service.upload(owner, base, key, file);
        String doc = first.path("id").asText();
        int writes = fixture.writes.get();
        assertEquals(json(first), json(service.upload(owner, base, key, file)));
        assertEquals(writes, fixture.writes.get());
        rejects(
                "IDEMPOTENCY_CONFLICT",
                () -> service.upload(owner, base, key, upload("other.md", "其他内容")));
        rejects("KNOWLEDGE_FILE_CONFLICT", () -> service.upload(owner, base, id(), file));
        assertEquals(1, service.directory(owner).at("/items/0/documentCount").asInt());
        assertEquals(doc, service.detail(owner, base).at("/documents/0/id").asText());
        var q = JSON.createObjectNode().put("query", "AX-700");
        var result = service.test(owner, base, q);
        conforms("directory", service.directory(owner));
        conforms("detail", service.detail(owner, base));
        conforms("original", service.document(owner, base, doc));
        conforms("searchResult", result);
        assertEquals("hybrid", result.path("mode").asText());
        assertTrue(result.at("/hits/0/exact").asBoolean());
        assertTrue(result.at("/hits/0/characterRank").asInt() > 0);
        assertEquals(
                0,
                service.test(owner, base, q.put("mode", "text"))
                        .at("/hits/0/characterRank")
                        .asInt());
        var other = new KnowledgeService(fixture.resources, fixture.api.blobs, null);
        var hit = other.search(owner.principal(), pins, "AX-700").get(0);
        assertEquals(doc, hit.path("documentId").asText());
        var parts = service.document(owner, base, doc).path("chunks");
        assertEquals(hit.get("chunk"), parts.get(hit.at("/chunk/index").asInt()));
        assertArrayEquals(
                Base64.getDecoder().decode(file.path("contentBase64").asText()),
                service.original(owner, base, doc).content());
        assertTrue(service.visible(owner.principal(), pins.get(0), doc, "1"));
        assertFalse(service.visible(owner.principal(), pins.get(0), doc, "2"));
        service.delete(owner, base, doc, id());
        assertFalse(other.visible(owner.principal(), pins.get(0), doc, "1"));
        assertTrue(other.search(owner.principal(), pins, "AX-700").isEmpty());
        rejects("KNOWLEDGE_DOCUMENT_NOT_FOUND", () -> service.original(owner, base, doc));
        service.delete(owner, base, null, id());
        rejects("KNOWLEDGE_BASE_NOT_FOUND", () -> service.require(owner.principal(), pins));
    }

    @Test
    void tenantReadAcrossSpacesButNoWriteOrLeakingAcrossTenants() throws Exception {
        var other =
                new Accounts(fixture.db, true)
                        .bootstrap("19900000809", "Controlled-kb-2026", "Other member");
        String space = id(), user = other.get("userId");
        fixture.db.tx(
                c -> {
                    update(
                            c,
                            "INSERT INTO studio_org_tenant_member_view"
                                + " (tenant_id,user_id,role,enabled) VALUES (?,?,'member',TRUE)",
                            owner.tenantId(),
                            user);
                    update(
                            c,
                            "INSERT INTO studio_org_space_view"
                                + " (id,tenant_id,name,is_default,enabled,created_at) VALUES"
                                + " (?,?,?,FALSE,TRUE,?)",
                            space,
                            owner.tenantId(),
                            "资料使用空间",
                            System.currentTimeMillis());
                    update(
                            c,
                            "INSERT INTO studio_org_space_member_view"
                                + " (space_id,user_id,role,enabled) VALUES (?,?,'member',TRUE)",
                            space,
                            user);
                    return null;
                });
        var reader =
                new Actor(
                        user,
                        space,
                        owner.tenantId(),
                        "member",
                        "member",
                        false,
                        "",
                        "user",
                        "",
                        "");
        var outside =
                new Actor(
                        user,
                        other.get("workspaceId"),
                        other.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "user",
                        "",
                        "");
        var doc = service.upload(owner, base, id(), file).path("id").asText();
        assertFalse(service.directory(reader).at("/items/0/canManage").asBoolean(true));
        assertFalse(service.search(reader.principal(), pins, "AX-700").isEmpty());
        assertTrue(service.visible(reader.principal(), pins.get(0), doc, "1"));
        var store = new ConfigurationStore(fixture.db.source).knowledge(service);
        var definition = JSON.readTree(ConfigurationApiTest.DEFINITION);
        ((ObjectNode) definition.at("/members/0")).set("knowledgeBindings", pins);
        var first = store.save(owner.principal(), null, null, id(), definition);
        var second = store.save(reader.principal(), null, null, id(), definition);
        assertNotEquals(first.get("id"), second.get("id"));
        for (var saved : java.util.List.of(first, second)) {
            assertEquals(pins, ConfigurationStore.knowledgeBindings(saved.path("definition")));
        }
        rejects("KNOWLEDGE_BASE_NOT_FOUND",
                () -> store.save(outside.principal(), null, null, id(), definition));
        rejects("KNOWLEDGE_OWNER_REQUIRED", () -> service.delete(reader, base, doc, id()));
        rejects("KNOWLEDGE_OWNER_REQUIRED", () -> service.upload(reader, base, id(), file));
        assertTrue(service.catalog(outside.principal()).isEmpty());
        rejects("KNOWLEDGE_BASE_NOT_FOUND", () -> service.document(outside, base, doc));
        rejects(
                "KNOWLEDGE_BASE_NOT_FOUND",
                () -> service.search(outside.principal(), pins, "AX-700"));
        assertFalse(service.visible(outside.principal(), pins.get(0), doc, "1"));
        fixture.db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE"
                                    + " space_id=? AND user_id=?",
                                space,
                                user));
        rejects("WORKSPACE_FORBIDDEN", () -> service.search(reader.principal(), pins, "AX-700"));
        assertFalse(service.visible(reader.principal(), pins.get(0), doc, "1"));
    }

    @Test
    void failClosedOnBadInputsAndCorruptBlobs() throws Exception {
        rejects(
                "KNOWLEDGE_INVALID_PATH",
                () -> service.upload(owner, base, id(), file.deepCopy().put("folder", "../other")));
        rejects(
                "KNOWLEDGE_FILE_INVALID",
                () ->
                        service.upload(
                                owner, base, id(), file.deepCopy().put("contentBase64", "***")));
        rejects(
                "KNOWLEDGE_INVALID_REQUEST",
                () -> service.create(owner, id(), create.deepCopy().put("tenantId", id())));
        rejects("KNOWLEDGE_NAME_CONFLICT", () -> service.create(owner, id(), create));
        rejects(
                "KNOWLEDGE_INVALID_REQUEST",
                () ->
                        service.test(
                                owner,
                                base,
                                JSON.createObjectNode()
                                        .put("query", "abc")
                                        .put("mode", "embedding")));
        assertEquals(0, fixture.writes.get());
        var doc = service.upload(owner, base, id(), file).path("id").asText();
        fixture.objects.replaceAll((name, bytes) -> new byte[] {1, 2, 3});
        rejects("KNOWLEDGE_INDEX_INVALID", () -> service.document(owner, base, doc));
        rejects(
                "SKILL_EXECUTION_MODE_NOT_AUTHORIZED",
                () -> service.analyze(owner, base, doc, id(), analysis(id())));
    }

    @Test
    void failedStorageDoesNotPublishDocument() throws Exception {
        fixture.failStore = true;
        String key = id();
        rejects("KNOWLEDGE_STORAGE_UNAVAILABLE", () -> service.upload(owner, base, key, file));
        assertTrue(service.detail(owner, base).path("documents").isEmpty());
        fixture.failStore = false;
        String doc = service.upload(owner, base, key, file).path("id").asText();
        fixture.objects.clear();
        rejects("KNOWLEDGE_STORAGE_UNAVAILABLE", () -> service.original(owner, base, doc));
        rejects(
                "KNOWLEDGE_STORAGE_UNAVAILABLE",
                () -> service.search(owner.principal(), pins, "AX-700"));
    }

    private ObjectNode analysis(String skill) {
        return JSON.createObjectNode()
                .put("skillId", skill)
                .put("revision", "1")
                .put("startIndex", 0)
                .put("count", 1)
                .put("question", "列出条款");
    }

    @Test
    void onlyApprovedScriptsReceiveSelectedChunksAndNeverReplay() throws Exception {
        var upload = fixture.input();
        var policyFile = JSON.createObjectNode();
        policyFile.putArray("policies").add(fixture.policy);
        policyFile
                .putArray("approvals")
                .addObject()
                .put("userId", owner.userId())
                .put("policyVersionId", fixture.policy.path("id").asText())
                .put("entrypoint", upload.path("entrypoint").asText())
                .put("packageHash", upload.path("packageHash").asText());
        var approvals = new SkillScripts(policyFile);
        var packages = new SkillPackagesApi(fixture.resources, fixture.api.blobs, approvals);
        String script = packages.create(owner, upload).path("id").asText();
        var calls = new AtomicInteger();
        var execution =
                new SkillExecution(
                        packages,
                        approvals,
                        spec -> {
                            assertEquals("deny", spec.at("/network/mode").asText());
                            assertEquals(1, spec.at("/input/chunks").size());
                            assertEquals("列出条款", spec.at("/input/question").asText());
                            assertFalse(spec.at("/input/chunks/0/text").asText().isBlank());
                            assertFalse(spec.path("input").has("contentBase64"));
                            calls.incrementAndGet();
                            return "受控输出";
                        });
        var enabled =
                new KnowledgeService(
                        fixture.resources,
                        fixture.api.blobs,
                        new KnowledgeScripts(packages, approvals, execution, new Semaphore(1)));
        assertEquals(script, enabled.directory(owner).at("/scripts/0/id").asText());
        String doc = enabled.upload(owner, base, id(), file).path("id").asText(), op = id();
        var args = analysis(script);
        var result = enabled.analyze(owner, base, doc, op, args);
        conforms("analysisResult", result);
        assertEquals("受控输出", result.path("output").asText());
        assertEquals(result, enabled.analyze(owner, base, doc, op, args));
        rejects(
                "IDEMPOTENCY_CONFLICT",
                () ->
                        enabled.analyze(
                                owner, base, doc, op, args.deepCopy().put("question", "新问题")));
        rejects(
                "KNOWLEDGE_RANGE_INVALID",
                () ->
                        enabled.analyze(
                                owner, base, doc, id(), args.deepCopy().put("startIndex", 100)));
        enabled.delete(owner, base, doc, id());
        rejects("KNOWLEDGE_DOCUMENT_NOT_FOUND", () -> enabled.analyze(owner, base, doc, op, args));
        assertEquals(1, calls.get());
    }
}
