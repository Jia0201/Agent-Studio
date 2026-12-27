package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.applications.SkillBuilderAgent;
import io.agentstudio.platform.applications.SkillBuilderService;
import io.agentstudio.platform.persistence.SkillBuilderStore;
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
    private SkillBuilderService builder;

    @FunctionalInterface
    interface ProposalFixture {
        String reply(Accounts.Actor actor, String deployment, String prompt, String context, String key) throws Exception;
    }

    static SkillBuilderService service(SkillWorkspaceApi workspace, ProposalFixture fixture) {
        return service(workspace, (actor, deployment, prompt, context, key, requestKey, delta, records) -> {
            String answer = fixture.reply(actor, deployment, prompt, context, key);
            io.agentstudio.platform.execution.SkillGatewayFixture.complete(records);
            return answer;
        });
    }

    static SkillBuilderService service(SkillWorkspaceApi workspace, SkillBuilderModel model) {
        return new SkillBuilderService(workspace, new SkillBuilderAgent(model),
                new SkillBuilderStore(workspace.resources.db));
    }

    private final String key = id();
    private final AtomicReference<String> output = new AtomicReference<>(INSTRUCTION);
    private final AtomicReference<JsonNode> context = new AtomicReference<>();
    private final AtomicInteger count = new AtomicInteger();

    @Test
    void sharedEvidenceContractRejectsClaimsWithoutMatchingCalls() {
        var schema = new io.agentstudio.contracts.ContractValidator("skill-builder-evidence.v1.schema.json");
        ObjectNode read = examples.get("skillRead").deepCopy();
        assertTrue(schema.valid(read));
        for (var receipt : examples.get("reviewReceipts")) assertTrue(schema.valid(read.deepCopy().setAll((ObjectNode) receipt)));
        for (var receipt : examples.get("invalidReviewReceipts")) assertFalse(schema.valid(read.deepCopy().setAll((ObjectNode) receipt)));
        assertTrue(schema.valid(examples.get("stream")));
        var retained = (ObjectNode) examples.get("stream").deepCopy();
        var steps = retained.withArray("records");
        steps.set(steps.size() - 2, examples.get("retainedRecord"));
        assertTrue(schema.valid(retained));
        steps.add(examples.get("retainedRecord"));
        assertFalse(schema.valid(retained));
        for (var patch : examples.get("invalidEvidence"))
            assertFalse(schema.valid(read.deepCopy().setAll((ObjectNode) patch)));
    }

    @BeforeEach
    void setup() throws Exception {
        workspace = new SkillWorkspaceApiTest();
        workspace.setup();
        actor = workspace.fixture.actor;
        Path contract = Path.of("studio-contracts/fixtures/skill-builder.json");
        examples = JSON.readTree(Files.readString(Files.isRegularFile(contract) ? contract : Path.of("..").resolve(contract)));
        request = examples.get("generate").deepCopy();
        builder = service(workspace.api, (owner, deployment, prompt, input, token) -> {
            count.incrementAndGet();
            assertEquals(actor, owner);
            assertEquals(request.get("deploymentId").asText(), deployment);
            assertTrue(prompt.contains("STUDIO_INPUT"));
            assertTrue(prompt.contains("先读 SKILL.md"));
            assertTrue(prompt.contains("按相对路径请求沙箱运行"));
            assertTrue(prompt.contains("\"skill_name\":\"skill-creator\",\"path\":\"references/skill-package.md\""));
            assertTrue(prompt.contains("\"skill_name\":\"verification-before-completion\",\"path\":\"references/sandbox-checks.md\""));
            assertFalse(prompt.contains("skillType"));
            assertFalse(prompt.contains("entrypoint"));
            assertNotEquals(key, token);
            context.set(JSON.readTree(input));
            return output.get();
        });
    }

    @Test
    void smartReviewKeepsOrdinaryChangesAndDecidesOnlyOnce() throws Exception {
        var plan = (ObjectNode) JSON.readTree(INSTRUCTION);
        ((ObjectNode) plan.get("changes")).withArray("files").addObject()
                .put("path", "scripts/main.py").put("content", "print(1)");
        output.set(plan.toString());
        var mixed = builder.generate(actor, key, request.put("mode", "smart"));
        assertEquals("pending", mixed.path("state").asText());
        assertEquals(1, mixed.at("/document/files").size());
        assertEquals(2, mixed.at("/pendingDocument/files").size());
        assertEquals("smart", new io.agentstudio.platform.persistence.BuilderStore(workspace.fixture.db)
                .preference(actor.principal()));
        for (var invalid : examples.get("invalidDecisions"))
            assertThrows(Failure.class, () -> builder.decide(actor, key, invalid));
        assertEquals(mixed, builder.result(actor, key));
        var reject = examples.at("/decisions/1");
        var rejected = builder.decide(actor, key, reject);
        assertEquals("rejected", rejected.path("state").asText());
        assertEquals(mixed.get("document"), rejected.get("document"));
        assertFalse(rejected.has("pendingDocument"));
        assertEquals(rejected, builder.decide(actor, key, reject));
        assertEquals(rejected, builder.generate(actor, key, request));
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(Failure.class,
                () -> builder.decide(actor, key, examples.at("/decisions/0"))).getMessage());
        assertEquals(1, count.get());
        assertEquals(0, workspace.fixture.writes.get());
        var automatic = builder.generate(actor, id(), request.put("mode", "auto"));
        assertEquals("applied", automatic.path("state").asText());
        assertEquals(mixed.get("pendingDocument"), automatic.get("document"));
    }

    @Test
    void stepRequiresARealChangeAndModesAreValidatedBeforeDelivery() throws Exception {
        for (var mode : examples.get("invalidModes"))
            assertThrows(Failure.class, () -> builder.generate(actor, id(), request.deepCopy().set("mode", mode)));
        assertEquals(0, count.get());
        var simple = builder.generate(actor, id(), request.put("mode", "smart"));
        assertEquals("applied", simple.path("state").asText());
        var step = builder.generate(actor, key, request.put("mode", "step"));
        assertFalse(step.has("document"));
        assertEquals(simple.get("document"), step.get("pendingDocument"));
        var accepted = builder.decide(actor, key, examples.at("/decisions/0"));
        assertEquals("approved", accepted.path("state").asText());
        assertEquals(simple.get("document"), accepted.get("document"));
        assertFalse(accepted.has("pendingDocument"));
        output.set("{\"reply\":\"金额是否允许为零？\",\"changes\":{}}");
        var question = builder.generate(actor, id(), request);
        assertEquals("answered", question.path("state").asText());
        assertFalse(question.has("pendingDocument"));
        assertEquals(0, workspace.fixture.writes.get());
    }

    @Test
    void conversationIdentityAndBrowserReplayStayOutOfTheModelContext() throws Exception {
        var next = (ObjectNode) examples.get("continue").deepCopy();
        next.set("history", request.get("history"));
        var draft = SkillBuilderProposal.prepare(request, null).answer(INSTRUCTION, id()).path("document");
        next.set("draft", draft);
        var message = JSON.readTree(SkillBuilderProposal.prepare(next, null).context());
        assertFalse(message.has("history"));
        assertFalse(message.has("conversationId"));
        assertEquals(next.get("input"), message.get("input"));
        assertTrue(message.at("/draft/files/0/content").asText().contains("校验金额"));
        for (String invalid : List.of("", "exec_123", "not-a-uuid")) {
            var failure = assertThrows(Failure.class, () -> builder.generate(actor, id(),
                    next.deepCopy().put("conversationId", invalid)));
            assertEquals("INVALID_SKILL_BUILDER_REQUEST", failure.getMessage());
        }
        assertEquals(0, count.get());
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
    void explicitlyNamedFileAndRecentClarificationFitBeforeOlderTextAndUnrelatedFiles() throws Exception {
        var draft = JSON.createObjectNode().put("name", "订单").put("description", "核验金额");
        var script = "# " + "x".repeat(12_000);
        draft.putArray("files").add(workspace.fixture.file("SKILL.md", "# 订单"))
                .add(workspace.fixture.file("references/old.md", "x".repeat(22_000)))
                .add(workspace.fixture.file("scripts/check.py", script));
        request.set("draft", draft);
        request.put("input", "只修改 scripts/check.py，使用前面给出的上限。");
        var history = request.putArray("history");
        for (int i = 0; i < 5; i++)
            history.addObject().put("input", "a".repeat(4000)).put("reply", "b".repeat(4000));
        var last = history.addObject().put("input", "上限是 100 元").put("reply", "要改哪份文件？");
        var proposal = SkillBuilderProposal.prepare(request, null);
        var supplied = JSON.readTree(proposal.context());
        assertTrue(proposal.context().length() <= 32_768);
        assertEquals(last, supplied.path("history").get(supplied.path("history").size() - 1));
        assertEquals(script, supplied.at("/draft/files/2/content").textValue());
        assertFalse(supplied.at("/draft/files/1").has("content"));
        assertThrows(Failure.class, () -> proposal.answer("""
                {"reply":"覆盖","changes":{"files":[{"path":"references/old.md","content":"x"}]}}
                """, key));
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
        var lost = service(workspace.api, (owner, id, prompt, context, token) -> {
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
        var isolated = service(workspace.api,
                SkillBuilderModel.agent(workspace.fixture.resources, null, true));
        assertEquals("BUILDER_SESSION_SANDBOX_UNAVAILABLE", assertThrows(Failure.class,
                () -> isolated.generate(actor, id(), request)).getMessage());
    }
}
