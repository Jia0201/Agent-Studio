package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.execution.BuilderRuntime;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

import java.util.*;

class AgentBuilderTest {
    private final String model = UUID.randomUUID().toString();
    private final String version = UUID.randomUUID().toString();
    private final BuilderCatalog catalog =
            new BuilderCatalog(
                    Map.of(
                            "provider", List.of(node(Map.of("id", "p", "baseUrl", "PRIVATE", "protocol", "openai"))),
                            "credential",
                                    List.of(
                                            node(
                                                    Map.of(
                                                            "id",
                                                            "c",
                                                            "providerId",
                                                            "p",
                                                            "enabled",
                                                            true,
                                                            "ciphertext",
                                                            "PRIVATE"))),
                            "deployment",
                                    List.of(
                                            node(
                                                    Map.of(
                                                            "id",
                                                            model,
                                                            "name",
                                                            "Test",
                                                            "providerId",
                                                            "p",
                                                            "credentialId",
                                                            "c",
                                                            "config",
                                                            Map.of(
                                                                    "model",
                                                                    "gpt",
                                                                    "capabilities",
                                                                    Map.of(
                                                                            "operations",
                                                                            List.of("chat")))))),
                            "agent-resource",
                                    List.of(
                                            node(
                                                    Map.of(
                                                            "versionId",
                                                            version,
                                                            "type",
                                                            "skill",
                                                            "name",
                                                            "客服",
                                                            "manifest",
                                                            "PRIVATE")))));

    private ObjectNode fresh(String mode) {
        return AgentBuilderApi.start(
                UUID.randomUUID().toString(),
                node(Map.of("builderDeploymentId", model, "mode", mode)));
    }

    private void change(ObjectNode session, Object changes) {
        String text = node(Map.of("reply", "建议如下", "changes", changes)).toString();
        BuilderProposal.propose(
                session, catalog, "客服", new BuilderRuntime.Result(text, "session", "run"));
    }

    @Test
    void permissionModesAreIndependentAndManualEditsSurvive() {
        var smart = fresh("smart");
        var step = fresh("step");
        var auto = fresh("auto");
        var changes =
                Map.of(
                        "name",
                        "客服",
                        "deploymentId",
                        "model1",
                        "skillVersionIds",
                        List.of("skill2"));
        for (var s : List.of(smart, step, auto)) change(s, changes);
        assertEquals(model, smart.at("/draft/deploymentId").asText());
        assertEquals(version, smart.at("/pending/skillVersionIds/0").asText());
        assertFalse(smart.path("pending").has("deploymentId"));
        assertEquals("", step.at("/draft/name").asText());
        assertEquals("客服", step.at("/pending/name").asText());
        assertEquals(version, auto.at("/draft/skillVersionIds/0").asText());
        assertFalse(auto.has("pending"));
        BuilderProposal.decide(smart, "reject");
        assertEquals("客服", smart.at("/draft/name").asText());
        assertTrue(smart.at("/draft/skillVersionIds").isEmpty());
        BuilderProposal.decide(step, "approve");
        assertEquals(auto.get("draft"), step.get("draft"));
        BuilderProposal.decide(step, "undo");
        assertEquals(fresh("step").path("draft"), step.path("draft"));
        assertThrows(Failure.class, () -> BuilderProposal.decide(step, "approve"));
        ((ObjectNode) auto.path("draft")).put("systemPrompt", "手动编辑");
        change(auto, Map.of("name", "售后"));
        assertEquals("手动编辑", auto.at("/draft/systemPrompt").asText());
        change(auto, Map.of());
        assertEquals("answered", auto.at("/turns/2/state").asText());
        String prompt = BuilderProposal.context(auto, catalog, "追问");
        for (var secret : List.of("PRIVATE", model, version)) assertFalse(prompt.contains(secret));
    }

    @Test
    void supervisorProposalResolvesOnlyCatalogModelsAndRequiresAVisibleMembershipChange()
            throws Exception {
        var session = fresh("smart");
        var execution = (ObjectNode) JSON.readTree("""
                {"collaboration":"supervisor","leader":"","members":[
                  {"id":"orders","name":"订单","role":"核对订单","deploymentId":""},
                  {"id":"delivery","name":"配送","role":"核对运单","deploymentId":"model1"}
                ]}
                """);
        change(session, Map.of("execution", execution));
        assertEquals("single", session.at("/draft/execution/collaboration").asText());
        assertEquals("", session.at("/pending/execution/members/0/deploymentId").asText());
        assertEquals(model, session.at("/pending/execution/members/1/deploymentId").asText());
        BuilderProposal.decide(session, "approve");
        var current = session.at("/draft/execution");
        assertEquals("supervisor", current.path("collaboration").asText());
        var context = BuilderProposal.context(session, catalog, "追加成员");
        assertFalse(context.contains(model));
        assertEquals(execution.path("members"), JSON.readTree(context).at("/draft/execution/members"));
        change(session, Map.of("execution", Map.of("mode", "plan")));
        assertEquals(current.get("members"), session.at("/pending/execution/members"));
        BuilderProposal.decide(session, "reject");
        for (var patch : List.of(
                Map.of("leader", "orders"),
                Map.of("collaboration", "teams"),
                Map.of("collaboration", "single", "members", execution.get("members")))) {
            assertEquals("BUILDER_INVALID_PROPOSAL", assertThrows(Failure.class,
                    () -> change(session.deepCopy(), Map.of("execution", patch))).getMessage());
        }
        ((ObjectNode) execution.at("/members/1")).put("deploymentId", "model2");
        assertThrows(Failure.class, () -> change(fresh("auto"), Map.of("execution", execution)));
    }

    @Test
    void untrustedPlansCannotApproveOrSelectForeignResources() {
        for (var raw :
                List.of(
                        "{\"reply\":\"a\",\"changes\":{},\"action\":\"save\"}",
                        "{\"reply\":\"a\",\"changes\":{},\"changes\":{}}",
                        "{\"reply\":\"a\",\"changes\":{}} {}",
                        "plain text")) {
            assertThrows(Failure.class, () -> BuilderProposal.parse(raw));
        }
        for (var changes :
                List.of(
                        Map.of("mode", "auto"),
                        Map.of("deploymentId", "model2"),
                        Map.of("skillVersionIds", List.of("memory1")),
                        Map.of("mcpConnectionIds", List.of("skill2")))) {
            assertThrows(Failure.class, () -> change(fresh("auto"), changes));
        }
    }

    @Test
    void commandSchemaRejectsPermissionOrDraftSmuggling() throws Exception {
        var validator = new ContractValidator("agent-builder.v1.schema.json");
        var body =
                JSON.createObjectNode()
                        .put("action", "start")
                        .put("input", "客服")
                        .put("builderDeploymentId", model)
                        .put("mode", "smart")
                        .put("revision", 0);
        assertTrue(validator.valid(body));
        assertFalse(validator.valid(body.put("publish", true)));
        assertFalse(
                validator.valid(node(Map.of("action", "approve", "revision", 1, "mode", "auto"))));
    }

    @Test
    void saveHookRollsBackApplicationAndRequestTogether() throws Exception {
        var fixture = new AgentApplicationsApiTest();
        fixture.setup();
        var api = fixture.api;
        JsonNode body = node(Map.of("name", "测试", "kind", "single", "templateKey", "single"));
        var definition =
                api.definitions.canonical(
                        fixture.actor,
                        "测试",
                        "",
                        api.definitions.initial(body),
                        UUID.randomUUID().toString());
        assertThrows(
                IllegalStateException.class,
                () ->
                        fixture.store.save(
                                fixture.actor.principal(),
                                null,
                                null,
                                "atomic",
                                definition,
                                (c, response) -> {
                                    throw new IllegalStateException();
                                }));
        assertNull(api.replay(fixture.actor, "atomic", body));
        assertTrue(node(api.list(fixture.actor, Map.of())).path("items").isEmpty());
    }

    @Test
    void sessionWatermarkDoesNotEstablishReceiptOwnership() {
        var r = JSON.createObjectNode().put("inputEventSeq", "7").put("inputEventId", "event");
        r.putObject("studio").put("requestKey", "K").put("beforeSequence", "2");
        var runs = JSON.createArrayNode();
        var run =
                runs.addObject()
                        .put("sessionId", "S")
                        .put("applicationVersionId", "V")
                        .put("startSequence", "10");
        assertNull(AgentApplicationsApi.acknowledgedRun(runs, r, "K", "S", "V"));
        run.put("inputEventSeq", "7").put("inputEventId", "event");
        assertSame(run, AgentApplicationsApi.acknowledgedRun(runs, r, "K", "S", "V"));
        assertNull(AgentApplicationsApi.acknowledgedRun(runs, r, "other", "S", "V"));
        assertNull(AgentApplicationsApi.acknowledgedRun(runs, r, "K", "other", "V"));
        assertNull(AgentApplicationsApi.acknowledgedRun(runs, r, "K", "S", "other"));
        run.put("inputEventId", "different");
        assertNull(AgentApplicationsApi.acknowledgedRun(runs, r, "K", "S", "V"));
        run.put("inputEventId", "event");
        runs.add(run.deepCopy());
        assertNull(AgentApplicationsApi.acknowledgedRun(runs, r, "K", "S", "V"));
    }
}
