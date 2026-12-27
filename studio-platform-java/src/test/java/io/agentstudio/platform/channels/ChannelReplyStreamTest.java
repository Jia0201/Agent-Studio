package io.agentstudio.platform.channels;

import static io.agentstudio.platform.channels.ExperienceGatewayFixture.add;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.persistence.ConfigurationStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

@Timeout(60)
class ChannelReplyStreamTest {
    private static final String SCHEMA = "experience-reply-delta.v1.schema.json";
    private final ExperienceChannelApiTest app = new ExperienceChannelApiTest();
    private String token, sid, run, runtime;

    @BeforeEach
    void start(@TempDir Path pins) throws Exception {
        app.pins = pins;
        app.setup();
    }

    @AfterEach
    void stop() {
        app.stop();
    }

    private void submit(boolean preview) throws Exception {
        token = app.token(preview ? app.preview() : app.guest());
        var sent = app.send(token, "question", null, "first");
        sid = sent.get("sessionId").asText();
        run = sent.at("/run/id").asText();
        assertEquals("0", sent.at("/run/lastSequence").asText());
        assertFalse(sent.toString().contains("PRIVATE"));
        var consumer = app.consumers.authenticate("Bearer " + token, null);
        runtime = app.links.session(consumer.runtimePrincipal(), sid).get("officialRuntimeSessionId").asText();
        assertTrue(runtime.matches("exec_[a-f0-9]{32}"));
    }

    private HttpRequest request(String auth, String query) {
        return HttpRequest.newBuilder(URI.create(app.base + ExperienceChannelApiTest.CHANNEL
                + "/sessions/" + sid + "/events?" + query)).timeout(Duration.ofSeconds(20))
                .header("Accept", "text/event-stream").header("Authorization", "Bearer " + auth).build();
    }

    private BufferedReader open(long after) throws Exception {
        var response = app.anonymous.send(request(token, "runId=" + run + "&after=" + after),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
        return new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
    }

    private JsonNode read(BufferedReader in, String type) throws Exception {
        assertEquals("event: " + type, in.readLine());
        String line = in.readLine();
        assertTrue(line.startsWith("data: "));
        assertFalse(line.contains("PRIVATE"));
        assertEquals("", in.readLine());
        var data = ConfigurationStore.JSON.readTree(line.substring(6));
        assertEquals(run, data.path("runId").textValue());
        var schema = type.equals("state") ? new ContractValidator(SCHEMA, "state") : new ContractValidator(SCHEMA);
        assertTrue(schema.valid(data));
        return data;
    }

    private void finish() {
        app.gateway.push(runtime, "agent.message", Map.of("text", "你好！", "run_id", run));
        app.gateway.push(runtime, "session.status_idle", Map.of("run_id", run));
    }

    @Test
    void previewReusesTheSubmissionSocketAndRecoversOnlyItsPublicTextByCursor() throws Exception {
        submit(true);
        try (var in = open(0)) {
            assertEquals("running", read(in, "state").at("/run/status").asText());
            var raw = app.gateway.events.get(runtime);
            add(raw, "agent.output.delta", Map.of("run_id", run, "reply_id", "a", "delta", "PRIVATE_CHILD"));
            ((ObjectNode) raw.get(2)).put("source", "child");
            add(raw, "agent.output.delta", Map.of("run_id", "other", "reply_id", "a", "delta", "PRIVATE_FOREIGN"));
            add(raw, "agent.output.delta", Map.of("run_id", run, "reply_id", "a", "delta", "PRIVATE_MISMATCH"));
            ((ObjectNode) raw.get(4)).put("reply_id", "mismatch");
            app.gateway.push(runtime, "agent.output.delta", Map.of("run_id", run, "reply_id", "a",
                    "delta", "你", "reasoning", "PRIVATE_REASONING"));
            assertEquals("你", read(in, "delta").at("/payload/delta").asText());
            assertTrue(app.gateway.subscribeAfter.isEmpty());
            app.gateway.disconnect(runtime);
            app.gateway.push(runtime, "agent.output.delta", Map.of("run_id", run, "reply_id", "a", "delta", "好"));
            assertEquals("好", read(in, "delta").at("/payload/delta").asText());
            assertEquals(List.of(6L), app.gateway.subscribeAfter);
            finish();
            var end = read(in, "state");
            assertEquals("succeeded", end.at("/run/status").asText());
            assertEquals("你好！", end.at("/run/result/text").asText());
            assertNull(in.readLine());
        }
        assertEquals(1, app.gateway.turns.get());
        assertEquals(0, app.gateway.httpTurns.get());
        assertTrue(app.gateway.eventQueries.isEmpty());
    }

    @Test
    void nextTurnSkipsThePreviousRunAndBrowserResumeDoesNotResubmit() throws Exception {
        submit(true);
        finish();
        var sent = app.send(token, "next", sid, "second");
        run = sent.at("/run/id").asText();
        assertEquals("4", sent.at("/run/lastSequence").asText());
        try (var in = open(4)) {
            assertEquals("6", read(in, "state").get("nextCursor").asText());
            app.gateway.push(runtime, "agent.output.delta", Map.of("run_id", run, "reply_id", "b", "delta", "你"));
            assertEquals("7", read(in, "delta").get("eventSequence").asText());
        }
        assertTrue(app.gateway.eventQueries.isEmpty());
        app.gateway.push(runtime, "agent.output.delta", Map.of("run_id", run, "reply_id", "b", "delta", "好"));
        finish();
        try (var in = open(7)) {
            assertEquals("好", read(in, "delta").at("/payload/delta").asText());
            assertEquals("你好！", read(in, "state").at("/run/result/text").asText());
            assertNull(in.readLine());
        }
        assertEquals(List.of(7L), app.gateway.subscribeAfter);
        assertEquals(2, app.gateway.turns.get());
        assertEquals(0, app.gateway.httpTurns.get());
    }

    @Test
    void guestStreamsOnlyOwnedRootTextAndOpeningRequiresAValidCursor() throws Exception {
        submit(false);
        var other = app.token(app.guest());
        assertEquals(400, app.anonymous.send(request(token, "after=0"), HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(400, app.anonymous.send(request(token, "runId=" + run + "&after=-1"),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(404, app.anonymous.send(request(other, "runId=" + run),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        try (var in = open(0)) {
            assertEquals("running", read(in, "state").at("/run/status").asText());
            var events = app.gateway.events.get(runtime);
            add(events, "agent.output.delta", Map.of("run_id", run, "reply_id", "a", "delta", "PRIVATE_CHILD"));
            ((ObjectNode) events.get(events.size() - 1)).put("source", "worker");
            app.gateway.push(runtime, "agent.output.delta", Map.of("run_id", run, "reply_id", "a",
                    "delta", "你", "reasoning", "PRIVATE_REASONING"));
            assertEquals("你", read(in, "delta").at("/payload/delta").asText());
            app.gateway.push(runtime, "agent.output.delta", Map.of("run_id", run, "reply_id", "a", "delta", "好"));
            assertEquals("好", read(in, "delta").at("/payload/delta").asText());
            finish();
            assertEquals("你好！", read(in, "state").at("/run/result/text").asText());
            assertNull(in.readLine());
        }
        assertTrue(app.gateway.eventQueries.isEmpty());
    }
}
