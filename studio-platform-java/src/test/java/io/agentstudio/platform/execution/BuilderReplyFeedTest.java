package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

class BuilderReplyFeedTest {
    @Test
    void malformedDraftWarnsOnceWithoutLeakingContent() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(BuilderDraftProgress.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try (var draft = new BuilderDraftProgress(step -> org.junit.jupiter.api.Assertions.fail())) {
            draft.accept(",bad_private_content ");
            draft.accept("unexpected_more ");
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
        assertEquals(1, events.list.size());
        var warning = events.list.get(0);
        assertEquals(ch.qos.logback.classic.Level.WARN, warning.getLevel());
        assertEquals("builder_draft_preview_rejected reason=malformed", warning.getFormattedMessage());
        org.junit.jupiter.api.Assertions.assertNull(warning.getThrowableProxy());
    }

    private static void start(BuilderReplyFeed feed) {
        feed.pushed(JSON.createObjectNode().put("type", "span.model_request_start"), null);
    }

    private static void delta(BuilderReplyFeed feed, String text) {
        delta(feed, "root", text);
    }

    private static void delta(BuilderReplyFeed feed, String id, String text) {
        var event = JSON.createObjectNode().put("type", "agent.output.delta").put("id", "e")
                .put("sessionId", "dp").put("runId", "run").put("run_id", "run").put("seq", 1)
                .put("createdAt", "2026-12-26T00:00:00Z").put("reply_id", id);
        event.putObject("payload").put("run_id", "run").put("reply_id", id).put("delta", text);
        feed.pushed(event, ExecutionEventProjector.experienceDelta("run", event));
    }

    @Test
    void draftProgressUsesOnlyRootFieldsAndCompletedMembersWithoutTheirContents() {
        var updates = JSON.createArrayNode();
        var reply = new StringBuilder();
        try (var preview = new BuilderDraftProgress(updates::add)) {
            var feed = new BuilderReplyFeed("dp", true, 2000, preview);
            start(feed);
            for (var part : List.of("{\"reply\":\"收到\",\"cha", "nges\":{\"systemPrompt\":\"",
                    "私密字段\\\"name\\\"\",\"execution\":{\"members\":[{\"id\":\"x\",\"name\":\"秘密\"")) {
                delta(feed, part);
                feed.drain(reply::append);
            }
            assertEquals("收到", reply.toString());
            assertEquals(List.of("systemPrompt", "execution"), updates.findValuesAsText("field"));
            assertTrue(updates.findValues("members").isEmpty());
            delta(feed, "},{\"id\":\"y\"}]},\"runtime\":\"pi\"}}");
            feed.drain(reply::append);
        }
        var contract = new io.agentstudio.contracts.ContractValidator("agent-builder.v1.schema.json", "draftProgress");
        updates.forEach(frame -> assertTrue(contract.valid(frame)));
        assertEquals(List.of("systemPrompt", "execution", "execution", "execution", "runtime"),
                updates.findValuesAsText("field"));
        assertEquals(List.of("1", "2"), updates.findValuesAsText("members"));
    }

    @Test
    void malformedOrUnownedPlansCannotImpersonateProgress() {
        for (String chunk : List.of("{\"reply\":\"ok\",\"changes\":{}}",
                "{\"reply\":\"ok\",\"nested\":{\"changes\":{\"name\":\"private\"}}}",
                "{\"reply\":\"ok\",\"changes\":{\"secret\":\"private\",\"name\":\"hidden\"}}",
                "{\"reply\":\"ok\",x,\"changes\":{\"name\":\"private\"}}")) {
            var updates = JSON.createArrayNode();
            try (var preview = new BuilderDraftProgress(updates::add)) {
                var feed = new BuilderReplyFeed("dp", true, 2000, preview);
                delta(feed, chunk);
                feed.drain(null);
            }
            assertTrue(updates.isEmpty());
        }
    }

    @Test
    void splitsGatewayDeltasAndEscapedStringsWithoutStreamingPlansOrThoughts() {
        var feed = new BuilderReplyFeed("dp");
        feed.pushed(JSON.createObjectNode().put("type", "agent.thinking"), null);
        feed.pushed(JSON.createObjectNode().put("type", "agent.thinking"), null);
        feed.pushed(JSON.createObjectNode().put("type", "agent.child_message"), null);
        start(feed);
        for (String chunk : List.of(" {\"re", "ply\" : \"建", "议\\", "\"", "好\\uD8",
                "3D\\uDE", "00\\n", "下一步\", \"changes\":{\"name\":\"private\"}}"))
            delta(feed, chunk);
        delta(feed, "ignore after reply");
        var output = new ArrayList<String>();
        feed.drain(output::add);
        assertTrue(output.size() >= 2);
        assertEquals("建议\"好😀\n下一步", String.join("", output));
    }

    @Test
    void skillTailIsPrivateUntilDrainedAndPreservesSameFrameAndLaterBytesInOrder() throws Exception {
        var output = new ArrayList<String>();
        var feed = new BuilderReplyFeed("dp", false, 4000, part -> output.add("tail=" + part));
        start(feed);
        String first = " ,\"changes\":{\"files\":[{\"path\":\"SKILL.md\",\"content\":\"中";
        String second = "文\\n\\\"内容\\\"\"}]}}";
        for (String chunk : List.of("{\"reply\":\"开始\\", "\"生成\\\"\"" + first, second))
            delta(feed, chunk);
        assertTrue(output.isEmpty());
        feed.drain(value -> output.add("reply=" + value));
        assertEquals(List.of("reply=开始\"生成\"", "tail=" + first, "tail=" + second), output);
    }

    @Test
    void skillTailBeginsInNextFrameAfterToolPreambleAndNeverCrossesRootBoundaries() {
        var output = new ArrayList<String>();
        var feed = new BuilderReplyFeed("dp", true, 4000, output::add);
        start(feed);
        delta(feed, "正在查看材料");
        start(feed);
        delta(feed, "final", "{\"reply\":\"完成\"");
        feed.pushed(JSON.createObjectNode().put("type", "tool.result"), null);
        delta(feed, "final", ",\"changes\":");
        start(feed);
        delta(feed, "foreign", "foreign");
        delta(feed, "final", "stale");
        feed.drain(null);
        assertEquals(List.of(",\"changes\":"), output);
    }

    @Test
    void invalidOversizedOrUnownedSkillRepliesNeverEnterTheProposalParser() {
        var output = new ArrayList<String>();
        for (String invalid : List.of("{\"reply\":\"  \"", "{\"reply\":\"\\uD800\"",
                "{\"reply\":\"\\q\"", "{\"reply\":\"12345\"", "{\"nested\":{\"reply\":\"ok\"")) {
            var feed = new BuilderReplyFeed("dp", false, 4, output::add);
            start(feed);
            delta(feed, invalid + ",\"changes\":{}}");
            feed.drain(null);
        }
        var wrong = new BuilderReplyFeed("foreign", false, 4000, output::add);
        start(wrong);
        delta(wrong, "{\"reply\":\"ok\",\"changes\":{}}");
        wrong.drain(null);
        var oversized = new BuilderReplyFeed("dp", false, 4000, output::add);
        start(oversized);
        delta(oversized, "{\"reply\":\"ok\"");
        delta(oversized, "x".repeat(65_537));
        delta(oversized, "end");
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
        start(feed);
        delta(feed, "{\"reply\":\"ok\",");
        delta(feed, "\"changes\":{}}");
        feed.drain(output::add);
        assertEquals(List.of("ok", ","), output);
    }

    @Test
    void fileToolsPermitASeparateReplyAfterModelPreamble() {
        var feed = new BuilderReplyFeed("dp", true, 4000);
        start(feed);
        delta(feed, "正在检查文件".repeat(60));
        delta(feed, "{\"reply\":\"仍是同一段说明\"}");
        feed.pushed(JSON.createObjectNode().put("type", "tool.result"), null);
        start(feed);
        delta(feed, "final", "{\"reply\":\"已生成");
        delta(feed, "final", "文件\",\"changes\":{}}");
        var output = new ArrayList<String>();
        feed.drain(output::add);
        assertEquals(List.of("已生成", "文件"), output);
    }

    @Test
    void fileToolsCannotJoinTwoPartiallyReadMessagesOrReuseAnId() {
        for (String id : List.of("root", "other")) {
            var feed = new BuilderReplyFeed("dp", true, 4000);
            start(feed);
            delta(feed, id.equals("root") ? "说明" : "{\"reply\":\"合法");
            start(feed);
            delta(feed, id, "{\"reply\":\"new\"}");
            var output = new StringBuilder();
            feed.drain(output::append);
            assertEquals(id.equals("root") ? "" : "合法", output.toString());
        }
    }

    @Test
    void suppressesUnownedNestedMismatchedAndMalformedData() throws Exception {
        var output = new ArrayList<String>();
        for (var feed : List.of(new BuilderReplyFeed("wrong"), new BuilderReplyFeed("dp"))) {
            start(feed);
            delta(feed, "{");
            delta(feed, "other", "{\"reply\":\"wrong\"}");
            delta(feed, "{\"reply\":\"wrong\"}");
            feed.drain(output::add);
        }
        for (String text : List.of("{\"changes\":{\"reply\":\"nested\"},\"reply\":\"late\"}",
                "<think>hidden</think>{\"reply\":\"unsafe\"}", "{\"reply\":123}",
                "{\"reply\":\"" + "a".repeat(2001) + "\"}")) {
            var feed = new BuilderReplyFeed("dp");
            start(feed);
            delta(feed, text);
            feed.drain(output::add);
        }
        assertTrue(output.isEmpty());
    }
}
