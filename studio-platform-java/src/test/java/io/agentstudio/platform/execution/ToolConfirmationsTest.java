package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.util.UUID;
import java.util.List;
import org.junit.jupiter.api.Test;

class ToolConfirmationsTest {
    private final String id = UUID.randomUUID().toString();
    private final String run = UUID.randomUUID().toString();
    private final ObjectNode link = JSON.createObjectNode().put("officialRuntimeSessionId","sess_test")
            .put("engine","agentscope-service-java-2.0.5");
    private final ObjectNode ticket = JSON.createObjectNode()
            .put("kind","tool_confirmation").put("schemaVersion",1)
            .put("sessionId","sess_test").put("toolUseId","call_1")
            .put("toolName","agent_spawn").put("approvalId",id)
            .put("inputPreview","omitted-from-view").put("expiresAt",System.currentTimeMillis()+600000);

    private static ObjectNode event(int seq, String type, JsonNode payload) {
        return JSON.createObjectNode().put("seq",seq).put("type",type)
                .put("createdAt",1700000000000L+seq).set("payload",payload);
    }

    private ArrayNode history() {
        return JSON.createArrayNode()
                .add(event(1, "session.run_started", JSON.createObjectNode().put("run_id",run)))
                .add(event(2, "session.requires_action",ticket))
                .add(event(3, "session.status_requires_action",JSON.createObjectNode().set("stopReason",ticket)));
    }

    private JsonNode view(ArrayNode events) {
        return LegacyExecutionProjection.runs(link,JSON.createObjectNode(),events).get(0);
    }

    private void stale(ArrayNode events) {
        assertThrows(ConfigurationStore.Failure.class,
                () -> ToolConfirmations.current(link,events,run,id));
    }

    @Test
    void noDuplicatePromptAndDecisionIsNotASuccessfulRun() {
        var events = history();
        assertEquals("waiting_tool_confirmation",view(events).path("status").asText());
        assertTrue(view(events).at("/toolConfirmations/0/canDecide").asBoolean());
        assertEquals(1,view(events).path("toolConfirmations").size());
        assertFalse(view(events).toString().contains("omitted-from-view"));
        assertFalse(LegacyExecutionProjection.event(link,run,events.get(1)).toString().contains("omitted-from-view"));
        assertEquals(ticket,ToolConfirmations.current(link,events,run,id));
        assertFalse(LegacyExecutionProjection.event(link,run,events.get(2)).toString().contains("omitted-from-view"));
        var payload = ticket.deepCopy().put("allow",false)
                .put("source","personal_chat").put("status","rejected");
        var denied = event(4,"user.tool_confirmation",payload);
        var ack = JSON.createArrayNode().add(denied);
        assertEquals(id,ToolConfirmations.receipt(ack,ticket,false).path("confirmationId").asText());
        assertThrows(ConfigurationStore.Failure.class, () -> ToolConfirmations.receipt(ack,ticket,true));
        assertThrows(ConfigurationStore.Failure.class, () -> ToolConfirmations.receipt(JSON.createArrayNode(),ticket,false));
        assertFalse(ToolConfirmations.request(ticket,false).at("/events/0/payload/allow").booleanValue());
        for (var invalid : new ObjectNode[]{
                denied.deepCopy().put("source","child"),
                event(4,"user.tool_confirmation",payload.deepCopy().put("member_instance_id","child")),
                event(4,"user.tool_confirmation",payload.deepCopy().put("source","managed_task")),
                event(4,"user.tool_confirmation",payload.deepCopy().put("status","approved"))}) {
            assertEquals(ticket,ToolConfirmations.current(link,history().add(invalid),run,id));
            assertThrows(ConfigurationStore.Failure.class,
                    () -> ToolConfirmations.receipt(JSON.createArrayNode().add(invalid),ticket,false));
        }
        events.add(denied);
        stale(events);
        assertEquals("running",view(events).path("status").asText());
        assertFalse(view(events).has("toolConfirmations"));
        events.add(event(5,"session.status_idle",JSON.createObjectNode()));
        assertEquals("succeeded",view(events).path("status").asText());
    }

    @Test
    void sourcePreviewRejectsDifferencesAndExpiredTickets() throws Exception {
        String source = "print(7)\n";
        var view = JSON.createObjectNode().put("runId",run).put("approvalId",id).put("code",source)
                .put("inputSha256",ConfigurationStore.hash(source));
        ticket.put("toolName","studio_python").put("run_id",run).set("inputSha256",view.get("inputSha256"));
        assertEquals(view,ToolConfirmations.checkedPreview(ticket,view));
        for (var invalid : List.of(view.deepCopy().put("code",source.strip()),
                view.deepCopy().put("approvalId",UUID.randomUUID().toString()),
                view.deepCopy().put("runId",UUID.randomUUID().toString()),
                view.deepCopy().put("inputSha256","1".repeat(64))))
            assertThrows(ConfigurationStore.Failure.class, () -> ToolConfirmations.checkedPreview(ticket,invalid));
        ticket.put("expiresAt",0);
        assertThrows(ConfigurationStore.Failure.class, () -> ToolConfirmations.checkedPreview(ticket,view));
    }

    @Test
    void isolatedPythonApprovalIsBoundToThisRunAndDigestAcrossEngines() {
        String session = "sbx_" + "1".repeat(32);
        link.put("officialSessionId",session).put("officialRuntimeSessionId",session);
        ticket.put("sessionId",session).put("run_id",run).put("toolName","studio_python");
        for (var engine : ApplicationRuntime.values()) {
            link.put("engine",engine.engine);
            ticket.put("inputSha256","a".repeat(64));
            assertEquals(ticket,ToolConfirmations.current(link,history(),run,id));
            assertTrue(view(history()).at("/toolConfirmations/0/canDecide").asBoolean());
            var payload = ToolConfirmations.request(ticket,true).at("/events/0/payload");
            assertEquals(run,payload.path("run_id").asText());
            assertEquals(id,payload.path("approvalId").asText());
            var ack = ticket.deepCopy().put("allow",true).put("status","approved").put("source","personal_chat");
            for (String field : List.of("run_id","inputSha256","expiresAt")) {
                var mismatch = ack.deepCopy().putNull(field);
                var events = JSON.createArrayNode().add(event(4,"user.tool_confirmation",mismatch));
                assertThrows(ConfigurationStore.Failure.class,
                        () -> ToolConfirmations.receipt(events,ticket,true));
            }
            ticket.put("run_id", UUID.randomUUID().toString());
            stale(history());
            ticket.put("run_id",run).remove("inputSha256");
            stale(history());
        }
    }

    @Test
    void sessionAttemptTerminalAndDuplicateFences() {
        for (var name : new String[]{"agentTaskId","attemptId","turnId","dispatchGeneration"}) {
            ticket.put(name,"managed");
            stale(history());
            ticket.remove(name);
        }
        ticket.put("sessionId","other");
        stale(history());
        ticket.put("sessionId","sess_test");
        for (var type : new String[]{"session.status_idle","session.error","session.status_terminated",
                "session.interrupted","session.run_started"})
            stale(history().add(event(4,type,JSON.createObjectNode().put("run_id",
                    type.equals("session.run_started") ? UUID.randomUUID().toString() : run))));
        stale(history().add(event(4,"session.requires_action",ticket.deepCopy().put("toolName","other"))));
        stale(history().add(event(4,"session.requires_action",ticket.deepCopy()
                .put("approvalId",UUID.randomUUID().toString()))));
        ticket.put("expiresAt",1);
        assertFalse(view(history()).at("/toolConfirmations/0/canDecide").asBoolean());
        stale(history());
    }
}
