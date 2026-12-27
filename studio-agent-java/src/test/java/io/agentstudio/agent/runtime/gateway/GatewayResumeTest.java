package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class GatewayResumeTest extends GatewayResumeFixture {
    @ParameterizedTest
    @EnumSource(RuntimeKind.class)
    void missingPublishedAttachmentReturnsAnErrorToTheWorkerWithoutAbortingTheTurn(RuntimeKind kind)
            throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(mysqlFile == null && redisFile == null);
        requireNativeWorker(kind);
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1/chat/completions", exchange -> teamModel(exchange, "references/absent.md"));
        stub.start();
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        try (var connection = openLocalDatabase(); var registry = registry(kind, origin)) {
            var spec = team(origin);
            registry.registerAgent("tenant", "space", spec, kind.id(), OWNER);
            var chat = registry.createChat("tenant", "space", spec.id(), "A", kind.id(), OWNER);
            turn(registry, chat, "private-main-turn", "public-final");
            assertEquals(4, requests.size());
            String feedback = requests.get(2).path("messages").toString();
            assertTrue(feedback.contains("SKILL_FILE_NOT_FOUND"));
            assertFalse(feedback.contains("skills/guide/") || feedback.contains(GUIDE));
            assertTrue(requests.get(3).path("messages").toString().contains("worker-result"));
            var events = registry.eventStore().sessionTranscript(chat.sessionId(), 0);
            var results = events.stream().filter(e -> "tool.result".equals(e.type())).toList();
            assertEquals(1, results.size());
            assertEquals("worker", results.get(0).source());
            assertEquals("approved", results.get(0).payload().path("toolCallId").asText());
            assertTrue(results.get(0).payload().path("isError").asBoolean());
            assertFalse(events.stream().anyMatch(e -> e.payload().toString().contains("absent.md")));
        } finally {
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }

    @ParameterizedTest
    @EnumSource(RuntimeKind.class)
    void routesEachMemberAndToolThroughFrozenModelsKeepingOnlyTheMainCheckpoint(RuntimeKind kind)
            throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(mysqlFile == null && redisFile == null);
        requireNativeWorker(kind);
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1/chat/completions", this::teamModel);
        stub.start();
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        try (var connection = openLocalDatabase()) {
            var spec = team(origin);
            RuntimeChatSession chat;
            try (var registry = registry(kind, origin)) {
                var registration = registry.registerAgent("tenant", "space", spec, kind.id(), OWNER);
                assertFalse(registration.toString().contains(GUIDE));
                assertTrue(registration.at("/definition/definitionFiles").isEmpty());
                chat = registry.createChat("tenant", "space", spec.id(), "A", kind.id(), OWNER);
                turn(registry, chat, "private-main-turn", "public-final");
                assertEquals(List.of("lead-model", "worker-model", "worker-model", "lead-model"),
                        requests.stream().map(r -> r.path("model").asText()).toList());
                String tool = switch (kind) {
                    case AGENTSCOPE -> "agent_spawn";
                    case GOOGLE_ADK -> "member_0";
                    case PI -> "subagent";
                };
                assertTrue(requests.get(0).path("tools").toString().contains(tool));
                assertFalse(requests.get(0).path("tools").toString().contains(TOOL));
                assertTrue(requests.get(1).path("tools").toString().contains(TOOL));
                assertFalse(requests.get(1).path("tools").toString().contains(tool));
                String context = requests.get(1).path("messages").toString();
                assertTrue(context.contains("lookup") && context.contains("Worker instructions"));
                assertFalse(context.contains("private-main-turn") || context.contains("Lead instructions"));
                assertTrue(requests.get(2).path("messages").toString().contains(GUIDE));
                assertTrue(requests.get(3).path("messages").toString().contains("worker-result"));
                var events = registry.eventStore().sessionTranscript(chat.sessionId(), 0);
                var calls = events.stream().filter(e -> "tool.call".equals(e.type())).toList();
                assertEquals(1, calls.size());
                assertEquals("worker", calls.get(0).source());
                assertEquals("approved", calls.get(0).payload().path("toolCallId").asText());
                assertEquals(1, events.stream().filter(e -> "span.agent.start".equals(e.type())).count());
                assertEquals(0, events.stream().filter(e -> "span.model_request_end".equals(e.type())
                        && "decision".equals(e.payload().path("model_role").asText())).count());
                assertFalse(events.stream().anyMatch(e -> e.payload().toString().contains("worker-result")
                        || e.payload().toString().contains(GUIDE)));
            }
            try (var registry = registry(kind, origin)) {
                turn(registry, resolve(registry, chat, spec), "second-turn", "second-final");
                assertEquals(5, requests.size());
                String history = requests.get(4).path("messages").toString();
                assertTrue(history.contains("private-main-turn") && history.contains("public-final"));
                assertFalse(history.contains(GUIDE) || history.contains("Worker instructions"));
            }
        } finally {
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }

    @ParameterizedTest
    @EnumSource(RuntimeKind.class)
    void privateDebugDetailsFollowTheDelegationAndNeverAppearInOrdinaryHistory(RuntimeKind kind) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(mysqlFile == null && redisFile == null);
        requireNativeWorker(kind);
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1/chat/completions", this::teamModel);
        stub.start();
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        String control = UUID.randomUUID().toString(), internal = UUID.randomUUID().toString();
        var access = RuntimeAccess.load(HOST, Map.of("STUDIO_AGENT_RUNTIME_TOKEN", control,
                "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", internal));
        try (var connection = openLocalDatabase(); var registry = registry(kind, origin);
                var gateway = new MultiRuntimeHttpServer(HOST, 0, registry, access)) {
            gateway.start();
            var spec = team(origin);
            registry.registerAgent("tenant", "space", spec, kind.id(), OWNER);
            var chat = registry.createChat("tenant", "space", spec.id(), "A", kind.id(), OWNER);
            String base = "http://" + HOST + ":" + gateway.port() + "/internal/isolated/api/";
            var client = HttpClient.newHttpClient();
            var post = HttpRequest.newBuilder(URI.create(base + "v1/chats/" + chat.chatId() + "/turns?tenant=tenant&namespace=space"))
                    .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + control)
                    .header("X-Studio-Owner", OWNER).header("Content-Type", "application/json");
            var body = JSON.createObjectNode().put("message", "private-main-turn").put("debugCapture", true);
            submitVersion(client, post, body, 400);
            body.put("expectedAgentId", spec.id());
            submitVersion(client, post, body.deepCopy().put("debugCapture", "true"), 400);
            assertTrue(registry.eventStore().list(chat.sessionId(), 0, 10).isEmpty());
            var receipt = submitVersion(client, post, body, 202);
            awaitTurn(registry, chat, receipt, "public-final");
            String history = base + "sessions/" + chat.sessionId() + "/events?after=0&debug_run=";
            var read = HttpRequest.newBuilder(URI.create(history + receipt.path("runId").asText()))
                    .timeout(Duration.ofSeconds(10)).header("X-Builder-Internal-Token", internal)
                    .header("X-Builder-Internal-User", "namespace:tenant:space").header("X-Studio-Owner", OWNER);
            var handler = HttpResponse.BodyHandlers.ofString();
            var transcript = client.send(read.build(), handler);
            assertEquals(200, transcript.statusCode());
            assertTrue(transcript.body().contains("debugDetails"));
            assertFalse(transcript.body().contains("agent.output.delta"));
            assertEquals(404, client.send(read.copy().setHeader("X-Studio-Owner", "tenant/space/bob").build(), handler).statusCode());
            assertEquals(400, client.send(read.copy().uri(URI.create(history + "0-0-0-0-0")).build(), handler).statusCode());
            var other = client.send(read.copy().uri(URI.create(history + UUID.randomUUID())).build(), handler);
            assertEquals(200, other.statusCode());
            assertFalse(other.body().contains("debugDetails"));
            var journal = registry.historyStore();
            var events = journal.page(chat.sessionId(), 0, 1000, false, receipt.path("runId").asText()).events();
            var model = events.stream().filter(e -> "span.model_request_end".equals(e.type())).toList();
            assertEquals(4, model.size());
            for (var call : model) {
                assertTrue(call.payload().at("/debugDetails/request").asText().contains("messages"));
                assertTrue(call.payload().at("/debugDetails/response").asText().contains("finishReason"));
                assertFalse(call.payload().toString().contains(modelKey));
            }
            var tool = events.stream().filter(e -> "tool.call".equals(e.type())).findFirst().orElseThrow();
            assertEquals(1, tool.payload().path("iteration").asInt());
            assertEquals(model.get(1).payload().get("request_id"), tool.payload().get("execution_request_id"));
            assertTrue(tool.payload().at("/debugDetails/input").asText().contains("guide"));
            assertTrue(events.stream().anyMatch(e -> "tool.result".equals(e.type())
                    && e.payload().at("/debugDetails/output").asText().contains(GUIDE)));
            assertTrue(events.stream().anyMatch(e -> "span.agent.end".equals(e.type())
                    && "worker-result".equals(e.payload().at("/debugDetails/output").asText())));
            assertTrue(model.get(3).payload().at("/debugDetails/request").asText().contains("worker-result"));
            for (var page : List.of(journal.page(chat.sessionId(), 0, 1000, false),
                    journal.page(chat.sessionId(), 0, 1000, true),
                    journal.page(chat.sessionId(), 0, 1000, false, UUID.randomUUID().toString())))
                assertFalse(page.events().stream().anyMatch(e -> e.payload().has("debugDetails")));
        } finally {
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }

    @ParameterizedTest
    @EnumSource(RuntimeKind.class)
    void singleMemberKeepsOnlyItsOwnResponsesContinuation(RuntimeKind kind)
            throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(mysqlFile == null && redisFile == null);
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1", exchange -> {
            try (exchange) {
                var request = JSON.readTree(exchange.getRequestBody());
                requests.add(request);
                var response = JSON.createObjectNode();
                var output = response.put("status", "completed").putArray("output");
                if (requests.size() == 1) {
                    output.addObject().put("type", "reasoning").put("encrypted_content", "fixture-opaque");
                    output.addObject().put("type", "function_call").put("name", TOOL).put("call_id", "lookup")
                            .put("arguments", "{\"skill_name\":\"guide\"}");
                } else {
                    output.addObject().put("type", "message").putArray("content").addObject()
                            .put("type", "output_text").put("text", "completed");
                }
                var bytes = JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        stub.start();
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        try (var connection = openLocalDatabase(); var registry = registry(kind, origin)) {
            var model = JSON.createObjectNode().put("protocol", "openai-responses").put("modelName", "execution")
                    .put("baseUrl", origin + "/v1").put("credentialRef", "platform-version");
            var roles = JSON.createObjectNode().put("version", 1).put("mode", "react")
                    .put("collaboration", "single").put("decisionType", "llm").put("entryMemberKey", "lead")
                    .put("decisionModel", pin(origin, "decision")).put("orchestrationModel", pin(origin, "unused"))
                    .put("timeoutMs", 90000).put("steps", 4);
            var spec = new RuntimeAgentSpec("agent", "tenant", "space", "guide", "Guide",
                    broker.registerWithCredential(JSON.writeValueAsBytes(model), modelKey), "Examine the guide.", 4,
                    "", List.of(new RuntimeAgentSpec.SkillSpec("g", "guide", "7")), List.of(),
                    Map.of("skills/guide/SKILL.md", GUIDE, TeamBinding.FILE, roles.toString()), null);
            registry.registerAgent("tenant", "space", spec, kind.id(), OWNER);
            var chat = registry.createChat("tenant", "space", spec.id(), "guide", kind.id(), OWNER);
            turn(registry, chat, "read the guide", "completed");
            assertEquals(List.of("execution", "execution"),
                    requests.stream().map(r -> r.path("model").asText()).toList());
            String continuation = requests.get(1).path("input").toString();
            assertTrue(continuation.contains("fixture-opaque") && continuation.contains(GUIDE));
            assertFalse(registry.eventStore().sessionTranscript(chat.sessionId(), 0).stream()
                    .anyMatch(e -> e.payload().toString().contains("fixture-opaque")));
        } finally {
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }

    @ParameterizedTest
    @EnumSource(RuntimeKind.class)
    void rebindKeepsTextButReplacesModelSystemAndToolGrantsAcrossWarmAndColdEngines(RuntimeKind kind)
            throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(mysqlFile == null && redisFile == null);
        var target = switch (kind) {
            case AGENTSCOPE -> RuntimeKind.PI;
            case PI -> RuntimeKind.GOOGLE_ADK;
            case GOOGLE_ADK -> RuntimeKind.AGENTSCOPE;
        };
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                requests.add(JSON.readTree(exchange.getRequestBody()));
                var response = JSON.createObjectNode();
                response.putArray("choices").addObject().put("finish_reason", "stop")
                        .putObject("message").put("role", "assistant").put("content", "result-" + requests.size());
                var bytes = JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        stub.start();
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        try (var connection = openLocalDatabase()) {
            var roles = JSON.createObjectNode().put("version", 1).put("mode", "react")
                    .put("collaboration", "single").put("decisionType", "llm").put("entryMemberKey", "lead")
                    .put("decisionModel", pin(origin, "decision")).put("orchestrationModel", pin(origin, "unused"))
                    .put("timeoutMs", 90000).put("steps", 4);
            var files = Map.of(TeamBinding.FILE, roles.toString());
            var initial = new RuntimeAgentSpec("v1", "tenant", "space", "guide", "Guide",
                    pin(origin, "legacy"), "legacy-command", 4, "",
                    List.of(new RuntimeAgentSpec.SkillSpec("g", "guide", "7")), List.of(),
                    Map.of("skills/guide/SKILL.md", GUIDE), null);
            var second = new RuntimeAgentSpec("v2", "tenant", "space", "guide", "Renamed",
                    pin(origin, "updated"), "updated-command", 4, "", List.of(), List.of(), files, null);
            var third = new RuntimeAgentSpec("v3", "tenant", "space", "guide", "Migrated",
                    pin(origin, "migrated"), "migrated-command", 4, "", List.of(), List.of(), files, null);
            RuntimeChatSession migrated;
            String firstVersion = UUID.randomUUID().toString(), thirdVersion = UUID.randomUUID().toString();
            String control = UUID.randomUUID().toString();
            var access = RuntimeAccess.load(HOST, Map.of("STUDIO_AGENT_RUNTIME_TOKEN", control,
                    "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", UUID.randomUUID().toString()));
            try (var registry = registry(kind, origin, target); var stale = registry(kind, origin);
                    var gateway = new MultiRuntimeHttpServer(HOST, 0, registry, access)) {
                gateway.start();
                registry.registerAgent("tenant", "space", initial, kind.id(), OWNER);
                var original = registry.createChat("tenant", "space", initial.id(), "Guide", kind.id(), OWNER);
                var client = HttpClient.newHttpClient();
                var post = HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + gateway.port()
                                + "/internal/isolated/api/v1/chats/" + original.chatId() + "/turns?tenant=tenant&namespace=space"))
                        .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + control)
                        .header("X-Studio-Owner", OWNER).header("Content-Type", "application/json");
                var turn = JSON.createObjectNode().put("message", "my-first-turn").put("applicationVersionId", firstVersion);
                submitVersion(client, post, turn, 400);
                turn.put("expectedAgentId", initial.id());
                submitVersion(client, post, turn.deepCopy().putNull("applicationVersionId"), 400);
                submitVersion(client, post, turn.deepCopy().put("applicationVersionId", "a-b-c-d-e"), 400);
                submitVersion(client, post, turn.deepCopy().put("applicationVersionId", "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE"), 400);
                assertTrue(registry.eventStore().list(original.sessionId(), 0, 10).isEmpty());
                awaitTurn(registry, original, submitVersion(client, post, turn, 202), "result-1");
                assertTrue(requests.get(0).path("tools").toString().contains(TOOL));
                resolve(stale, original, initial);
                registry.registerAgent("tenant", "space", second, kind.id(), OWNER);
                var changed = registry.rebind(original.chatId(), OWNER, initial.id(), second.id());
                assertEquals(original.sessionId(), changed.sessionId());
                assertEquals(original.chatId(), changed.chatId());
                assertEquals(1, requests.size(), "rebind cannot call models");
                var rejected = assertThrows(IsolatedRuntimeEngine.Unavailable.class, () -> stale.engine(kind)
                        .submitTurn(original, initial, "stale", stale.eventStore()));
                assertEquals("RUNTIME_BINDING_MISMATCH", rejected.getMessage());
                resolve(stale, changed, second);
                turn(registry, changed, "my-second-turn", "result-2");
                assertEquals("updated", requests.get(1).path("model").asText());
                assertTrue(requests.get(1).path("tools").isEmpty());
                String messages = requests.get(1).path("messages").toString();
                assertTrue(messages.contains("my-first-turn") && messages.contains("result-1")
                        && messages.contains("updated-command") && !messages.contains("legacy-command"));
                registry.registerAgent("tenant", "space", third, target.id(), OWNER);
                migrated = registry.rebind(changed.chatId(), OWNER, second.id(), third.id());
                assertEquals(original.sessionId(), migrated.sessionId());
                assertEquals(original.chatId(), migrated.chatId());
                assertEquals(target, migrated.runtimeKind());
                assertEquals(2, requests.size());
                submitVersion(client, post, turn, 409);
                turn.put("expectedAgentId", third.id()).put("applicationVersionId", thirdVersion)
                        .put("message", "my-third-turn");
                awaitTurn(registry, migrated, submitVersion(client, post, turn, 202), "result-3");
            }
            try (var fresh = registry(target, origin)) {
                turn(fresh, resolve(fresh, migrated, third), "my-fourth-turn", "result-4");
                var events = fresh.eventStore().sessionTranscript(migrated.sessionId(), 0);
                var starts = events.stream().filter(e -> "session.run_started".equals(e.type())).toList();
                assertEquals(List.of(firstVersion, "", thirdVersion, ""), starts.stream()
                        .map(e -> e.payload().path("application_version_id").asText("")).toList());
                assertEquals(List.of(kind.id(), kind.id(), target.id(), target.id()), starts.stream()
                        .map(e -> e.payload().path("runtime").asText()).toList());
                assertFalse(events.stream().anyMatch(e -> !"session.run_started".equals(e.type())
                        && e.payload().has("application_version_id")));
            }
            assertEquals(4, requests.size());
            assertFalse(requests.stream().anyMatch(r -> r.toString().contains(firstVersion)
                    || r.toString().contains(thirdVersion)));
            for (int i : List.of(2, 3)) {
                assertEquals("migrated", requests.get(i).path("model").asText());
                assertTrue(requests.get(i).path("tools").isEmpty());
                var messages = requests.get(i).path("messages").toString();
                for (String expected : List.of("my-first-turn", "result-1", "my-second-turn", "result-2",
                        "my-third-turn", "migrated-command")) assertTrue(messages.contains(expected), expected);
                for (String stale : List.of("legacy-command", "updated-command", "stale", GUIDE))
                    assertFalse(messages.contains(stale), stale);
            }
        } finally {
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }

    @org.junit.jupiter.api.Test
    void contextHookRequiresControlBearerAndUsesOnlyTheAuthenticatedWorkspace() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(mysqlFile == null && redisFile == null);
        String control = UUID.randomUUID().toString();
        String data = UUID.randomUUID().toString();
        var access = RuntimeAccess.load(HOST, Map.of("STUDIO_AGENT_RUNTIME_TOKEN", control,
                "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", data));
        try (var c = openLocalDatabase(); var registry = registry(RuntimeKind.AGENTSCOPE, "http://127.0.0.1:18000");
                var server = new MultiRuntimeHttpServer(HOST, 0, registry, access)) {
            server.start();
            var client = HttpClient.newHttpClient();
            var uri = URI.create("http://" + HOST + ":" + server.port() + "/internal/isolated/api/v1/hooks/context-compaction");
            var update = "{\"enabled\":false,\"revision\":0}";
            hook(client, uri, null, OWNER, null, 401);
            hook(client, uri, data, OWNER, update, 401);
            hook(client, uri, control, null, null, 403);
            hook(client, uri, control, "tenant/space", update, 403);
            hook(client, URI.create(uri + "?workspace=other"), control, OWNER, null, 400);
            hook(client, uri.resolve("/api/v1/hooks/context-compaction"), control, OWNER, null, 403);
            for (String invalid : List.of("", "{}", update + "{}", "{\"enabled\":true,\"enabled\":false,\"revision\":0}",
                    "{\"enabled\":true,\"revision\":0,\"workspace\":\"other\"}", "{\"enabled\":0,\"revision\":0}",
                    "{\"enabled\":true,\"revision\":-1}", "{\"enabled\":true,\"revision\":1.2}",
                    "{\"enabled\":true,\"revision\":9007199254740992}"))
                assertEquals("HOOK_CONFIG_INVALID", hook(client, uri, control, OWNER, invalid, 400).path("error").asText());
            var initial = hook(client, uri, control, OWNER, null, 200);
            assertTrue(initial.get("enabled").booleanValue());
            assertEquals(0, initial.get("revision").longValue());
            assertTrue(initial.get("records").isEmpty());
            var saved = hook(client, uri, control, OWNER, update, 200);
            assertEquals(1, saved.get("revision").longValue());
            assertFalse(saved.get("enabled").booleanValue());
            assertEquals(saved, hook(client, uri, control, "tenant/space/bob", null, 200));
            assertEquals(initial, hook(client, uri, control, "tenant/other/bob", null, 200));
            assertEquals(initial, hook(client, uri, control, "other/space/bob", null, 200));
            assertEquals("HOOK_REVISION_CONFLICT", hook(client, uri, control, OWNER, update, 409).get("error").asText());
            try (var s = c.createStatement()) {
                s.execute("DROP TABLE runtime_compaction_record");
                s.execute("DROP TABLE runtime_compaction_policy");
            }
            assertEquals("HOOK_STORAGE_UNAVAILABLE", hook(client, uri, control, OWNER, null, 503).get("error").asText());
            assertEquals("HOOK_STORAGE_UNAVAILABLE", hook(client, uri, control, OWNER, update, 503).get("error").asText());
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    @org.junit.jupiter.api.Test
    void adkSwitchRebuildsWarmRunnerAndRetainsThePriorSummaryAndExplicitInterval() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(mysqlFile == null && redisFile == null);
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                requests.add(JSON.readTree(exchange.getRequestBody()).path("messages"));
                var body = JSON.createObjectNode();
                body.putArray("choices").addObject().put("finish_reason", "stop").putObject("message")
                        .put("role", "assistant").put("content", "reply-" + requests.size());
                byte[] bytes = JSON.writeValueAsBytes(body);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        stub.start();
        var kind = RuntimeKind.GOOGLE_ADK;
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        try (var connection = openLocalDatabase(); var registry = registry(kind, origin)) {
            var pin = JSON.createObjectNode().put("modelName", "controlled")
                    .put("baseUrl", origin + "/v1").put("credentialRef", "FIXTURE");
            var spec = new RuntimeAgentSpec("agent", "tenant", "space", "notes", "Notes",
                    broker.register(JSON.writeValueAsBytes(pin)), "Answer.", 4, "", List.of(), List.of(),
                    Map.of("studio/adkCompaction.json", "{\"compactionInterval\":1,\"overlapSize\":0}"),
                    JSON.createObjectNode().put("version", 9));
            registry.registerAgent("tenant", "space", spec, kind.id(), OWNER);
            var chat = registry.createChat("tenant", "space", spec.id(), "A", kind.id(), OWNER);
            var journal = registry.historyStore();
            journal.setCompactionHook(OWNER, false, 0);
            turn(registry, chat, "private-1", "reply-1");
            assertEquals(1, requests.size());
            assertTrue(journal.compactionHook(OWNER).get("records").isEmpty());
            journal.setCompactionHook(OWNER, true, 1);
            turn(registry, chat, "private-2", "reply-2");
            assertEquals(3, requests.size());
            var entry = journal.compactionHook(OWNER).at("/records/0");
            assertEquals("google-adk", entry.get("runtime").asText());
            assertEquals("succeeded", entry.get("status").asText());
            assertEquals(chat.sessionId(), entry.get("sessionId").asText());
            assertFalse(entry.toString().contains("private-"));
            journal.setCompactionHook(OWNER, false, 2);
            turn(registry, chat, "private-3", "reply-4");
            assertEquals(4, requests.size());
            assertTrue(requests.get(3).toString().contains("reply-3"));
            assertEquals(1, journal.compactionHook(OWNER).get("records").size());
            journal.setCompactionHook(OWNER, true, 3);
            turn(registry, chat, "private-4", "reply-5");
            assertEquals(6, requests.size());
            assertEquals(2, journal.compactionHook(OWNER).get("records").size());
        } finally {
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }

    @org.junit.jupiter.api.Test
    void adkGatewayPrewarmsWithoutModelCallsOrSyntheticHistory() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(mysqlFile == null && redisFile == null);
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        stub.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                exchange.sendResponseHeaders(403, -1);
            }
        });
        stub.start();
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        try (var connection = openLocalDatabase(); var registry = registry(RuntimeKind.GOOGLE_ADK, origin);
                var statement = connection.createStatement()) {
            assertTrue(IsolatedRuntimeEngine.ADK_WARMUP.get(10, TimeUnit.SECONDS));
            assertEquals(0, calls.get());
            for (String table : List.of("runtime_session", "runtime_run", "runtime_event", "runtime_message",
                    "runtime_checkpoint")) {
                try (var rows = statement.executeQuery("select count(*) from " + table)) {
                    assertTrue(rows.next());
                    assertEquals(0, rows.getInt(1), table);
                }
            }
        } finally {
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }

    @ParameterizedTest
    @EnumSource(RuntimeKind.class)
    void durablePreviewsReachTheGatewayWhileTheModelIsStillWaiting(RuntimeKind kind) throws Exception {
        assertDurablePreviews(kind, false);
    }

    @ParameterizedTest
    @EnumSource(RuntimeKind.class)
    void durablePreviewsWithRolesAndTools(RuntimeKind kind) throws Exception {
        assertDurablePreviews(kind, true);
    }

    private void assertDurablePreviews(RuntimeKind kind, boolean withRoles) throws Exception {
        var finish = new CountDownLatch(1);
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var request = JSON.readTree(exchange.getRequestBody());
                if (!request.path("stream").asBoolean()
                        || !"text/event-stream".equals(exchange.getRequestHeaders().getFirst("Accept"))) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                var out = exchange.getResponseBody();
                // Two short fragments followed by a pause longer than the journal batching period.
                for (String word : List.of("第一段", "第二段")) {
                    out.write(("data: {\"choices\":[{\"delta\":{\"content\":\"" + word + "\"}}]}\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(20);
                }
                if (!finish.await(10, TimeUnit.SECONDS)) return;
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        stub.start();
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        String internal = UUID.randomUUID().toString();
        var access = RuntimeAccess.load(HOST, Map.of("STUDIO_AGENT_RUNTIME_TOKEN", UUID.randomUUID().toString(),
                "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", internal));
        try (var keepAlive = mysqlFile == null ? openLocalDatabase() : null;
                var registry = registry(kind, origin);
                var gateway = new MultiRuntimeHttpServer(HOST, 0, registry, access)) {
            gateway.start();
            var pin = JSON.createObjectNode().put("modelName", "controlled")
                    .put("baseUrl", origin + "/v1").put("credentialRef", "FIXTURE");
            var roles = JSON.createObjectNode().put("version", 1).put("mode", "react")
                    .put("collaboration", "single").put("decisionType", "llm").put("entryMemberKey", "lead")
                    .put("decisionModel", pin(origin, "decision")).put("orchestrationModel", pin(origin, "unused"))
                    .put("timeoutMs", 90000).put("steps", 4);
            var spec = withRoles ? new RuntimeAgentSpec("agent", "tenant", "space", "guide", "Guide",
                    broker.register(JSON.writeValueAsBytes(pin)), "Answer.", 4,
                    "", List.of(new RuntimeAgentSpec.SkillSpec("g", "guide", "7")), List.of(),
                    Map.of("skills/guide/SKILL.md", GUIDE, TeamBinding.FILE, roles.toString()), null)
                    : new RuntimeAgentSpec("agent", "tenant", "space", "notes", "Notes",
                    broker.register(JSON.writeValueAsBytes(pin)), "Answer.", 4, "", List.of(), List.of(),
                    Map.of(), JSON.createObjectNode().put("version", 9));
            registry.registerAgent("tenant", "space", spec, kind.id(), OWNER);
            var chat = registry.createChat("tenant", "space", spec.id(), "A", kind.id(), OWNER);
            var events = registry.eventStore();
            var receipt = registry.engine(kind).submitTurn(chat, spec, "test", events);
            var queue = new java.util.concurrent.LinkedBlockingQueue<RuntimeEvent>();
            try (var subscription = events.subscribe(chat.sessionId(), 0, event -> {
                if ("agent.output.delta".equals(event.type()) || TERMINALS.contains(event.type())) queue.add(event);
            })) {
                var client = HttpClient.newHttpClient();
                long after = receipt.path("inputEventSeq").asLong();
                for (String word : List.of("第一段", "第二段")) {
                    var next = queue.poll(4, TimeUnit.SECONDS);
                    assertNotNull(next, "No preview while upstream was paused: " + word);
                    assertEquals("agent.output.delta", next.type());
                    var uri = URI.create("http://" + HOST + ":" + gateway.port()
                            + "/internal/isolated/api/sessions/" + chat.sessionId()
                            + "/events?reply_preview=true&after=" + after);
                    var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2))
                            .header("X-Builder-Internal-Token", internal)
                            .header("X-Builder-Internal-User", "namespace:tenant:space")
                            .header("X-Studio-Owner", OWNER).build();
                    var page = client.send(request, HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, page.statusCode());
                    var preview = JSON.readTree(page.body()).findValue("delta");
                    assertNotNull(preview);
                    assertEquals(word, preview.asText());
                    assertTrue(next.seq() > after);
                    after = next.seq();
                }
                finish.countDown();
                var terminal = queue.poll(5, TimeUnit.SECONDS);
                assertNotNull(terminal);
                assertEquals("session.run_finished", terminal.type());
                assertEquals("第一段第二段", terminal.payload().path("output").asText());
            } finally {
                finish.countDown();
            }
        } finally {
            finish.countDown();
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }

    @org.junit.jupiter.api.Test
    void adkReusesToolCatalogOnlyUntilAnotherGatewayCommits() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(mysqlFile == null && redisFile == null);
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1/chat/completions", this::model);
        var lists = new java.util.concurrent.atomic.AtomicInteger();
        String grant = "Bearer " + UUID.randomUUID();
        stub.createContext("/mcp/orders/1", exchange -> {
            try (exchange) {
                var request = JSON.readTree(exchange.getRequestBody());
                if (!grant.equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        || !"tools/list".equals(request.path("method").asText())) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                lists.incrementAndGet();
                var response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                response.putObject("result").putArray("tools").addObject().put("name", "lookup")
                        .putObject("inputSchema").put("type", "object");
                var bytes = JSON.writeValueAsBytes(response);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        stub.start();
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        var kind = RuntimeKind.GOOGLE_ADK;
        try (var connection = openLocalDatabase(); var local = registry(kind, origin);
                var other = registry(kind, origin)) {
            var pin = JSON.createObjectNode().put("modelName", "controlled")
                    .put("baseUrl", origin + "/v1").put("credentialRef", "FIXTURE");
            var mcp = new RuntimeAgentSpec.McpServerSpec("orders", origin + "/mcp/orders/1",
                    List.of("lookup"), Map.of("Authorization", grant), "PT5S");
            var spec = new RuntimeAgentSpec("agent", "tenant", "space", "guide", "Guide",
                    broker.register(JSON.writeValueAsBytes(pin)), "Answer using the guide.", 4, "",
                    List.of(new RuntimeAgentSpec.SkillSpec("g", "guide", "7")), List.of(mcp),
                    Map.of("skills/guide/SKILL.md", GUIDE), JSON.createObjectNode().put("version", 7));
            local.registerAgent("tenant", "space", spec, kind.id(), OWNER);
            var chat = local.createChat("tenant", "space", spec.id(), "Guide", kind.id(), OWNER);
            turn(local, chat, "first", "answer-1");
            turn(local, chat, "second", "answer-2");
            assertEquals(1, lists.get());
            assertHistory(requests.get(2), List.of("first", "second"));
            turn(other, resolve(other, chat, spec), "third", "answer-3");
            assertEquals(2, lists.get());
            turn(local, chat, "fourth", "answer-4");
            assertEquals(3, lists.get());
            assertHistory(requests.get(4), List.of("first", "second", "third", "fourth"));
            var fresh = local.createChat("tenant", "space", spec.id(), "Fresh", kind.id(), OWNER);
            turn(local, fresh, "fresh", "answer-5");
            assertEquals(4, lists.get());
            assertFalse(requests.get(5).toString().contains("answer-4"));
        } finally {
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }

    @org.junit.jupiter.api.Test
    void adkUsesItsOwnSummaryAfterRestartAndDoesNotSeedANewConversation() throws Exception {
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                if (!("Bearer " + modelKey).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                requests.add(JSON.readTree(exchange.getRequestBody()).path("messages"));
                String value = switch (requests.size()) {
                    case 1 -> "first-reply";
                    case 2 -> "second-reply";
                    case 3 -> "sdk-brief";
                    case 4 -> "third-reply";
                    default -> "new-session";
                };
                var body = JSON.createObjectNode();
                body.putArray("choices").addObject().put("finish_reason", "stop")
                        .putObject("message").put("role", "assistant").put("content", value);
                byte[] bytes = JSON.writeValueAsBytes(body);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        stub.start();
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        var kind = RuntimeKind.GOOGLE_ADK;
        try (var keepAlive = mysqlFile == null ? openLocalDatabase() : null) {
            var pin = JSON.createObjectNode().put("modelName", "controlled")
                    .put("baseUrl", origin + "/v1").put("credentialRef", "FIXTURE");
            var spec = new RuntimeAgentSpec("agent", "tenant", "space", "notes", "Notes",
                    broker.register(JSON.writeValueAsBytes(pin)), "Answer.", 4, "", List.of(), List.of(),
                    Map.of("studio/adkCompaction.json", "{\"compactionInterval\":2,\"overlapSize\":0}"),
                    JSON.createObjectNode().put("version", 9));
            RuntimeChatSession chat;
            try (var registry = registry(kind, origin)) {
                registry.registerAgent("tenant", "space", spec, kind.id(), OWNER);
                chat = registry.createChat("tenant", "space", spec.id(), "A", kind.id(), OWNER);
                turn(registry, chat, "first-private", "first-reply");
                turn(registry, chat, "second-private", "second-reply");
                assertEquals(3, requests.size());
                assertTrue(requests.get(2).toString().contains("first-private"));
            }
            try (var reopened = registry(kind, origin)) {
                var resumed = resolve(reopened, chat, spec);
                turn(reopened, resumed, "third-private", "third-reply");
                assertTrue(requests.get(3).toString().contains("sdk-brief"));
                assertFalse(requests.get(3).toString().contains("first-private"));
                var history = reopened.historyStore().messages(chat.sessionId(), OWNER, 0, 20);
                assertEquals(6, history.size());
                assertEquals("first-private", history.get(5).payload().get("text").asText());
                reopened.registerAgent("tenant", "space", spec, kind.id(), OWNER);
                var fresh = reopened.createChat("tenant", "space", spec.id(), "B", kind.id(), OWNER);
                turn(reopened, fresh, "start-again", "new-session");
                assertEquals(5, requests.size());
                var input = requests.get(4).toString();
                assertTrue(input.contains("start-again"));
                assertFalse(input.contains("private") || input.contains("sdk-brief"));
            }
        } finally {
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }

    @ParameterizedTest
    @EnumSource(RuntimeKind.class)
    void resumesPinnedConversationAfterIdleEvictionAndGatewayRestart(RuntimeKind kind) throws Exception {
        boolean local = mysqlFile == null && redisFile == null;
        if (!local && (mysqlFile == null || mysqlFile.isBlank() || redisFile == null || redisFile.isBlank())) {
            throw new IllegalArgumentException("Both test gateway storage files are required");
        }
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1/chat/completions", this::model);
        stub.start();
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        // Keep the private H2 instance alive across the restart. Never run DDL externally.
        try (var keepAlive = local ? openLocalDatabase() : null) {
            var pin = JSON.createObjectNode().put("modelName", "controlled")
                    .put("baseUrl", origin + "/v1").put("credentialRef", "FIXTURE");
            var modelId = broker.register(JSON.writeValueAsBytes(pin));
            var spec = new RuntimeAgentSpec("agent", "tenant", "space", "guide", "Guide", modelId,
                    "Answer using the guide.", 4, "", List.of(new RuntimeAgentSpec.SkillSpec("g", "guide", "7")),
                    List.of(), Map.of("skills/guide/SKILL.md", GUIDE), JSON.createObjectNode().put("version", 7));
            RuntimeChatSession chat;
            List<RuntimeEvent> beforeRestart;
            try (var registry = registry(kind, origin)) {
                registry.registerAgent("tenant", "space", spec, kind.id(), OWNER);
                chat = registry.createChat("tenant", "space", spec.id(), "Guide", kind.id(), OWNER);
                if (kind == RuntimeKind.PI && System.getenv("STUDIO_TEST_PI_SDK_DIR") != null) {
                    assertEquals(RuntimeKind.NATIVE_PI, chat.engineId());
                    assertEquals(chat.engineId(), registry.runtimesPayload().at("/runtimes/1/engineId").asText());
                }
                turn(registry, chat, "first", "answer-1");
                registry.expireIdle(System.nanoTime() + TimeUnit.MINUTES.toNanos(31));
                assertNull(registry.sessionByChatId(chat.chatId()));
                assertNull(registry.sessionBySessionId(chat.sessionId()));
                assertFalse(((IsolatedRuntimeEngine) registry.engine(kind)).owns(chat, OWNER));
                var resumed = resolve(registry, chat, spec);
                turn(registry, resumed, "second", "answer-2");
                beforeRestart = registry.eventStore().sessionTranscript(chat.sessionId(), 0);
            }
            try (var reopened = registry(kind, origin)) {
                assertNull(reopened.findAgentSpec("tenant", "space", spec.id()));
                var resumed = resolve(reopened, chat, spec);
                assertEquals(beforeRestart, reopened.eventStore().sessionTranscript(chat.sessionId(), 0));
                turn(reopened, resumed, "third", "answer-3");
                var all = reopened.eventStore().list(chat.sessionId(), 0, 100);
                for (int i = 0; i < all.size(); i++) assertEquals(i + 1, all.get(i).seq());
                assertEquals(3, all.stream().filter(e -> "session.run_finished".equals(e.type())).count());
                assertEquals(1, all.stream().filter(e -> "tool.call".equals(e.type())).count());
                assertEquals(1, all.stream().filter(e -> "tool.result".equals(e.type())).count());
                assertHttpHistory(reopened, chat);
            }
            assertEquals(4, requests.size());
            assertHistory(requests.get(2), List.of("first", "second"));
            assertHistory(requests.get(3), List.of("first", "second", "third"));
        } finally {
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }
}
