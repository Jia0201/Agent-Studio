package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.applications.SkillBuilderApi;
import io.agentstudio.platform.applications.SkillBuilderModel;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class SkillBuilderApiTest {
    static final String INSTRUCTION = """
            {"reply":"已拟好订单检查流程","changes":{"name":"订单检查","description":"检查订单字段",
             "files":[{"path":"SKILL.md","content":"# 订单检查\\n校验金额。"}]}}
            """;
    private SkillWorkspaceApiTest workspace;
    private Accounts.Actor actor;
    private JsonNode examples;
    private ObjectNode request;
    private SkillBuilderApi builder;
    private final String key = id();
    private final AtomicReference<String> output = new AtomicReference<>(INSTRUCTION);
    private final AtomicReference<JsonNode> context = new AtomicReference<>();
    private final AtomicInteger count = new AtomicInteger();

    @BeforeEach
    void setup() throws Exception {
        workspace = new SkillWorkspaceApiTest();
        workspace.setup();
        actor = workspace.fixture.actor;
        Path contract = Path.of("studio-contracts/fixtures/skill-builder.json");
        examples = JSON.readTree(Files.readString(Files.isRegularFile(contract) ? contract : Path.of("..").resolve(contract)));
        request = examples.get("generate").deepCopy();
        builder = new SkillBuilderApi(workspace.api, (owner, deployment, prompt, input, token) -> {
            count.incrementAndGet();
            assertEquals(actor, owner);
            assertEquals(request.get("deploymentId").asText(), deployment);
            assertTrue(prompt.contains("STUDIO_INPUT"));
            assertTrue(prompt.contains("先读 SKILL.md"));
            assertTrue(prompt.contains("按相对路径请求沙箱运行"));
            assertFalse(prompt.contains("skillType"));
            assertFalse(prompt.contains("entrypoint"));
            assertNotEquals(key, token);
            context.set(JSON.readTree(input));
            return output.get();
        });
    }

    @Test
    void generationAndFollowUpUseMaterialAndHistoryWithoutImplicitEdits() throws Exception {
        output.set("{\"reply\":\"金额是否允许为零？\",\"changes\":{}}");
        var question = builder.generate(actor, id(), request);
        assertFalse(question.has("document"));
        output.set(INSTRUCTION);
        request.withArray("history").addObject()
                .put("input", request.path("input").asText()).set("reply", question.get("reply"));
        request.put("input", "允许零金额");
        var first = builder.generate(actor, key, request);
        assertEquals(key, first.path("requestKey").asText());
        assertEquals("订单检查", first.at("/document/name").asText());
        assertFalse(first.path("document").has("skillType"));
        assertFalse(first.path("document").has("entrypoint"));
        assertEquals(request.path("history"), context.get().path("history"));
        assertEquals(request.path("materials"), context.get().path("materials"));
        assertFalse(context.get().has("deploymentId"));
        assertEquals(first, builder.generate(actor, key, request));
        assertEquals(first, builder.result(actor, key));
        assertEquals(2, count.get());
        assertEquals(0, workspace.fixture.writes.get());
        assertEquals(0, workspace.api.list(actor, 1, 12, "", "all").path("total").asInt());
        var row = workspace.fixture.db.read(c -> one(c,
                "SELECT response_json FROM studio_biz_request_view WHERE request_key=?", key));
        assertFalse(text(row, "response_json").contains("订单检查"));
        assertTrue(JSON.readTree(text(row, "response_json")).has("encrypted"));
        request.set("draft", first.get("document"));
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(Failure.class,
                () -> builder.generate(actor, key, request)).getMessage());
        output.set("""
                {"reply":"已补充零金额规则","changes":{"files":[{"path":"SKILL.md","content":"# 金额允许为零"}]}}
                """);
        var refined = builder.generate(actor, id(), request).path("document");
        assertTrue(context.get().at("/draft/files/0/content").asText().contains("校验金额"));
        assertEquals("订单检查", refined.path("name").asText());
        assertTrue(workspace.validate(workspace.detail(workspace.save(refined, "save")))
                .path("valid").asBoolean());
    }

    @Test
    void optimizationPreservesFilesAndPolicyAndChecksSourceBeforeDispatch() throws Exception {
        var doc = JSON.createObjectNode().put("name", "订单").put("description", "校验金额")
                .put("entrypoint", "scripts/main.py")
                .put("pythonTarget", "py311").put("policyVersionId", id());
        var binary = SkillWorkspaceFiles.file("assets/data.bin", new byte[] {(byte) 0xff, 0});
        doc.putArray("files").add(workspace.fixture.file("SKILL.md", "# 校验金额"))
                .add(binary).add(workspace.fixture.file("scripts/main.py", "print(1)"));
        var state = workspace.detail(workspace.save(doc, "original"));
        request.putObject("source").set("id", state.get("id"));
        request.withObject("source").put("contentDigest", "0".repeat(64));
        assertEquals("SKILL_CONTENT_CHANGED", assertThrows(Failure.class,
                () -> builder.generate(actor, key, request)).getMessage());
        assertEquals(0, count.get());
        request.withObject("source").set("contentDigest", state.get("contentDigest"));
        // Trial settings belong to the user's local draft, not the published or saved snapshot.
        request.set("draft", doc);
        output.set("""
                {"reply":"脚本按订单金额校验","changes":{"files":[
                    {"path":"scripts/main.py","content":"print(STUDIO_INPUT.get('total'))"}]}}
                """);
        var draft = builder.generate(actor, key, request).path("document");
        for (String field : List.of("name", "policyVersionId", "pythonTarget", "entrypoint"))
            assertEquals(doc.path(field), draft.path(field));
        assertFalse(draft.has("skillType"));
        for (String field : List.of("skillType", "entrypoint", "pythonTarget", "policyVersionId"))
            assertFalse(context.get().path("draft").has(field));
        assertEquals(binary, draft.at("/files/1"));
        assertEquals("print(1)", context.get().at("/draft/files/2/content").asText());
        assertFalse(context.get().at("/draft/files/1").has("content"));
        assertFalse(context.get().toString().contains(doc.path("policyVersionId").asText()));
        assertFalse(context.get().toString().contains("contentBase64"));
        ObjectNode latest = draft.deepCopy();
        latest.withArray("files").remove(1);
        request.set("draft", latest);
        output.set("""
                {"reply":"已调整说明","changes":{"description":"校验金额是否为零"}}
                """);
        var next = builder.generate(actor, id(), request).path("document");
        assertEquals(doc.path("policyVersionId"), next.path("policyVersionId"));
        assertEquals(draft.get("files"), next.get("files"));
        assertEquals("校验金额是否为零", next.path("description").asText());
        assertEquals(state, workspace.api.detail(actor, state.path("id").asText()));
        output.set("""
                {"reply":"替换","changes":{"files":[{"path":"assets/data.bin","content":"oops"}]}}
                """);
        assertThrows(Failure.class, () -> builder.generate(actor, id(), request));
    }

    @Test
    void oversizedDebugFileStaysProtectedWithoutBlockingDocumentationChanges() throws Exception {
        var draft = JSON.createObjectNode().put("name", "订单").put("description", "核验金额")
                .put("entrypoint", "scripts/large.py").put("pythonTarget", "py312");
        draft.putArray("files").add(workspace.fixture.file("SKILL.md", "# 订单"))
                .add(workspace.fixture.file("scripts/large.py", "#" + "x".repeat(40_000)));
        request.set("draft", draft);
        output.set("""
                {"reply":"调整说明","changes":{"files":[{"path":"SKILL.md","content":"# 核验订单"}]}}
                """);
        var updated = builder.generate(actor, key, request).path("document");
        assertEquals("scripts/large.py", updated.path("entrypoint").asText());
        assertFalse(context.get().at("/draft/files/1").has("content"));
        assertEquals(draft.at("/files/1/contentBase64"), updated.at("/files/1/contentBase64"));
        output.set("""
                {"reply":"覆盖文件","changes":{"files":[{"path":"scripts/large.py","content":"print(1)"}]}}
                """);
        assertThrows(Failure.class, () -> builder.generate(actor, id(), request));
    }

    @Test
    void multipleScriptsRemainFilesWithoutAnExecutionChoiceAcrossTurns() throws Exception {
        output.set("""
                {"reply":"已创建候选","changes":{"name":"订单","description":"计算总额","files":[
                {"path":"SKILL.md","content":"# 订单\\n核验金额时用 scripts/check.py，求和时用 scripts/sum.py。"},
                {"path":"scripts/check.py","content":"print(STUDIO_INPUT['total'] >= 0)"},
                {"path":"scripts/sum.py","content":"print(sum(STUDIO_INPUT['items']))"}]}}
                """);
        var document = builder.generate(actor, key, request).path("document");
        assertEquals(3, document.path("files").size());
        assertFalse(document.has("skillType"));
        assertFalse(document.has("entrypoint"));
        assertFalse(document.has("policyVersionId"));
        request.set("draft", document);
        output.set("""
                {"reply":"已调整金额校验","changes":{"files":[
                {"path":"scripts/check.py","content":"print(STUDIO_INPUT['total'] > 0)"}]}}
                """);
        var updated = builder.generate(actor, id(), request).path("document");
        assertEquals(document.at("/files/0"), updated.at("/files/0"));
        assertNotEquals(document.at("/files/1"), updated.at("/files/1"));
        assertEquals(document.at("/files/2"), updated.at("/files/2"));
        assertFalse(updated.has("entrypoint"));
        assertFalse(updated.has("policyVersionId"));
        assertEquals(0, workspace.fixture.writes.get());
    }

    @Test
    void invalidRequestsAndOtherUsersNeverReachTheModel() throws Exception {
        for (var patch : examples.get("invalidGenerate")) {
            var invalid = request.deepCopy().setAll((ObjectNode) patch);
            assertThrows(Failure.class, () -> builder.generate(actor, key, invalid));
        }
        var other = new Accounts.Actor(id(), actor.spaceId(), actor.tenantId(), "admin", "admin",
                true, "", "other", "", "");
        assertThrows(Failure.class, () -> builder.result(other, key));
        assertThrows(Failure.class, () -> builder.generate(other, key, request));
        assertThrows(Failure.class, () -> builder.generate(actor, "A" + key.substring(1), request));
        request.putArray("materials").addObject().put("name", "a.pdf").put("content", "a".repeat(16_000));
        request.withArray("materials").addObject().put("name", "b.docx").put("content", "b".repeat(8_001));
        assertEquals("SKILL_BUILDER_MATERIAL_LIMIT", assertThrows(Failure.class,
                () -> builder.generate(actor, key, request)).getMessage());
        request.putArray("materials").addObject().put("name", "sample.txt")
                .put("content", "Bearer " + id());
        assertEquals("SKILL_BUILDER_SENSITIVE_CONTENT", assertThrows(Failure.class,
                () -> builder.generate(actor, key, request)).getMessage());
        assertEquals(0, count.get());
    }

    @Test
    void invalidModelResponsesNeverWriteOrGrantPermissionAndErrorsReplay() throws Exception {
        request.set("draft", SkillBuilderProposal.prepare(request, null).answer(INSTRUCTION, key).get("document"));
        for (String raw : List.of("invalid", INSTRUCTION + "{}", "{}", """
                {"reply":"ok","changes":{},"changes":{}}
                """, """
                {"reply":"ok","changes":{"policyVersionId":"selected-by-model"}}
                """, """
                {"reply":"ok","changes":{"entrypoint":"scripts/main.py"}}
                """, """
                {"reply":"ok","changes":{"pythonTarget":"py312"}}
                """, """
                {"reply":"ok","changes":{"skillType":"other"}}
                """, """
                {"reply":"ok","changes":{"files":[{"path":"../a.py","content":"x"}]}}
                """, """
                {"reply":"ok","changes":{},"publish":true}
                """)) {
            output.set(raw);
            String id = id();
            assertEquals("SKILL_BUILDER_INVALID_PROPOSAL", assertThrows(Failure.class,
                    () -> builder.generate(actor, id, request)).getMessage());
            int after = count.get();
            assertEquals(502, assertThrows(Failure.class,
                    () -> builder.generate(actor, id, request)).status);
            assertEquals(502, assertThrows(Failure.class, () -> builder.result(actor, id)).status);
            assertEquals(after, count.get());
        }
        assertEquals(0, workspace.fixture.writes.get());
    }

    @Test
    void unknownDeliveryBlocksDuplicateDispatchAndMissingRuntimeFailsClosed() {
        var lost = new SkillBuilderApi(workspace.api, (owner, id, prompt, context, token) -> {
            count.incrementAndGet();
            assertEquals("BUILDER_DELIVERY_RESULT_UNKNOWN", assertThrows(Failure.class,
                    () -> builder.generate(actor, key, request)).getMessage());
            throw new IOException("synthetic");
        });
        assertEquals("BUILDER_DELIVERY_RESULT_UNKNOWN", assertThrows(Failure.class,
                () -> lost.generate(actor, key, request)).getMessage());
        assertEquals("BUILDER_DELIVERY_RESULT_UNKNOWN", assertThrows(Failure.class,
                () -> builder.generate(actor, key, request)).getMessage());
        assertEquals(409, assertThrows(Failure.class, () -> builder.result(actor, key)).status);
        assertEquals(404, assertThrows(Failure.class, () -> builder.result(actor, id())).status);
        assertEquals(1, count.get());
        var isolated = new SkillBuilderApi(workspace.api,
                SkillBuilderModel.agent(workspace.fixture.resources, null, true));
        assertEquals("BUILDER_SESSION_SANDBOX_UNAVAILABLE", assertThrows(Failure.class,
                () -> isolated.generate(actor, id(), request)).getMessage());
    }
}
