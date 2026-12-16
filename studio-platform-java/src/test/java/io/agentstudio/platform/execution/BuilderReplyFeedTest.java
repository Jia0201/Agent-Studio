package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

class BuilderReplyFeedTest {
    private static byte[] frame(String type, String target, String id, String value) {
        var dto = JSON.createObjectNode().put("sessionId", "dp").put("type", type).put("seq", -1);
        dto.putObject("payload").put("type", target).put("event_id", id).put("delta", value);
        return ("event:" + type + "\r\ndata: " + dto + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
    }

    static byte[] start() {
        return frame("event_start", "agent.message", "root", "");
    }

    static byte[] delta(String text) {
        return frame("event_delta", "agent.message", "root", text);
    }

    @Test
    void splitsTransportUtf8AndEscapedStringsWithoutStreamingPlansOrThoughts() throws Exception {
        var feed = new BuilderReplyFeed("dp");
        feed.accept(frame("event_start", "agent.thinking", "hidden", ""));
        feed.accept(frame("event_delta", "agent.thinking", "hidden", "{\"reply\":\"reason\"}"));
        feed.accept(frame("event_delta", "agent.child_message", "child", "{\"reply\":\"private\"}"));
        feed.accept(start());
        for (String chunk : List.of(" {\"re", "ply\" : \"建", "议\\", "\"", "好\\uD8",
                "3D\\uDE", "00\\n", "下一步\", \"changes\":{\"name\":\"private\"}}"))
            for (byte b : delta(chunk)) feed.accept(new byte[]{b});
        feed.accept(delta("ignore after reply"));
        var output = new ArrayList<String>();
        feed.await(40, output::add);
        assertTrue(output.size() >= 2);
        assertEquals("建议\"好😀\n下一步", String.join("", output));
    }

    @Test
    void skillTailIsPrivateUntilDrainedAndPreservesSameFrameAndLaterBytesInOrder() throws Exception {
        var output = new ArrayList<String>();
        var feed = new BuilderReplyFeed("dp", false, 4000, part -> output.add("tail=" + part));
        feed.accept(start());
        String first = " ,\"changes\":{\"files\":[{\"path\":\"SKILL.md\",\"content\":\"中";
        String second = "文\\n\\\"内容\\\"\"}]}}";
        for (String chunk : List.of("{\"reply\":\"开始\\", "\"生成\\\"\"" + first, second))
            for (byte b : delta(chunk)) feed.accept(new byte[]{b});
        assertTrue(output.isEmpty());
        feed.await(20, value -> output.add("reply=" + value));
        assertEquals(List.of("reply=开始\"生成\"", "tail=" + first, "tail=" + second), output);
    }

    @Test
    void skillTailBeginsInNextFrameAfterToolPreambleAndNeverCrossesRootBoundaries() {
        var output = new ArrayList<String>();
        var feed = new BuilderReplyFeed("dp", true, 4000, output::add);
        feed.accept(start());
        feed.accept(delta("正在查看材料"));
        feed.accept(frame("event_start", "agent.message", "final", ""));
        feed.accept(frame("event_delta", "agent.message", "final", "{\"reply\":\"完成\""));
        feed.accept(frame("event_delta", "tool.result", "tool", "private"));
        feed.accept(frame("event_delta", "agent.message", "final", ",\"changes\":"));
        feed.accept(frame("event_start", "agent.message", "foreign", ""));
        feed.accept(frame("event_delta", "agent.message", "foreign", "foreign"));
        feed.accept(frame("event_delta", "agent.message", "final", "stale"));
        feed.drain(null);
        assertEquals(List.of(",\"changes\":"), output);
    }

    @Test
    void invalidOversizedOrUnownedSkillRepliesNeverEnterTheProposalParser() {
        var output = new ArrayList<String>();
        for (String invalid : List.of("{\"reply\":\"  \"", "{\"reply\":\"\\uD800\"",
                "{\"reply\":\"\\q\"", "{\"reply\":\"12345\"", "{\"nested\":{\"reply\":\"ok\"")) {
            var feed = new BuilderReplyFeed("dp", false, 4, output::add);
            feed.accept(start());
            feed.accept(delta(invalid + ",\"changes\":{}}"));
            feed.drain(null);
        }
        var wrong = new BuilderReplyFeed("foreign", false, 4000, output::add);
        wrong.accept(start());
        wrong.accept(delta("{\"reply\":\"ok\",\"changes\":{}}"));
        wrong.drain(null);
        var oversized = new BuilderReplyFeed("dp", false, 4000, output::add);
        oversized.accept(start());
        oversized.accept(delta("{\"reply\":\"ok\""));
        oversized.accept(delta("x".repeat(65_537)));
        oversized.accept(delta("end"));
        oversized.drain(null);
        assertTrue(output.isEmpty());
    }

    @Test
    void rejectedSkillTailStopsOnlyItsOwnPreview() {
        var output = new ArrayList<String>();
        var feed = new BuilderReplyFeed("dp", false, 4000, part -> {
            output.add(part);
            throw new IllegalArgumentException();
        });
        feed.accept(start());
        feed.accept(delta("{\"reply\":\"ok\","));
        feed.accept(delta("\"changes\":{}}"));
        feed.drain(output::add);
        assertEquals(List.of("ok", ","), output);
    }

    @Test
    void fileToolsPermitASeparateReplyAfterModelPreamble() {
        var feed = new BuilderReplyFeed("dp", true, 4000);
        feed.accept(start());
        feed.accept(delta("正在检查文件".repeat(60)));
        feed.accept(delta("{\"reply\":\"仍是同一段说明\"}"));
        feed.accept(frame("event_delta", "tool.result", "tool", "{\"reply\":\"private\"}"));
        feed.accept(frame("event_start", "agent.message", "final", ""));
        feed.accept(frame("event_delta", "agent.message", "final", "{\"reply\":\"已生成"));
        feed.accept(frame("event_delta", "agent.message", "final", "文件\",\"changes\":{}}"));
        var output = new ArrayList<String>();
        feed.drain(output::add);
        assertEquals(List.of("已生成", "文件"), output);
    }

    @Test
    void fileToolsCannotJoinTwoPartiallyReadMessagesOrReuseAnId() {
        for (String id : List.of("root", "other")) {
            var feed = new BuilderReplyFeed("dp", true, 4000);
            feed.accept(start());
            feed.accept(delta(id.equals("root") ? "说明" : "{\"reply\":\"合法"));
            feed.accept(frame("event_start", "agent.message", id, ""));
            feed.accept(frame("event_delta", "agent.message", id, "{\"reply\":\"new\"}"));
            var output = new StringBuilder();
            feed.drain(output::append);
            assertEquals(id.equals("root") ? "" : "合法", output.toString());
        }
    }

    @Test
    void suppressesUnownedNestedMismatchedAndMalformedData() throws Exception {
        var output = new ArrayList<String>();
        for (var feed : List.of(new BuilderReplyFeed("wrong"), new BuilderReplyFeed("dp"))) {
            feed.accept(start());
            feed.accept(frame("event_delta", "agent.message", "other", "{\"reply\":\"wrong\"}"));
            feed.accept(delta("{\"reply\":\"wrong\"}"));
            feed.await(5, output::add);
        }
        var missedStart = new BuilderReplyFeed("dp");
        missedStart.accept(delta("{\"reply\":\"wrong\"}"));
        missedStart.await(5, output::add);
        for (String text : List.of("{\"changes\":{\"reply\":\"nested\"},\"reply\":\"late\"}",
                "<think>hidden</think>{\"reply\":\"unsafe\"}", "{\"reply\":123}",
                "{\"reply\":\"" + "a".repeat(2001) + "\"}")) {
            var feed = new BuilderReplyFeed("dp");
            feed.accept(start());
            feed.accept(delta(text));
            feed.await(5, output::add);
        }
        assertTrue(output.isEmpty());
    }
}
