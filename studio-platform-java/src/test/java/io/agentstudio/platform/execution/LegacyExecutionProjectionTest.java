package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class LegacyExecutionProjectionTest {
    private final ObjectNode link = JSON.createObjectNode()
            .put("engine", ApplicationRuntime.AGENTSCOPE.engine)
            .put("runner", "managed").put("officialRuntimeSessionId", "native-session");
    private final ObjectNode event = JSON.createObjectNode().put("type", "span.model_request_end")
            .put("sessionId", "native-session").put("seq", 4).put("id", "model-end")
            .put("createdAt", 1750000000000L);
    private final ObjectNode payload = event.putObject("payload").put("run_id", "run")
            .put("reply_id", "reply").put("studioReply", "untrusted");
    private final ObjectNode response = payload.putObject("response")
            .put("captureKind", "sdk-response-deltas").put("truncated", false);
    private final ArrayNode blocks = response.putArray("blocks");

    LegacyExecutionProjectionTest() {
        blocks.addObject().put("type", "reasoning").put("block_id", "reason").put("delta", "private");
        blocks.addObject().put("type", "text").put("block_id", "first").put("delta", "先核对");
        blocks.addObject().put("type", "text").put("block_id", "second").put("delta", "数据。");
        blocks.addObject().put("type", "tool_call").put("name", "lookup")
                .put("tool_call_id", "call").put("delta", "{\"key\":\"private argument\"}");
    }

    private JsonNode projected(boolean debug) {
        return LegacyExecutionProjection.event(link, "run", event, null, debug).path("payload");
    }

    private final ObjectNode preview = JSON.createObjectNode().put("sessionId", "native-session")
            .put("eventId", "evt_" + "a".repeat(32)).put("runId", "run").put("replyId", "reply")
            .put("text", "生成中");

    private ArrayNode openModel() {
        var events = JSON.createArrayNode();
        events.addObject().put("sessionId", "native-session").put("seq", 1).put("type", "session.run_started")
                .putObject("payload").put("run_id", "run");
        events.addObject().put("sessionId", "native-session").put("seq", 2).put("type", "span.model_request_start")
                .putObject("payload").put("run_id", "run").put("reply_id", "reply");
        return events;
    }

    @Test
    void onlyTheCurrentOpenModelGetsAnEphemeralSnapshotSeparateFromEvents() {
        var events = openModel();
        var before = events.deepCopy();
        var expected = preview.deepCopy();
        expected.remove("sessionId");
        assertEquals(expected, LegacyExecutionProjection.replyPreview(link, "run", events, preview));
        assertEquals(before, events);
        assertNull(LegacyExecutionProjection.replyPreview(link, "run", events, null));
        events.add(event);
        assertNull(LegacyExecutionProjection.replyPreview(link, "run", events, preview));
        for (String type : new String[]{"agent.message", "agent.tool_use", "session.interrupted",
                "session.status_idle", "session.error", "session.status_terminated"}) {
            var ended = openModel();
            ended.addObject().put("type", type);
            assertNull(LegacyExecutionProjection.replyPreview(link, "run", ended, preview), type);
        }
    }

    @Test
    void wrongScopeUnconfirmedStartsAndPrivateOrMalformedDataAreOmitted() {
        var events = openModel();
        for (String key : new String[]{"sessionId", "runId", "replyId", "eventId", "text"})
            assertNull(LegacyExecutionProjection.replyPreview(link, "run", events,
                    preview.deepCopy().put(key, "")), key);
        assertNull(LegacyExecutionProjection.replyPreview(link, "run", events, preview.deepCopy().put("source", "child")));
        assertNull(LegacyExecutionProjection.replyPreview(link, "run", events, preview.deepCopy().put("text", "a".repeat(65_537))));
        assertNull(LegacyExecutionProjection.replyPreview(link, "run", events, preview.deepCopy().put("reasoning", "private")));
        var start = (ObjectNode) events.get(1);
        start.put("source", "member");
        assertNull(LegacyExecutionProjection.replyPreview(link, "run", events, preview));
        start.remove("source");
        ((ObjectNode) start.get("payload")).put("member_key", "member");
        assertNull(LegacyExecutionProjection.replyPreview(link, "run", events, preview));
        events.remove(1);
        assertNull(LegacyExecutionProjection.replyPreview(link, "run", events, preview));
    }

    @Test
    void onlyPublicTextBeforeTheToolAppearsOnceAndDoesNotChangeTheEvidence() {
        blocks.addObject().put("type", "text").put("block_id", "third").put("delta", "later");
        var original = event.deepCopy();
        var result = projected(true);
        assertEquals("先核对数据。", result.path("studioReply").textValue());
        assertFalse(result.at("/frameworkEvent").has("studioReply"));
        assertFalse(result.at("/officialEvent/payload").has("studioReply"));
        assertEquals(response, result.get("response"));
        assertEquals(original, event);
    }

    @Test
    void rejectsNonDebugAndOtherRoutesAndDropsSpoofedRepliesOnUnrelatedEvents() {
        assertFalse(projected(false).has("studioReply"));
        assertFalse(LegacyExecutionProjection.event(link, "run", event).path("payload").has("studioReply"));
        link.remove("runner");
        assertFalse(projected(true).has("studioReply"));
        link.put("runner", "managed").put("engine", ApplicationRuntime.GOOGLE_ADK.engine);
        assertFalse(projected(true).has("studioReply"));
        link.put("engine", ApplicationRuntime.AGENTSCOPE.engine);
        event.put("type", "agent.message");
        assertFalse(projected(true).has("studioReply"));
        event.put("type", "agent.child_message");
        assertFalse(projected(true).has("studioReply"));
    }

    @Test
    void rejectsUncertainOrChildIdentities() {
        for (var node : new ObjectNode[]{event, payload}) {
            for (String field : new String[]{"source", "member_key", "member_instance_id", "parent_session_id",
                    "memberKey", "memberInstanceId", "parentSessionId"}) {
                node.put(field, "child");
                assertFalse(projected(true).has("studioReply"), field);
                node.remove(field);
            }
        }
        event.put("sessionId", "other");
        assertFalse(projected(true).has("studioReply"));
        event.put("sessionId", "native-session");
        payload.put("run_id", "other");
        assertFalse(projected(true).has("studioReply"));
        payload.put("run_id", "run").remove("reply_id");
        assertFalse(projected(true).has("studioReply"));
    }

    @Test
    void malformedOrPartialEvidenceAndFinalRepliesAreNeverPromoted() {
        response.put("captureKind", "different");
        assertFalse(projected(true).has("studioReply"));
        response.put("captureKind", "sdk-response-deltas").put("truncated", true);
        assertFalse(projected(true).has("studioReply"));
        response.remove("truncated");
        assertFalse(projected(true).has("studioReply"));
        response.put("truncated", "false");
        assertFalse(projected(true).has("studioReply"));
        response.put("truncated", false);
        payload.put("truncated", true);
        assertFalse(projected(true).has("studioReply"));
        payload.remove("truncated");
        blocks.addObject().put("type", "unknown").put("delta", "hidden");
        assertFalse(projected(true).has("studioReply"));
        blocks.remove(4);
        var text = (ObjectNode) blocks.get(1);
        text.putObject("delta").put("text", "private");
        assertFalse(projected(true).has("studioReply"));
        text.put("delta", "public");
        ((ObjectNode) blocks.get(3)).remove("tool_call_id");
        assertFalse(projected(true).has("studioReply"));
        blocks.remove(3);
        assertFalse(projected(true).has("studioReply"));
    }
}
