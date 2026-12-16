package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class PlanProgressTest {
    private final ObjectNode policy = JSON.createObjectNode().put("mode","plan")
            .put("showProgress",true).put("steps",3).put("replan",true).put("replans",1);
    private final ObjectNode receipt = JSON.createObjectNode().put("kind","studio_plan")
            .put("revision",2).put("visible",true).put("total",3).put("completed",1);
    private final ObjectNode event = JSON.createObjectNode().put("type","agent.tool_result")
            .put("seq",3).put("id","receipt").put("occurred_at","2026-12-14T12:00:00Z");
    private final ObjectNode payload = event.putObject("payload").put("name","studio_plan")
            .put("toolName","studio_plan").put("state","SUCCESS").put("output",receipt.toString());

    private JsonNode projected() {
        return LegacyExecutionProjection.event(JSON.createObjectNode(), "run", event, policy)
                .at("/payload/studioProgress");
    }

    @Test
    void onlyConfirmedVisibleProgressFromTheRootAndCurrentPlanIsReported() {
        payload.putObject("studioProgress").put("completed",99);
        assertEquals(receipt,projected());
        event.put("source","child");
        assertTrue(projected().isMissingNode());
        event.remove("source");
        policy.put("showProgress",false);
        assertTrue(projected().isMissingNode());
        policy.put("showProgress",true).put("replan",false);
        assertTrue(projected().isMissingNode());
        policy.put("replan",true).put("mode","react");
        assertTrue(projected().isMissingNode());
    }

    @Test
    void failedTruncatedAndMalformedReceiptsKeepTheirOriginalEventOnly() {
        payload.put("state","ERROR");
        assertTrue(projected().isMissingNode());
        payload.put("state","SUCCESS").put("truncated",true);
        assertTrue(projected().isMissingNode());
        payload.put("truncated",false).put("name","other");
        assertTrue(projected().isMissingNode());
        payload.put("name","studio_plan").put("output", "not a receipt");
        assertTrue(projected().isMissingNode());
        payload.put("output",receipt.put("completed",4).toString());
        assertTrue(projected().isMissingNode());
        payload.put("output",receipt.put("completed",1).put("visible",false).toString());
        assertTrue(projected().isMissingNode());
    }
}
