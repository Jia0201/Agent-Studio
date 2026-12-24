package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.SkillBuilderModel;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.applications.SkillBuilderApi;
import io.agentstudio.platform.resources.SkillWorkspaceApi;
import io.agentstudio.platform.resources.SkillWorkspaceChecks;
import io.agentstudio.platform.transport.HttpApi;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Verifies the actual HTTP adapter, scoped model selection and runtime against a loopback double. */
class SkillBuilderRuntimeTest {
    @Test
    void streamsScopedSkillAgentBeforeCompletionAndReplaysOnlyItsVerifiedReceipt() throws Exception {
        var fixture = BuilderRuntimeTest.fixture();
        var endpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var pool = Executors.newFixedThreadPool(3);
        endpoint.setExecutor(pool);
        var base = URI.create("http://127.0.0.1:" + endpoint.getAddress().getPort());
        var submitted = new AtomicReference<String>();
        var deliveries = new AtomicInteger();
        var title = new AtomicReference<String>();
        var released = new CountDownLatch(1);
        var completed = new CountDownLatch(1);
        String first = "{\"reply\":\"检查";
        String partial = "订单\",\"changes\":{\"name\":\"金额校验\",\"description\":\"校验金额\","
                + "\"files\":[{\"path\":\"SKILL.md\",\"content\":\"# 金额";
        String last = "大于零\"}]}}";
        var polls = new AtomicInteger();
        var definition = new AtomicReference<JsonNode>();
        endpoint.createContext("/", x -> {
            String path = x.getRequestURI().getPath();
            int status = 200;
            JsonNode body = JSON.createObjectNode();
            if (path.startsWith("/api/v1/agents/")) status = 404;
            else if (path.equals("/api/workspaces"))
                body = JSON.createObjectNode().put("id", "skill-fixture");
            else if (path.equals("/api/workspaces/skill-fixture/publish"))
                body = JSON.createObjectNode().put("version", 1).put("digest", "fixture");
            else if (path.equals("/api/v1/agents")) {
                var request = (ObjectNode) JSON.readTree(x.getRequestBody());
                var config = (ObjectNode) request.remove("definition");
                definition.set(config);
                var result = JSON.createObjectNode();
                result.set("agent", request.put("status", "active"));
                result.set("definition", config.put("version", 1));
                body = result;
            } else if (path.equals("/api/v1/chats")) {
                var chat = (ObjectNode) JSON.readTree(x.getRequestBody());
                title.set(chat.path("title").asText());
                chat.put("id", "c").put("sessionId", "s").put("runtimeSessionId", "dp");
                body = JSON.createObjectNode().set("chat", chat);
            } else if (path.equals("/api/v1/chats/c/turns")) {
                deliveries.incrementAndGet();
                submitted.set(JSON.readTree(x.getRequestBody()).path("message").asText());
                body = JSON.createObjectNode().put("chatId", "c")
                        .put("sessionId", "s").put("runtimeSessionId", "dp");
            } else if (path.equals("/api/sessions/dp/events/stream")) {
                x.getResponseHeaders().set("Content-Type", "text/event-stream");
                x.sendResponseHeaders(200, 0);
                try (var stream = x.getResponseBody()) {
                    stream.write(BuilderReplyFeedTest.start());
                    stream.write(BuilderReplyFeedTest.delta(first));
                    stream.write(BuilderReplyFeedTest.delta(partial));
                    stream.flush();
                    // The model cannot finish until the browser has read actual file content.
                    try {
                        if (!released.await(5, TimeUnit.SECONDS)) return;
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    stream.write(BuilderReplyFeedTest.delta(last));
                    stream.flush();
                }
                x.close();
                return;
            } else if (path.equals("/api/sessions/dp/events")) {
                body = JSON.readTree("""
                        [
                          {"seq":1,"type":"user.message","payload":{"turn_id":"t"}},
                          {"seq":2,"type":"session.run_started","payload":{"run_id":"r","turn_id":"t"}},
                          {"seq":3,"type":"agent.message","payload":{}},
                          {"seq":4,"type":"session.status_idle","payload":{}}
                        ]
                        """);
                ((ObjectNode) body.at("/0/payload")).put("text", submitted.get());
                ((ObjectNode) body.at("/2/payload")).put("text", first + partial + last);
                if (submitted.get() == null) body = JSON.createArrayNode();
                else if (completed.getCount() != 0 && polls.incrementAndGet() < 6) {
                    var model = JSON.createObjectNode().put("seq", 3).put("type","span.model_request_start");
                    model.putObject("payload").put("run_id","r");
                    body = JSON.createArrayNode().add(body.get(0)).add(body.get(1)).add(model);
                }
            } else if (!path.startsWith("/api/v1/namespaces/")
                    && !path.equals("/api/workspaces/skill-fixture/file")) status = 404;
            var bytes = JSON.writeValueAsBytes(body);
            x.sendResponseHeaders(status, bytes.length);
            x.getResponseBody().write(bytes);
            x.close();
        });
        var official = new OfficialServiceClient(base, "fixture").dynamicScopes("default")
                .runtime(base, id());
        var compiler = new DefinitionCompiler(JSON.createObjectNode(), fixture.resources());
        var links = new ExecutionLinks(fixture.source(),
                new ConfigurationStore(fixture.source()), compiler, official);
        var skills = new SkillWorkspaceApi(
                fixture.resources(), null, new SkillWorkspaceChecks(null, Set.of(), false));
        var model = SkillBuilderModel.agent(fixture.resources(), links, false);
        var api = new SkillBuilderApi(skills, model);
        endpoint.createContext("/api/skill-builder/", x -> {
            try (x) {
                try {
                    var result = api.handle(x, fixture.actor());
                    if (result.body() instanceof HttpApi.EventStream stream) {
                        stream.write(x, () -> fixture.actor().principal());
                        return;
                    }
                    var bytes = JSON.writeValueAsBytes(result.body());
                    x.sendResponseHeaders(result.status(), bytes.length);
                    x.getResponseBody().write(bytes);
                } catch (ConfigurationStore.Failure rejected) {
                    x.sendResponseHeaders(rejected.status, -1);
                } catch (Exception failure) {
                    x.sendResponseHeaders(500, -1);
                }
            }
        });
        endpoint.start();
        try {
            var client = HttpClient.newHttpClient();
            assertEquals("BUILDER_MODEL_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                    () -> model.generate(fixture.actor(), id(), "test", "test", id())).getMessage());
            assertNull(definition.get());
            String key = id();
            var body = JSON.createObjectNode().put("deploymentId", fixture.deployment())
                    .put("input", "创建金额校验 Skill");
            body.putArray("materials").addObject().put("name", "规则.txt").put("content", "物料中的金额约束");
            var request = HttpRequest.newBuilder(base.resolve("/api/skill-builder/generate"))
                    .header("Idempotency-Key", key).header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream").timeout(java.time.Duration.ofSeconds(25))
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            var result = client.send(request, HttpResponse.BodyHandlers.ofLines());
            assertEquals(200, result.statusCode());
            assertTrue(result.headers().firstValue("Content-Type").orElseThrow().contains("text/event-stream"));
            var text = new StringBuilder();
            var file = new StringBuilder();
            var metadata = JSON.createObjectNode();
            boolean opened = false;
            var records = JSON.createArrayNode();
            JsonNode answer = null;
            try (var lines = result.body()) {
                var it = lines.iterator();
                while (it.hasNext()) {
                    String line = it.next();
                    if (!line.startsWith("data: ")) continue;
                    var event = JSON.readTree(line.substring(6));
                    switch (event.path("type").asText()) {
                        case "progress" -> records.add(event.path("record"));
                        case "delta" -> {
                            assertTrue(polls.get() < 6, "Expected preview before the final runtime snapshot");
                            text.append(event.path("text").asText());
                        }
                        case "preview" -> {
                            assertTrue(polls.get() < 6, "Preview must unlock the final runtime snapshot");
                            assertNull(answer);
                            assertEquals("检查订单", text.toString());
                            var patch = event.path("patch");
                            if (patch.has("field")) {
                                assertEquals(2, patch.size());
                                metadata.set(patch.path("field").asText(), patch.path("value"));
                            } else {
                                assertEquals(3, patch.size());
                                assertEquals("SKILL.md", patch.path("path").textValue());
                                assertTrue(patch.path("complete").isBoolean());
                                assertTrue(patch.path("text").isTextual());
                                assertEquals(1L, completed.getCount());
                                file.append(patch.get("text").textValue());
                                if (!opened) {
                                    assertTrue(file.isEmpty());
                                    assertFalse(patch.get("complete").booleanValue());
                                    opened = true;
                                } else if (patch.get("complete").booleanValue()) {
                                    assertEquals(0L, released.getCount());
                                    assertEquals("# 金额大于零", file.toString());
                                    completed.countDown();
                                } else if ("# 金额".contentEquals(file)) {
                                    released.countDown();
                                }
                            }
                        }
                        case "done" -> answer = event.path("result");
                        default -> fail("unexpected event " + event.path("error").asText());
                    }
                }
            }
            assertEquals("检查订单", text.toString());
            assertEquals(0L, released.getCount(), "Missing partial file content before the model finished");
            assertEquals(0L, completed.getCount());
            assertNotNull(answer);
            assertEquals("金额校验", answer.at("/document/name").asText());
            assertEquals(JSON.createObjectNode().put("name", "金额校验").put("description", "校验金额"), metadata);
            assertFalse(answer.path("document").has("skillType"));
            assertFalse(answer.path("document").has("entrypoint"));
            assertEquals("SKILL.md", answer.at("/document/files/0/path").asText());
            assertEquals(file.toString(), new String(Base64.getDecoder().decode(
                    answer.at("/document/files/0/contentBase64").textValue()), StandardCharsets.UTF_8));
            assertEquals(key, answer.path("requestKey").asText());
            assertEquals("accepted", records.at("/0/step").asText());
            var context = records.get(1);
            assertEquals("context", context.path("step").asText());
            assertEquals(1, context.path("materials").asInt(-1));
            assertEquals(0, context.path("files").asInt(-1));
            assertEquals(4, context.size());
            assertFalse(records.toString().contains("物料中的金额约束"));
            assertFalse(records.toString().contains("# 金额"));
            assertEquals("validated", records.get(records.size()-1).path("step").asText());
            assertEquals(records, answer.path("records"));
            assertTrue(title.get().startsWith("Skill 创建助手 "));
            assertEquals("Skill 创建助手", definition.get().path("name").asText());
            assertEquals(body.get("input"), JSON.readTree(submitted.get()).get("input"));
            assertTrue(definition.get().path("system").asText().contains("Skill 创建助手"));
            assertTrue(definition.get().path("skills").isEmpty());
            assertTrue(definition.get().path("mcpServers").isEmpty());
            var query = HttpRequest.newBuilder(base.resolve("/api/skill-builder/requests/" + key)).build();
            assertEquals(answer, JSON.readTree(client.send(query, HttpResponse.BodyHandlers.ofString()).body()));
            var replay = client.send(request, HttpResponse.BodyHandlers.ofString()).body();
            assertEquals(answer, JSON.readTree(replay.strip().substring(6)).path("result"));
            assertEquals(1, deliveries.get());
        } finally {
            endpoint.stop(0);
            pool.shutdownNow();
        }
    }
}
