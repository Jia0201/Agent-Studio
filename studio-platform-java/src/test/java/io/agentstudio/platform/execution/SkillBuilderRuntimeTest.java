package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.SkillBuilderAgent;
import io.agentstudio.platform.applications.SkillBuilderApi;
import io.agentstudio.platform.applications.SkillBuilderModel;
import io.agentstudio.platform.applications.SkillBuilderService;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.SkillBuilderStore;
import io.agentstudio.platform.resources.SkillPackagesApi;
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

/** Verifies the HTTP/SSE channel and scoped gateway subscription against a loopback peer. */
class SkillBuilderRuntimeTest {
    private static ObjectNode event(int seq, String type, String run, String engine) {
        var event = JSON.createObjectNode().put("seq", seq).put("id", id()).put("runId", run)
                .put("run_id", run).put("type", type).put("createdAt", java.time.Instant.now().toString());
        event.putObject("payload").put("run_id", run).put("runtime", "agentscope").put("engine", engine)
                .put("isolation", "execution");
        return event;
    }

    private static ObjectNode delta(int seq, String text, String run, String engine) {
        var event = event(seq, "agent.output.delta", run, engine).put("reply_id", "root");
        event.withObject("/payload").put("reply_id", "root").put("delta", text);
        return event;
    }

    @Test
    void privateSessionRejectsOtherOwnersAndAllowsOnlyOneSubmissionAndHandoff() {
        var owner = new WorkspacePrincipal(id(), id(), id());
        var base = URI.create("http://127.0.0.1");
        var gateway = new OfficialServiceClient(base, id(), JSON.createArrayNode(), 8,
                new ServiceOrigins(java.util.Map.of("STUDIO_SESSION_SANDBOX_MODE", "execution")))
                .dynamicScopes("default").runtime(base, id());
        var sid = "exec_" + id().replace("-", "");
        var chat = JSON.createObjectNode().put("sessionId", sid).put("runtimeSessionId", sid)
                .put("runtime", "agentscope").put("engine", "agentscope-service-java-2.0.5")
                .put("runner", "harness").put("isolation", "execution").put("id", "chat");
        var session = new BuilderSandboxSession(gateway, owner, chat);
        var others = java.util.List.of(new WorkspacePrincipal(id(), owner.workspaceId(), owner.userId()),
                new WorkspacePrincipal(owner.tenantId(), id(), owner.userId()),
                new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), id()));
        for (var other : others)
            assertThrows(ConfigurationStore.Failure.class, () -> session.claim(gateway, other));
        assertEquals("chat", session.claim(gateway, owner));
        assertThrows(ConfigurationStore.Failure.class, () -> session.claim(gateway, owner));
        var receipt = chat.deepCopy().put("accepted", true).put("chatId", "chat")
                .put("runId", id()).put("inputEventSeq", "10");
        var admitted = session.submitted(receipt, JSON.createObjectNode());
        assertEquals(9, admitted.beforeSequence());
        for (var other : others)
            assertThrows(ConfigurationStore.Failure.class, () -> session.takeStream(gateway, other, admitted));
        assertThrows(ConfigurationStore.Failure.class, () -> session.takeStream(gateway, owner,
                new BuilderSandboxSession.Receipt(admitted.runId(), 0)));
        assertEquals(sid, session.takeStream(gateway, owner, admitted));
        assertThrows(ConfigurationStore.Failure.class, () -> session.takeStream(gateway, owner, admitted));
    }

    @Test
    void neverCoerceAnInvalidGatewaySequenceToTheStartOfHistory() {
        var receipt = JSON.createObjectNode();
        assertThrows(ConfigurationStore.Failure.class, () -> GatewayTurns.beforeSequence(receipt));
        for (var bad : java.util.List.of("0", "-1", "01", "1.5", "9223372036854775808"))
            assertThrows(ConfigurationStore.Failure.class, () -> GatewayTurns.beforeSequence(receipt.put("inputEventSeq", bad)));
        assertEquals(0, GatewayTurns.beforeSequence(receipt.put("inputEventSeq", 1)));
    }

    @Test
    void privatePreviewRejectsCrossSessionAndMixedReplyDeltas() {
        var run = id();
        for (boolean foreign : new boolean[]{true, false}) {
            var feed = new BuilderReplyFeed("session");
            var output = new StringBuilder();
            var first = delta(3, "{\"reply\":\"已", run, "engine");
            var next = delta(4, "串入\"}", run, "engine");
            if (foreign) next.put("sessionId", "other");
            else {
                next.put("reply_id", "other");
                next.withObject("/payload").put("reply_id", "other");
            }
            feed.pushed(first, ExecutionEventProjector.experienceDelta(run, first));
            feed.pushed(next, ExecutionEventProjector.experienceDelta(run, next));
            feed.drain(output::append);
            assertEquals("已", output.toString());
        }
    }

    @Test
    void compiledDefinitionRequiresTheRegisteredPinsFilesAndToolPolicy() {
        var builder = BuiltinAgent.SKILL;
        var definition = JSON.createObjectNode().put("name", builder.displayName()).put("model", "studio:" + "0".repeat(64));
        definition.set("skills", builder.pins());
        definition.set("definitionFiles", builder.files());
        assertFalse(builder.matchesCompiled(definition));
        var tool = definition.putArray("tools").addObject().putArray("configs").addObject()
                .put("name", "load_skill_through_path").put("enabled", true);
        tool.putObject("permissionPolicy").put("type", "always_allow");
        assertTrue(builder.matchesCompiled(definition));
        definition.put("system", "test");
        var receipt = definition.deepCopy();
        receipt.set("definitionFiles", builder.registrationFiles(definition));
        builder.verifyRegistration(definition, receipt);
        receipt.withObject("/definitionFiles").remove("AGENTS.md");
        assertThrows(ConfigurationStore.Failure.class, () -> builder.verifyRegistration(definition, receipt));
        assertFalse(BuiltinAgent.CARD.matchesCompiled(definition));
        assertFalse(builder.matchesCompiled(definition.deepCopy().set("skills", BuiltinAgent.CARD.pins())));
        assertFalse(builder.matchesCompiled(definition.deepCopy().set("definitionFiles", BuiltinAgent.AGENT.files())));
        tool.put("enabled", false);
        assertFalse(builder.matchesCompiled(definition));
    }

    @Test
    void workflowIsBoundToOneIdentityAndMustBeIntact() {
        var skill = BuiltinAgent.resolve("studio-internal-skill-builder-v1").files();
        var home = BuiltinAgent.resolve("studio-internal-builder-v2").files();
        assertTrue(BuiltinAgent.SKILL.files().equals(skill));
        assertFalse(BuiltinAgent.AGENT.files().equals(skill));
        assertFalse(BuiltinAgent.SKILL.files().equals(home));
        assertFalse(BuiltinAgent.CARD.files().equals(skill));
        assertFalse(BuiltinAgent.SKILL.files().equals(skill.deepCopy().setAll(home)));
        String reference = "skills/skill-creator/references/skill-package.md";
        assertFalse(BuiltinAgent.SKILL.files().equals(skill.deepCopy().put(reference, "changed")));
        skill.remove(reference);
        assertFalse(BuiltinAgent.SKILL.files().equals(skill));
    }

    @Test
    void streamsScopedSkillAgentBeforeCompletionAndReplaysOnlyItsVerifiedReceipt() throws Exception {
        var fixture = BuilderRuntimeTest.fixture();
        var endpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var pool = Executors.newFixedThreadPool(4);
        endpoint.setExecutor(pool);
        var base = URI.create("http://127.0.0.1:" + endpoint.getAddress().getPort());
        var submitted = new AtomicReference<String>();
        var deliveries = new AtomicInteger();
        var title = new AtomicReference<String>();
        var agentRuntime = new AtomicReference<String>();
        var chatRuntime = new AtomicReference<String>();
        var workspaceFiles = JSON.createObjectNode();
        var released = new CountDownLatch(1);
        var completed = new CountDownLatch(1);
        String first = "{\"reply\":\"检查";
        String partial = "订单\",\"changes\":{\"name\":\"金额校验\",\"description\":\"校验金额\","
                + "\"files\":[{\"path\":\"SKILL.md\",\"content\":\"# 金额";
        String last = "大于零\"}]}}";
        var finalSent = new CountDownLatch(1);
        var historyReads = new AtomicInteger();
        var socket = new SkillTurnSocketFixture();
        var eventToken = id();
        var controlToken = id();
        var definition = new AtomicReference<JsonNode>();
        var registration = new AtomicReference<JsonNode>();
        var registrations = new AtomicInteger();
        var uploads = new AtomicInteger();
        var optimizeSession = "exec_" + id().replace("-", "");
        var session = "exec_" + id().replace("-", "");
        var run = id();
        var engine = "agentscope-service-java-2.0.5";
        var principal = fixture.actor().principal();
        var owner = String.join("/", principal.tenantId(), principal.workspaceId(), principal.userId());
        var direct = new AtomicInteger();
        var closed = new AtomicInteger();
        var timing = new AtomicReference<JdbcTiming>();
        var beforeGateway = new AtomicInteger();
        var beforeSubmit = new AtomicInteger();
        var controls = new AtomicInteger();
        var calls = new AtomicInteger();
        endpoint.createContext("/", x -> {
            if (calls.incrementAndGet() == 1) beforeGateway.set(timing.get().statements());
            String path = x.getRequestURI().getPath();
            int status = 200;
            JsonNode body = JSON.createObjectNode();
            var prefix = "/internal/isolated";
            if (path.equals("/api/v1/runtimes") || path.equals(prefix + "/api/v1/runtimes")) {
                var catalog = JSON.createObjectNode().put("sessionIsolation", "execution");
                catalog.putArray("runtimes").addObject().put("id", "agentscope").put("engineId", engine)
                        .put("runner", "harness").put("enabled", true).put("available", true)
                        .putArray("capabilities").add("execution-isolation");
                var bytes = JSON.writeValueAsBytes(catalog);
                x.sendResponseHeaders(200, bytes.length);
                x.getResponseBody().write(bytes);
                x.close();
                return;
            }
            if (!path.startsWith(prefix + "/api/") || (!path.startsWith(prefix + "/api/v1/namespaces/")
                    && !owner.equals(x.getRequestHeaders().getFirst("X-Studio-Owner")))) {
                direct.incrementAndGet();
                x.sendResponseHeaders(403, -1);
                x.close();
                return;
            }
            path = path.substring(prefix.length());
            if (path.startsWith("/api/v1/agents/")) {
                var prior = registration.get();
                if (prior != null && path.equals("/api/v1/agents/" + prior.at("/agent/id").asText()))
                    body = prior;
                else status = 404;
            } else if (path.startsWith("/api/workspaces")) {
                uploads.incrementAndGet();
                status = 409;
            } else if (path.equals("/api/v1/agents")) {
                var request = (ObjectNode) JSON.readTree(x.getRequestBody());
                var config = (ObjectNode) request.remove("definition");
                agentRuntime.set(x.getRequestHeaders().getFirst("X-Studio-Agent-Runtime"));
                workspaceFiles.setAll((ObjectNode) config.path("definitionFiles"));
                definition.set(config);
                var result = JSON.createObjectNode();
                result.set("agent", request.put("status", "active").put("runtime", "agentscope").put("engine", engine));
                result.set("definition", config.put("version", 1));
                registrations.incrementAndGet();
                registration.set(result.deepCopy());
                body = result;
            } else if (path.equals("/api/v1/chats")) {
                var chat = (ObjectNode) JSON.readTree(x.getRequestBody());
                chatRuntime.set(x.getRequestHeaders().getFirst("X-Studio-Agent-Runtime"));
                title.set(chat.path("title").asText());
                boolean firstChat = closed.get() == 0;
                String current = firstChat ? session : optimizeSession;
                chat.put("id", firstChat ? "c" : "c2").put("sessionId", current).put("runtimeSessionId", current)
                        .put("runtime", "agentscope").put("engine", engine).put("isolation", "execution")
                        .put("runner", "harness");
                body = JSON.createObjectNode().set("chat", chat);
            } else if (path.equals("/api/v1/sessions/" + (closed.get() == 0 ? session : optimizeSession))
                    && "DELETE".equals(x.getRequestMethod())) {
                closed.incrementAndGet();
                body = JSON.createObjectNode().put("status", "closed");
            } else if (path.equals("/api/sessions/" + (closed.get() == 0 ? session : optimizeSession) + "/events")) {
                // Each private session gets one empty-session check, always before submit.
                if (deliveries.get() != closed.get() || historyReads.incrementAndGet() != closed.get() + 1) {
                    direct.incrementAndGet();
                    status = 409;
                }
                body = JSON.createArrayNode();
            } else if (path.endsWith("/turns") || path.endsWith("/events/stream")) {
                direct.incrementAndGet();
                status = 409;
            } else if (!path.startsWith("/api/v1/namespaces/")) status = 404;
            var bytes = JSON.writeValueAsBytes(body);
            x.sendResponseHeaders(status, bytes.length);
            x.getResponseBody().write(bytes);
            x.close();
        });
        var origins = new ServiceOrigins(
                java.util.Map.of("STUDIO_SESSION_SANDBOX_MODE", "execution"));
        var official = new OfficialServiceClient(base, controlToken, JSON.createArrayNode(), 8, origins).dynamicScopes("default")
                .runtime(base, eventToken).eventPort(socket.port());
        var compiler = new DefinitionCompiler(JSON.createObjectNode(), fixture.resources());
        var links = new ExecutionLinks(fixture.source(),
                new ConfigurationStore(fixture.source()), compiler, official);
        var archives = new java.util.concurrent.ConcurrentHashMap<String, byte[]>();
        var skills = new SkillWorkspaceApi(fixture.resources(), new SkillPackagesApi.Blobs() {
            public void put(String key, byte[] data) { archives.put(key, data); }
            public byte[] get(String key) { return archives.get(key); }
        }, new SkillWorkspaceChecks(null, Set.of(), false));
        var model = SkillBuilderModel.agent(fixture.resources(), links, false);
        var api = new SkillBuilderApi(new SkillBuilderService(skills, new SkillBuilderAgent(model),
                new SkillBuilderStore(skills.resources.db)));
        endpoint.createContext("/api/skill", x -> {
            try (x; var counter = JdbcTiming.begin()) {
                timing.set(counter);
                try {
                    var result = x.getRequestURI().getPath().equals("/api/skill-workspaces")
                            ? skills.handle(x, fixture.actor()) : api.handle(x, fixture.actor());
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
        try (socket) {
            var client = HttpClient.newHttpClient();
            for (var invalid : java.util.List.of(
                    new OfficialServiceClient(base, controlToken).dynamicScopes("default").runtime(base, id()),
                    new OfficialServiceClient(base, controlToken, JSON.createArrayNode(), 8, origins).dynamicScopes("default"))) {
                var blocked = new ExecutionLinks(fixture.source(), new ConfigurationStore(fixture.source()), compiler, invalid);
                assertEquals("AGENT_GATEWAY_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                        () -> blocked.builderRuntime(fixture.resources()).generateSkill(fixture.actor(), null,
                                "test", "test", id(), null, BuilderRunRecords.forSkill(null))).getMessage());
            }
            var noSocket = new OfficialServiceClient(base, controlToken, JSON.createArrayNode(), 8, origins)
                    .dynamicScopes("default").runtime(base, eventToken);
            var blocked = new ExecutionLinks(fixture.source(), new ConfigurationStore(fixture.source()), compiler, noSocket);
            assertEquals("AGENT_GATEWAY_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class, () ->
                    SkillBuilderModel.agent(fixture.resources(), blocked, false).createSkill(fixture.actor(),
                            fixture.deployment(), "test", "test", id(), id(), null, BuilderRunRecords.forSkill(null)))
                    .getMessage());
            assertEquals("AGENT_GATEWAY_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class, () ->
                    blocked.builderRuntime(fixture.resources()).generateSkill(fixture.actor(), null,
                            "test", "test", id(), null, BuilderRunRecords.forSkill(null))).getMessage());
            assertEquals(0, calls.get(), "Gateway validation must precede registration");
            assertEquals("BUILDER_MODEL_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                    () -> model.createSkill(fixture.actor(), id(), "test", "test", id(), id(), null, BuilderRunRecords.forSkill(null))).getMessage());
            assertNull(definition.get());
            var eventsSent = pool.submit(() -> {
                try (var submission = socket.accept(owner, eventToken, controlToken)) {
                    var command = submission.command();
                    assertEquals("submit", command.path("op").textValue());
                    assertEquals("c", command.path("chatId").textValue());
                    beforeSubmit.set(timing.get().statements());
                    controls.set(calls.get() - historyReads.get());
                    deliveries.incrementAndGet();
                    submitted.set(command.at("/turn/message").textValue());
                    submission.emit(JSON.createObjectNode().put("chatId", "c").put("inputEventSeq", "1")
                            .put("sessionId", session).put("runtimeSessionId", session).put("runId", run)
                            .put("runtime", "agentscope").put("engine", engine).put("isolation", "execution")
                            .put("accepted", true));
                    var input = event(1, "user.message", run, engine);
                    input.withObject("/payload").put("text", submitted.get()).put("turn_id", "t");
                    submission.emit(input);
                    submission.disconnect();
                }
                // A lost socket after admission must resume at the consumed cursor, never submit again.
                try (var subscription = socket.accept(owner, eventToken, null)) {
                    assertEquals(JSON.createObjectNode().put("op", "subscribe").put("sessionId", session).put("after", "1"),
                            subscription.command());
                    var start = event(2, "session.run_started", run, engine);
                    start.withObject("/payload").put("turn_id", "t");
                    subscription.emit(start);
                    var modelStart = event(3, "span.model_request_start", run, engine);
                    subscription.emit(modelStart);
                    subscription.emit(modelStart);
                    var call = event(4, "tool.call", run, engine);
                    call.withObject("/payload").put("toolName", "load_skill_through_path").put("toolCallId", "read1");
                    subscription.emit(call);
                    var result = event(5, "tool.result", run, engine);
                    result.withObject("/payload").put("toolName", "load_skill_through_path").put("toolCallId", "read1")
                            .put("isError", false);
                    subscription.emit(result);
                    subscription.emit(delta(6, first, run, engine));
                    subscription.emit(delta(7, partial, run, engine));
                    assertTrue(released.await(15, TimeUnit.SECONDS), "Expected partial file before final delta");
                    subscription.emit(delta(8, last, run, engine));
                    assertTrue(completed.await(15, TimeUnit.SECONDS), "Expected live file preview");
                    finalSent.countDown();
                    var message = event(9, "agent.message", run, engine).put("reply_id", "root");
                    message.withObject("/payload").put("reply_id", "root").put("text", first + partial + last);
                    subscription.emit(message);
                    subscription.emit(event(10, "session.status_idle", run, engine));
                    var finished = event(11, "session.run_finished", run, engine);
                    finished.withObject("/payload").put("status", "succeeded").put("output", first + partial + last);
                    subscription.emit(finished);
                }
                return true;
            });
            String key = id();
            var body = JSON.createObjectNode().put("deploymentId", fixture.deployment())
                    .put("mode", "step").put("input", "创建金额校验 Skill");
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
            var steps = JSON.createArrayNode();
            JsonNode answer = null;
            try (var lines = result.body()) {
                var it = lines.iterator();
                while (it.hasNext()) {
                    String line = it.next();
                    if (!line.startsWith("data: ")) continue;
                    var event = JSON.readTree(line.substring(6));
                    switch (event.path("type").asText()) {
                        case "progress" -> {
                            var record = event.path("record");
                            if ("agent".equals(record.path("step").asText())) steps.add(record);
                            else records.add(record);
                        }
                        case "delta" -> {
                            assertEquals(java.util.List.of("model_start", "tool_start", "tool_end"),
                                    steps.findValuesAsText("kind"), "Observed steps must precede the reply");
                            assertEquals(1, finalSent.getCount(), "Expected preview before the final runtime snapshot");
                            text.append(event.path("text").asText());
                        }
                        case "preview" -> {
                            assertEquals(1, finalSent.getCount(), "Preview must unlock the final runtime snapshot");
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
                        default -> {
                            if (eventsSent.isDone()) eventsSent.get();
                            fail("unexpected event " + event.path("error").asText());
                        }
                    }
                }
            }
            assertEquals("检查订单", text.toString());
            assertEquals(0L, released.getCount(), "Missing partial file content before the model finished");
            assertEquals(0L, completed.getCount());
            assertNotNull(answer);
            assertEquals("金额校验", answer.at("/pendingDocument/name").asText());
            assertEquals(JSON.createObjectNode().put("name", "金额校验").put("description", "校验金额"), metadata);
            assertFalse(answer.path("pendingDocument").has("skillType"));
            assertFalse(answer.path("pendingDocument").has("entrypoint"));
            assertEquals("SKILL.md", answer.at("/pendingDocument/files/0/path").asText());
            assertEquals(file.toString(), new String(Base64.getDecoder().decode(
                    answer.at("/pendingDocument/files/0/contentBase64").textValue()), StandardCharsets.UTF_8));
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
            assertEquals(java.util.List.of("model_start", "tool_start", "tool_end"), steps.findValuesAsText("kind"));
            assertEquals(steps, answer.path("agentSteps"));
            assertFalse(steps.toString().contains("read1"));
            assertEquals(JSON.createArrayNode().add("load_skill_through_path"), answer.path("tools"));
            assertTrue(records.toString().contains("load_skill"));
            assertFalse(records.toString().contains("read1"));
            assertTrue(title.get().startsWith("Skill 创建助手 "));
            assertEquals("Skill 创建助手", definition.get().path("name").asText());
            assertEquals(body.get("input"), JSON.readTree(submitted.get()).get("input"));
            assertEquals("agentscope", agentRuntime.get());
            assertEquals("agentscope", chatRuntime.get());
            String system = definition.get().path("system").asText();
            assertEquals(SkillBuilderApi.systemPrompt().strip(), system);
            assertTrue(system.contains("skill-creator"));
            assertTrue(system.contains("verification-before-completion"));
            assertTrue(system.contains("STUDIO_INPUT"));
            assertFalse(system.contains("agent-builder-workflow"));
            assertEquals(system, workspaceFiles.remove("AGENTS.md").textValue());
            assertTrue(BuiltinAgent.SKILL.files().equals(workspaceFiles));
            var pins = definition.get().path("skills");
            assertTrue(BuiltinAgent.SKILL.pins().equals(pins));
            assertFalse(BuiltinAgent.AGENT.pins().equals(pins));
            assertFalse(BuiltinAgent.SKILL.pins().equals(JSON.createArrayNode()));
            assertEquals(2, pins.size());
            assertEquals("skill-creator", pins.at("/0/name").textValue());
            assertEquals("verification-before-completion", pins.at("/1/name").textValue());
            assertEquals(9, workspaceFiles.size()); // Four files per Skill and the no-memory marker.
            for (var pin : pins) {
                assertTrue(pin.path("version").asText().matches("[a-f0-9]{40}"));
                String prefix = "skills/" + pin.path("name").asText() + "/";
                assertTrue(workspaceFiles.path(prefix + "SKILL.md").asText().contains("STUDIO_INPUT"));
                assertTrue(workspaceFiles.path(prefix + "references/upstream-SKILL.md").asText()
                        .startsWith("---\nname: " + pin.path("name").asText() + "\n"));
                assertFalse(workspaceFiles.path(prefix + "LICENSE.txt").asText().isBlank());
            }
            assertTrue(workspaceFiles.has("skills/skill-creator/references/skill-package.md"));
            assertTrue(workspaceFiles.has("skills/verification-before-completion/references/sandbox-checks.md"));
            assertTrue(definition.get().path("maxIters").asInt() > 1);
            assertFalse(definition.get().at("/tools/0/defaultConfig/enabled").asBoolean(true));
            int enabled = 0;
            for (var tool : definition.get().at("/tools/0/configs")) {
                if (!tool.path("enabled").asBoolean()) continue;
                assertEquals("load_skill_through_path", tool.path("name").asText());
                assertEquals("always_allow", tool.at("/permissionPolicy/type").asText());
                enabled++;
            }
            assertEquals(1, enabled);
            assertTrue(definition.get().path("mcpServers").isEmpty());
            var query = HttpRequest.newBuilder(base.resolve("/api/skill-builder/requests/" + key)).build();
            assertEquals(answer, JSON.readTree(client.send(query, HttpResponse.BodyHandlers.ofString()).body()));
            var replay = client.send(request, HttpResponse.BodyHandlers.ofString()).body();
            assertEquals(answer, JSON.readTree(replay.strip().substring(6)).path("result"));
            assertEquals("execution", answer.path("environment").textValue());
            assertEquals("harness", answer.path("runner").textValue());
            assertEquals(0, direct.get());
            assertEquals(1, closed.get());
            assertEquals("pending", answer.path("state").asText());
            assertFalse(answer.has("document"));
            var decision = HttpRequest.newBuilder(URI.create(query.uri() + "/decision"))
                    .header("Idempotency-Key", key)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"approve\"}")).build();
            var approved = JSON.readTree(client.send(decision, HttpResponse.BodyHandlers.ofString()).body());
            assertEquals("approved", approved.path("state").asText(), approved::toString);
            assertEquals(steps, approved.path("agentSteps"));
            assertEquals(answer.path("pendingDocument"), approved.path("document"));
            assertFalse(approved.has("pendingDocument"));
            assertEquals(approved, JSON.readTree(client.send(query, HttpResponse.BodyHandlers.ofString()).body()));
            assertTrue(eventsSent.get(5, TimeUnit.SECONDS));
            assertEquals(1, deliveries.get());
            assertEquals(1, historyReads.get());
            assertAll("Startup budget",
                    () -> assertEquals(0, uploads.get(), "Separate file uploads"),
                    () -> assertEquals(5, controls.get(), "Gateway control calls"),
                    () -> assertEquals(8, beforeGateway.get(), "SQL before gateway"),
                    () -> assertEquals(17, beforeSubmit.get(), "SQL before submit"));
            int beforeOptimization = calls.get();

            // A saved source takes the optimization branch. Resolve the same assistant in a fresh session.
            var save = post(base.resolve("/api/skill-workspaces"), approved.get("document"));
            var stored = client.send(save, HttpResponse.BodyHandlers.ofString());
            assertEquals(201, stored.statusCode());
            var state = JSON.readTree(stored.body());
            var optimize = JSON.createObjectNode().put("deploymentId", fixture.deployment())
                    .put("mode", "auto").put("input", "优化校验，补充币种");
            optimize.putObject("source").put("id", state.get("id").asText())
                    .put("contentDigest", state.get("contentDigest").asText());
            var second = pool.submit(() -> {
                try (var connection = socket.accept(owner, eventToken, controlToken)) {
                    assertTrue(calls.get() - beforeOptimization <= 4, "Unexpected extra preparation calls");
                    deliveries.incrementAndGet();
                    verifyOptimization(connection, optimizeSession, engine);
                }
                return true;
            });
            var edit = post(request.uri(), optimize);
            var response = client.send(edit, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertTrue(second.get(5, TimeUnit.SECONDS));
            assertEquals("校验金额和币种", JSON.readTree(response.body()).at("/document/description").asText());
            assertEquals(2, historyReads.get());
            assertEquals(2, deliveries.get());
            assertEquals(2, closed.get());
            assertEquals(1, registrations.get());
            assertEquals(0, uploads.get(), "No workspace re-upload on optimization");
            assertEquals(0, direct.get());
            int beforeReplay = calls.get();
            assertEquals(JSON.readTree(response.body()),
                    JSON.readTree(client.send(edit, HttpResponse.BodyHandlers.ofString()).body()));
            assertEquals(beforeReplay, calls.get());
            assertEquals(2, deliveries.get());
        } finally {
            endpoint.stop(0);
            pool.shutdownNow();
        }
    }

    private static HttpRequest post(URI uri, JsonNode body) {
        return HttpRequest.newBuilder(uri).header("Idempotency-Key", id()).header("Content-Type", "application/json")
                .timeout(java.time.Duration.ofSeconds(20)).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
    }

    private static void verifyOptimization(SkillTurnSocketFixture.Connection connection, String session, String engine)
            throws Exception {
        var command = connection.command();
        assertEquals("submit", command.path("op").asText());
        assertEquals("c2", command.path("chatId").asText());
        String text = command.at("/turn/message").asText();
        var context = JSON.readTree(text);
        assertEquals("优化校验，补充币种", context.path("input").asText());
        assertEquals("# 金额大于零", context.at("/draft/files/0/content").asText());
        String run = id();
        // A status-created event preceded the input. Taking over the socket must start at sequence 2.
        connection.emit(JSON.createObjectNode().put("chatId", "c2").put("inputEventSeq", "2")
                .put("sessionId", session).put("runtimeSessionId", session).put("runId", run)
                .put("runtime", "agentscope").put("engine", engine).put("isolation", "execution")
                .put("accepted", true));
        var input = event(2, "user.message", run, engine);
        input.withObject("/payload").put("text", text).put("turn_id", run);
        connection.emit(input);
        var start = event(3, "session.run_started", run, engine);
        start.withObject("/payload").put("turn_id", run);
        connection.emit(start);
        var reply = "{\"reply\":\"已优化\",\"changes\":{\"description\":\"校验金额和币种\"}}";
        var message = event(4, "agent.message", run, engine).put("reply_id", "root");
        message.withObject("/payload").put("reply_id", "root").put("text", reply);
        connection.emit(message);
        connection.emit(event(5, "session.status_idle", run, engine));
        var finished = event(6, "session.run_finished", run, engine);
        finished.withObject("/payload").put("status", "succeeded").put("output", reply);
        connection.emit(finished);
    }
}
