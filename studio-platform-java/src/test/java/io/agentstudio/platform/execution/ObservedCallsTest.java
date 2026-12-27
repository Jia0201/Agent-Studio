package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class ObservedCallsTest {
    private final ArrayNode events = JSON.createArrayNode();

    private ObjectNode add(String type) {
        int seq = events.size() + 1;
        return events.addObject().put("seq", seq).put("type", type).put("occurredAt", seq * 10)
                .putObject("payload").put("run_id", "run").put("text", "private");
    }

    private ArrayNode project() {
        var spans = JSON.createArrayNode();
        spans.addObject().put("span_id","1111111111111111").put("trace_id", "a".repeat(32))
                .put("run_id","run").put("session_id","session").put("service_name","studio-agent-java")
                .put("start_time_ms",10).put("end_time_ms",events.size()*10);
        var window = LegacyExecutionProjection.ordered(BuilderObservation.projection(events, null));
        ObservedCalls.append(spans, JSON.createObjectNode(), window.get(0), window.get(window.size()-1), window);
        return spans;
    }

    @Test
    void projectsMembersAndLoopsByInstanceAndRequestWithoutDebugBodies() {
        add("session.run_started");
        add("span.model_request_start").put("request_id","plan").put("purpose","route");
        add("span.model_request_end").put("request_id","plan").put("status","succeeded");
        add("span.agent.start").put("member_key","orders").put("member_instance_id","child");
        add("span.model_request_start").put("member_instance_id","child").put("request_id","m").put("iteration",1);
        add("span.model_request_end").put("member_instance_id","child").put("request_id","m").put("status","succeeded");
        add("tool.call").put("member_instance_id","child").put("toolCallId","t").put("toolName","lookup");
        add("tool.result").put("member_instance_id","child").put("toolCallId","t").put("isError",true);
        add("span.agent.end").put("member_key","orders").put("member_instance_id","child").put("status","succeeded");
        add("session.status_idle");
        var spans = project();
        assertEquals(5, spans.size());
        assertEquals("选择智能体", spans.at("/1/name").asText());
        assertEquals(spans.at("/0/span_id"), spans.at("/2/parent_span_id"));
        assertEquals(spans.at("/2/span_id"), spans.at("/3/parent_span_id"));
        assertEquals(spans.at("/2/span_id"), spans.at("/4/parent_span_id"));
        assertEquals("lookup",spans.at("/4/tool_name").asText());
        assertEquals("error",spans.at("/4/status").asText());
        assertFalse(spans.toString().contains("private"));
        assertEquals(spans, project());
    }

    @Test
    void nestsPeerDelegationAndKeepsRepeatedToolIdsSeparateBetweenInstances() {
        add("session.run_started");
        for (String owner : List.of("outer", "inner")) {
            var start = add("span.agent.start").put("member_instance_id", owner);
            if ("inner".equals(owner)) start.put("parent_span_id", "outer");
            add("tool.call").put("member_instance_id", owner).put("toolCallId", "t").put("toolName", "lookup");
            add("tool.result").put("member_instance_id", owner).put("toolCallId", "t").put("isError", false);
        }
        add("span.agent.end").put("member_instance_id", "inner").put("parent_span_id", "outer");
        add("span.agent.end").put("member_instance_id", "outer");
        add("session.status_idle");
        var spans = project();
        assertEquals(5, spans.size());
        assertEquals(spans.at("/1/span_id"), spans.at("/2/parent_span_id"));
        assertEquals(spans.at("/1/span_id"), spans.at("/3/parent_span_id"));
        assertEquals(spans.at("/3/span_id"), spans.at("/4/parent_span_id"));
    }

    @Test
    void neverAssumesADanglingOrForeignCallWasExecutedByTheRoot() {
        add("session.run_started");
        add("span.model_request_start").put("request_id","m");
        add("span.model_request_end").put("request_id","m").put("run_id","other");
        add("tool.call").put("member_instance_id","missing").put("toolCallId","tool");
        add("tool.result").put("member_instance_id","missing").put("toolCallId","tool");
        add("session.status_idle");
        assertEquals(1,project().size());
    }
}
