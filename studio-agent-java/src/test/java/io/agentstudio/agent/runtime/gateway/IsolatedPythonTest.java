package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static io.agentstudio.agent.runtime.gateway.TurnPythonTest.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.model.PinBrokerFixture;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Real HTTP gateway. Local fixtures impersonate the model, script service and session worker. */
class IsolatedPythonTest {
    private String programName = TurnPython.NAME;

    @ParameterizedTest
    @CsvSource({"AGENTSCOPE,shell", "PI,node", "GOOGLE_ADK,java"})
    void publishedLanguagesUseTheSameScopedDecision(RuntimeKind kind, String language) throws Exception {
        programName = "studio_" + language;
        scopesToolToOneTurnAndChecksConsent(kind, "confirm", 0, "approve", true);
        assertEquals(language, received.path("language").asText());
    }
    private static final String LOCAL = "127.0.0.1";
    private static final String PREFIX = "/internal/isolated";
    private static final String OUTPUT = "private synthetic analysis result";
    @RegisterExtension final PinBrokerFixture pins = new PinBrokerFixture();
    private final String control = uuid(), data = uuid(), script = uuid(), node = uuid();
    private final String id = uuid();
    private final HttpClient client = HttpClient.newHttpClient();
    private final AtomicInteger attempts = new AtomicInteger();
    private final List<Boolean> offered = new CopyOnWriteArrayList<>();
    private final List<String> errors = new CopyOnWriteArrayList<>();
    private volatile JsonNode received;
    private int scripts = 1, modelBudget = 4;
    private boolean failFirst;
    private final List<JsonNode> steps = new CopyOnWriteArrayList<>();
    private final List<String> prompts = new CopyOnWriteArrayList<>();
    private volatile boolean loseResponse, atCapacity;
    private volatile boolean useTool = true;
    private HttpServer upstream;
    private MultiRuntimeHttpServer gateway;
    private RuntimeChatSession chat;
    private RuntimeRegistry registry;

    private void start(RuntimeKind kind) throws Exception {
        start(kind, false);
    }

    private void start(RuntimeKind kind, boolean execution) throws Exception {
        upstream = HttpServer.create(new InetSocketAddress(LOCAL, 0), 0);
        upstream.createContext("/", this::serve);
        upstream.start();
        String base = "http://" + LOCAL + ":" + upstream.getAddress().getPort();
        String endpoint = base + "/v1";
        var env = new HashMap<>(Map.of("STUDIO_SESSION_SANDBOX_TOKEN", node, "STUDIO_SESSION_SANDBOX_URL", base,
                "STUDIO_AGENT_RUNTIME_TOKEN", control, "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", data,
                "STUDIO_PLATFORM_RESOURCE_URL", base, "STUDIO_PLATFORM_RESOURCE_TOKEN", uuid(),
                "STUDIO_SKILL_SANDBOX_ENABLED", "true", "STUDIO_SKILL_EXECUTION_TOKEN", script,
                "STUDIO_MODEL_UPSTREAM_FIXTURE", uuid(), "STUDIO_MODEL_APPROVED_FIXTURE_ENDPOINT", endpoint));
        if (execution) env.keySet().removeIf(key -> key.startsWith("STUDIO_SESSION_SANDBOX_"));
        else env.put("STUDIO_SESSION_SANDBOX_MODE", "required");
        var pin = JSON.createObjectNode().put("modelName", "controlled").put("baseUrl", endpoint)
                .put("credentialRef", "FIXTURE");
        var spec = spec("regular", pins.register(JSON.writeValueAsBytes(pin)), List.of(), modelBudget);
        var transport = new SessionNode(env, LOCAL);
        var resolver = new PinnedModelResolver(Set.of(endpoint), pins.environment(env::get));
        var perms = new SessionPermissions(resolver, new StudioMcpToolClient(base), Set.of(endpoint), transport);
        var engine = new IsolatedRuntimeEngine(kind, transport, perms);
        registry = new RuntimeRegistry(kind, Set.of(kind), List.of(engine));
        registry.registerAgent("tenant", "space", spec, kind.id(), OWNER);
        chat = registry.createChat("tenant", "space", spec.id(), "title", kind.id(), OWNER);
        gateway = new MultiRuntimeHttpServer(LOCAL, 0, registry, RuntimeAccess.load(LOCAL, env));
        gateway.start();
        var catalog = client.send(HttpRequest.newBuilder(uri("/api/v1/runtimes")).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertTrue(JSON.readTree(catalog.body()).path("pythonAnalysis").asBoolean());
    }

    @ParameterizedTest
    @CsvSource({"AGENTSCOPE", "PI", "GOOGLE_ADK"})
    void socketSubmitsOnceThenResumesBySequence(RuntimeKind kind) throws Exception {
        useTool = false;
        start(kind);
        var uri = URI.create("ws://" + LOCAL + ":" + gateway.eventPort() + PREFIX + "/api/turns/ws");
        var denied = client.newWebSocketBuilder().buildAsync(uri, new SocketFrames());
        assertThrows(ExecutionException.class, () -> denied.get(5, TimeUnit.SECONDS));
        var frames = new SocketFrames();
        var socket = client.newWebSocketBuilder().header("X-Studio-Owner", OWNER)
                .header("Authorization", "Bearer " + control)
                .header("X-Builder-Internal-Token", data)
                .header("X-Builder-Internal-User", "namespace:tenant:space")
                .buildAsync(uri, frames).get(5, TimeUnit.SECONDS);
        var command = JSON.createObjectNode().put("op","submit").put("chatId", chat.chatId());
        command.putObject("turn").put("message","test");
        socket.sendText(command.toString(), true).get(5, TimeUnit.SECONDS);
        var ack = frames.next();
        assertTrue(ack.path("accepted").asBoolean());
        long cursor = ack.get("inputEventSeq").asLong();
        var first = frames.next();
        assertEquals(cursor, first.get("seq").asLong());
        assertEquals("user.message", first.path("type").asText());
        socket.abort();
        var replay = new SocketFrames();
        var resumed = client.newWebSocketBuilder().header("X-Studio-Owner", OWNER)
                .header("X-Builder-Internal-Token", data)
                .header("X-Builder-Internal-User", "namespace:tenant:space")
                .buildAsync(uri, replay).get(5, TimeUnit.SECONDS);
        resumed.sendText(JSON.createObjectNode().put("op","subscribe").put("sessionId",chat.sessionId())
                .put("after", Long.toString(cursor)).toString(), true).join();
        boolean started = false;
        for (;;) {
            var item = replay.next();
            assertEquals(++cursor, item.path("seq").asLong());
            String type = item.path("type").asText();
            assertNotEquals("user.message",type);
            if ("session.run_started".equals(type)) {
                assertFalse(started);
                assertEquals(ack.get("runId"), item.at("/payload/run_id"));
                started = true;
            }
            assertNotEquals("session.error", type, item.at("/payload/error/code").asText()+" calls="+offered.size());
            if ("session.status_idle".equals(type)) break;
        }
        assertTrue(started);
        assertEquals(1, offered.size());
        resumed.abort();
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void socketRejectsInvalidSchemaOrUnsupportedDebugBeforeAdmission(boolean debug) throws Exception {
        start(RuntimeKind.AGENTSCOPE);
        var uri = URI.create("ws://" + LOCAL + ":" + gateway.eventPort() + PREFIX + "/api/turns/ws");
        var frames = new SocketFrames();
        var socket = client.newWebSocketBuilder().header("X-Studio-Owner", OWNER)
                .header("Authorization", "Bearer " + control)
                .header("X-Builder-Internal-Token", data)
                .header("X-Builder-Internal-User", "namespace:tenant:space")
                .buildAsync(uri, frames).get(5, TimeUnit.SECONDS);
        try {
            var command = JSON.createObjectNode().put("op", "submit").put("chatId", chat.chatId());
            var turn = command.putObject("turn");
            if (debug) turn.put("message", "test").put("expectedAgentId", chat.agentId()).put("debugCapture", true);
            else turn.put("message", false);
            socket.sendText(command.toString(), true).get(5, TimeUnit.SECONDS);
            assertEquals(JSON.createObjectNode().put("accepted", false).put("code", "INVALID_GATEWAY_TURN"),
                    frames.next());
            assertTrue(offered.isEmpty());
        } finally {
            socket.abort();
        }
    }

    private static final class SocketFrames implements java.net.http.WebSocket.Listener {
        private final BlockingQueue<String> payloads = new LinkedBlockingQueue<>();
        private final StringBuilder frame = new StringBuilder();
        @Override public CompletionStage<?> onText(java.net.http.WebSocket ws, CharSequence data, boolean last) {
            frame.append(data);
            if (last) { payloads.add(frame.toString()); frame.setLength(0); }
            ws.request(1);
            return null;
        }
        JsonNode next() throws Exception {
            var text = payloads.poll(10, TimeUnit.SECONDS);
            assertNotNull(text, "WebSocket frame missing");
            return JSON.readTree(text);
        }
    }

    @AfterEach void stop() {
        if (gateway != null) gateway.close();
        if (upstream != null) upstream.stop(0);
        assertEquals(List.of(), errors);
    }

    private URI uri(String path) {
        return URI.create("http://" + LOCAL + ":" + gateway.port() + path);
    }

    private JsonNode post(String owner, boolean decision, JsonNode body, int expected) throws Exception {
        var path = decision ? "/api/sessions/" + chat.sessionId() + "/events"
                : "/api/v1/chats/" + chat.chatId() + "/turns?tenant=tenant&namespace=space";
        var req = HttpRequest.newBuilder(uri(PREFIX + path)).timeout(Duration.ofSeconds(10))
                .header("X-Studio-Owner", owner).POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        if (decision) req.header("X-Builder-Internal-Token", data)
                .header("X-Builder-Internal-User", "namespace:tenant:space");
        else req.header("Authorization", "Bearer " + control);
        var result = client.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(expected, result.statusCode());
        return JSON.readTree(result.body());
    }

    private JsonNode sendDecision(String owner, JsonNode payload, int status) throws Exception {
        var body = JSON.createObjectNode();
        body.putArray("events").addObject().put("type", "user.tool_confirmation").set("payload", payload);
        return post(owner, true, body, status);
    }

    private String previewPath(String approval) {
        return PREFIX + "/api/sessions/" + chat.runtimeSessionId() + "/python-approvals/" + approval + "?runId=" + id;
    }

    private HttpRequest.Builder previewRequest(String path) {
        return HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(5)).GET()
                .header("X-Studio-Owner", OWNER)
                .header("X-Builder-Internal-Token", data)
                .header("X-Builder-Internal-User", "namespace:tenant:space");
    }

    private JsonNode preview(HttpRequest.Builder builder, int expected) throws Exception {
        var result = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(expected, result.statusCode());
        assertEquals("no-store", result.headers().firstValue("Cache-Control").orElseThrow());
        var body = JSON.readTree(result.body());
        if (expected != 200) {
            assertFalse(body.has("code"));
            assertFalse(body.toString().contains("脚本样例"));
        }
        return body;
    }

    private RuntimeEvent await(String run, String type) throws Exception {
        return await(run, type, 0);
    }

    private RuntimeEvent await(String run, String type, int skip) throws Exception {
        var seen = new AtomicInteger();
        var ready = new CompletableFuture<RuntimeEvent>();
        try (var sub = registry.eventStore().subscribe(chat.sessionId(), 0, e -> {
            if (run.equals(e.runId()) && (type.equals(e.type()) && seen.getAndIncrement() >= skip || e.type().equals("session.run_failed")))
                ready.complete(e);
        })) {
            var event = ready.get(12, TimeUnit.SECONDS);
            assertEquals(type, event.type());
            return event;
        }
    }

    @ParameterizedTest
    @CsvSource({"AGENTSCOPE,confirm,1,approve,false", "PI,auto,0,reject,false", "GOOGLE_ADK,auto,1,automatic,false",
            "PI,full,-1,automatic,false", "AGENTSCOPE,auto,-1,cancel,false",
            "AGENTSCOPE,confirm,1,approve,true", "PI,auto,0,reject,true", "GOOGLE_ADK,auto,1,automatic,true",
            "PI,full,-1,automatic,true", "AGENTSCOPE,auto,-1,cancel,true", "GOOGLE_ADK,confirm,-1,cancel,true"})
    void scopesToolToOneTurnAndChecksConsent(RuntimeKind kind, String mode, int files, String action, boolean execution)
            throws Exception {
        start(kind, execution);
        assertTrue(chat.sessionId().startsWith(execution ? "exec_" : "sbx_"));
        ObjectNode request = JSON.createObjectNode().put("message", "analyze");
        var allowed = grant(id, mode);
        if (!programName.equals(TurnPython.NAME)) allowed.putArray("languages").add(programName.substring(7));
        request.set("scriptContext", allowed);
        if (files >= 0) {
            var attachments = request.putObject("fileContext").put("runId", id).putArray("attachments");
            if (files > 0) attachments.addObject().put("id", uuid()).put("name", "input.csv")
                    .put("size", 10).put("sha256", "a".repeat(64));
        }
        assertEquals(id, post(OWNER, false, request, 202).get("runId").asText());
        String approval = null;
        if (!"automatic".equals(action)) {
            var ticket = await(id, "session.requires_action").payload();
            assertEquals(0, attempts.get());
            assertEquals(programName, ticket.path("toolName").asText());
            assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((programName.equals(TurnPython.NAME) ? CODE : programName + "\0" + CODE).getBytes(StandardCharsets.UTF_8))), ticket.path("inputSha256").asText());
            assertEquals(180000, ticket.get("expiresAt").asLong() - ticket.get("requestedAt").asLong());
            approval = ticket.get("approvalId").textValue();
            var path = previewPath(approval);
            assertEquals(JSON.createObjectNode().put("code", CODE).put("approvalId", approval).put("runId", id)
                    .put("inputSha256", ticket.get("inputSha256").textValue()), preview(previewRequest(path), 200));
            var answer = decision(ticket, !"reject".equals(action));
            sendDecision(OWNER, answer.deepCopy().put("run_id", uuid()), 409);
            sendDecision(OWNER, answer.deepCopy().put("tool_use_id", "another"), 409);
            sendDecision(OWNER, answer.deepCopy().put("approvalId", uuid()), 409);
            sendDecision(OWNER, answer.deepCopy().put("allow", "true"), 400);
            sendDecision(OWNER, answer.deepCopy().put("mode", "full"), 400);
            sendDecision(OWNER.substring(0, 74) + uuid(), answer, 404);
            if ("cancel".equals(action)) {
                var stop = JSON.createObjectNode();
                stop.putArray("events").addObject().put("type", "user.interrupt").putObject("payload").put("run_id", id);
                assertTrue(post(OWNER, true, stop, 200).get("accepted").asBoolean());
                preview(previewRequest(path), 404);
                sendDecision(OWNER, answer, 409);
                await(id, "session.run_cancelled");
                assertEquals(0, attempts.get());
                return;
            }
            var receipt = sendDecision(OWNER, answer, 200);
            preview(previewRequest(path), 404);
            assertEquals(1, receipt.size());
            assertEquals("user.tool_confirmation", receipt.at("/0/type").asText());
            assertEquals("personal_chat", receipt.at("/0/payload/source").asText());
            assertEquals(approval, receipt.at("/0/payload/approvalId").asText());
            assertEquals(answer.get("allow"), receipt.at("/0/payload/allow"));
            sendDecision(OWNER, answer, 409);
        }
        await(id, "session.run_finished");
        assertEquals(List.of(true, false), offered);
        assertEquals("reject".equals(action), await(id, "tool.result").payload().path("isError").asBoolean());
        if ("reject".equals(action)) assertEquals(0, attempts.get());
        else {
            assertEquals(1, attempts.get());
            assertEquals(CODE, received.get("code").textValue());
            assertEquals(approval, received.path("approvalId").textValue());
            assertEquals(chat.sessionId(), received.get("officialRuntimeSessionId").textValue());
            assertEquals(OWNER, String.join("/", received.get("tenantId").asText(),
                    received.get("workspaceId").asText(), received.get("userId").asText()));
            for (String field : List.of("runId", "grantId", "operationId"))
                assertEquals(id, received.get(field).asText());
            assertEquals("req-1", received.get("requestKey").textValue());
        }
        for (var event : registry.eventStore().sessionTranscript(chat.sessionId(), 0)) {
            var value = event.payload().toString();
            assertFalse(value.contains("脚本样例") || value.contains(OUTPUT));
        }
        post(OWNER, false, request, 400);
        useTool = false;
        var next = post(OWNER, false, JSON.createObjectNode().put("message", "no script"), 202);
        await(next.get("runId").asText(), "session.run_finished");
        assertEquals(List.of(true, false, false), offered);
    }

    @Test void sourcePreviewRequiresInternalTokenNamespaceOwnerAndExactPendingTurn() throws Exception {
        start(RuntimeKind.GOOGLE_ADK);
        ObjectNode request = JSON.createObjectNode().put("message", "analyze");
        request.set("scriptContext", grant(id, "confirm"));
        post(OWNER, false, request, 202);
        var ticket = await(id, "session.requires_action").payload();
        String path = previewPath(ticket.get("approvalId").textValue());
        int before = registry.eventStore().sessionTranscript(chat.sessionId(), 0).size();
        preview(HttpRequest.newBuilder(uri(path)), 401);
        preview(HttpRequest.newBuilder(uri(path)).header("X-Studio-Owner", OWNER)
                .header("Authorization", "Bearer " + control), 401);
        preview(previewRequest(path).setHeader("X-Builder-Internal-Token", uuid()), 401);
        preview(previewRequest(path).header("Origin", "https://example.invalid"), 401);
        preview(previewRequest(path).setHeader("X-Builder-Internal-User", "namespace:tenant:other"), 404);
        preview(previewRequest(path).setHeader("X-Studio-Owner", OWNER.substring(0, 74) + uuid()), 404);
        preview(previewRequest(path.replace(chat.runtimeSessionId(), SESSION)), 404);
        preview(previewRequest(path.replace(id, uuid())), 404);
        preview(previewRequest(previewPath(uuid())), 404);
        preview(previewRequest(path.substring(0, path.indexOf('?'))), 404);
        preview(previewRequest(path + "&runId=" + id), 400);
        preview(previewRequest(path).POST(HttpRequest.BodyPublishers.noBody()), 404);
        for (int i = 0; i < 2; i++)
            assertEquals(CODE, preview(previewRequest(path), 200).get("code").textValue());
        assertEquals(before, registry.eventStore().sessionTranscript(chat.sessionId(), 0).size());
        assertEquals(0, attempts.get());
        sendDecision(OWNER, decision(ticket, false), 200);
        await(id, "session.run_finished");
        preview(previewRequest(path), 404);
    }

    @Test void authorizationAloneDoesNotTriggerAProgram() throws Exception {
        start(RuntimeKind.AGENTSCOPE);
        useTool = false;
        ObjectNode request = JSON.createObjectNode().put("message", "simple greeting");
        request.set("scriptContext", grant(id, "full"));
        post(OWNER, false, request, 202);
        await(id, "session.run_finished");
        assertEquals(List.of(true), offered);
        assertEquals(0, attempts.get());
    }

    @Test void unsolicitedScriptWithoutAPerTurnGrantCannotLeaveGateway() throws Exception {
        start(RuntimeKind.PI);
        var next = post(OWNER, false, JSON.createObjectNode().put("message", "simple greeting"), 202);
        await(next.get("runId").asText(), "session.run_failed");
        assertEquals(List.of(false), offered);
        assertEquals(0, attempts.get());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void unknownResultIsNeverReplayed(boolean execution) throws Exception {
        start(RuntimeKind.GOOGLE_ADK, execution);
        loseResponse = true;
        ObjectNode request = JSON.createObjectNode().put("message", "analyze");
        request.set("scriptContext", grant(id, "full"));
        post(OWNER, false, request, 202);
        await(id, "session.run_failed");
        assertEquals(1, attempts.get());
        assertEquals(List.of(true), offered);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void confirmedBusyIsNotAnUnknownWriteAndDoesNotReplay(boolean execution) throws Exception {
        start(RuntimeKind.GOOGLE_ADK, execution);
        atCapacity = true;
        var request = JSON.createObjectNode().put("message", "analyze");
        request.set("scriptContext", grant(id, "full"));
        post(OWNER, false, request, 202);
        await(id, "session.run_finished");
        assertTrue(await(id, "tool.result").payload().path("isError").asBoolean());
        assertEquals(1, attempts.get());
        assertEquals(List.of(true, false), offered);
    }

    @ParameterizedTest
    @CsvSource({"AGENTSCOPE,true", "PI,true", "GOOGLE_ADK,true", "AGENTSCOPE,false", "PI,false", "GOOGLE_ADK,false"})
    void sequentialCallsHaveFreshApprovalsAndErrorsReachTheNextStep(RuntimeKind kind, boolean execution) throws Exception {
        scripts = 2;
        failFirst = true;
        start(kind, execution);
        var request = JSON.createObjectNode().put("message","analyze");
        request.set("scriptContext", grant(id,"confirm").put("stepLimit",6).put("workspace",true));
        request.putObject("fileContext").put("runId",id).putArray("attachments").addObject()
                .put("id",uuid()).put("name","input.csv").put("size",10).put("sha256","a".repeat(64));
        assertEquals(id, post(OWNER,false,request,202).get("runId").asText());
        var a = await(id, "session.requires_action").payload();
        sendDecision(OWNER, decision(a,true),200);
        var b = await(id, "session.requires_action",1).payload();
        assertNotEquals(a.get("approvalId"), b.get("approvalId"));
        assertTrue(await(id,"tool.result").payload().path("isError").asBoolean());
        sendDecision(OWNER, decision(a,true),409);
        assertEquals(1,attempts.get());
        sendDecision(OWNER, decision(b,true),200);
        await(id, "session.run_finished");
        assertEquals(List.of(true,true,true), offered);
        assertEquals(2, attempts.get());
        assertEquals(1,steps.get(0).get("step").asInt());
        assertEquals(2,steps.get(1).get("step").asInt());
        assertNotEquals(steps.get(0).get("operationId"),steps.get(1).get("operationId"));
        assertEquals(a.get("approvalId"),steps.get(0).get("approvalId"));
        assertEquals(b.get("approvalId"),steps.get(1).get("approvalId"));
        assertTrue(prompts.get(0).contains("STUDIO_INPUT_0"));
        assertTrue(prompts.get(0).contains("STUDIO_HISTORY_DIR"));
        assertFalse(prompts.get(0).contains("a".repeat(64)));
        if (execution) assertTrue(prompts.get(1).contains("FILE_NOT_FOUND"));
        assertFalse(await(id,"tool.result",1).payload().path("isError").asBoolean());
    }

    @ParameterizedTest
    @CsvSource({"8,6", "4,3"})
    void scriptsRespectBothTheSharedLimitAndTheAgentModelBudget(int budget, int stepsAllowed) throws Exception {
        modelBudget = budget;
        scripts = stepsAllowed;
        start(RuntimeKind.PI, false);
        var request = JSON.createObjectNode().put("message","analyze");
        request.set("scriptContext", grant(id,"full").put("stepLimit",6).put("workspace",false));
        post(OWNER,false,request,202);
        await(id,"session.run_finished");
        assertEquals(Collections.nCopies(stepsAllowed,true), offered.subList(0,stepsAllowed));
        assertFalse(offered.get(stepsAllowed));
        assertEquals(stepsAllowed,attempts.get());
        assertTrue(prompts.get(0).contains("Remaining calls: " + stepsAllowed));
        assertFalse(prompts.get(0).contains("STUDIO_HISTORY_DIR"));
        assertFalse(prompts.get(0).contains("STUDIO_INPUT_0"));
    }

    private void serve(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            var body = JSON.readTree(exchange.getRequestBody());
            var response = JSON.createObjectNode();
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            int status = 200;
            if (path.equals("/v1/chat/completions")) {
                boolean enabled = false;
                for (var tool : body.path("tools"))
                    if (programName.equals(tool.at("/function/name").asText())) enabled = true;
                offered.add(enabled);
                prompts.add(body.toString());
                var message = response.putArray("choices").addObject().putObject("message");
                String stepCode = scripts > 1 ? CODE + "\n# step " + offered.size() : CODE;
                if (useTool && offered.size() <= scripts)
                    message.putArray("tool_calls").addObject().put("id", "call" + offered.size()).put("type", "function")
                            .putObject("function").put("name", programName)
                            .put("arguments", JSON.createObjectNode().put("code", stepCode).toString());
                else message.put("content", "finished");
            } else if (path.equals("/internal/agent-skills/python")) {
                attempts.incrementAndGet();
                received = body;
                steps.add(body);
                if (!("Bearer " + script).equals(auth)) errors.add("wrong script identity");
                if (atCapacity) {
                    status = 503;
                    response.put("error", "SKILL_EXECUTION_BUSY");
                } else if (loseResponse) {
                    status = 503;
                    exchange.getResponseHeaders().set("Retry-After", "0");
                } else {
                    response.set("operationId", body.get("operationId"));
                    if (failFirst && attempts.get() == 1) response.put("error", "FILE_NOT_FOUND").put("line", 3);
                    else response.put("output", OUTPUT);
                }
            } else {
                if (!("Bearer " + node).equals(auth)) errors.add("wrong node identity");
                if (path.equals("/internal/sandbox/ready")) response.put("status", "ready").put("runtime", "runsc");
                else if (path.endsWith("/step")) {
                    exchange.getResponseHeaders().set("X-Sandbox-Runtime", "runsc");
                    if (body.toString().contains(OWNER) || body.has("scriptContext")) errors.add("worker grant leak");
                    response.put("id", body.get("id").asText());
                    if (body.at("/value/toolCalls/0").isObject()) {
                        String rawArgs = body.at("/value/toolCalls/0/argumentsJson").asText("");
                        JsonNode argsNode = rawArgs.isBlank()
                                ? JSON.createObjectNode().put("code", CODE)
                                : JSON.readTree(rawArgs);
                        response.put("op", "tool").put("name", programName)
                                .set("arguments", argsNode);
                    } else if (body.at("/value/text").isTextual()) {
                        response.put("op", "done").put("output", "finished");
                    } else {
                        response.put("op", "model").putArray("messages").addObject()
                                .put("role", "user").put("content", "analyze").putArray("toolCalls");
                    }
                } else if ("DELETE".equals(exchange.getRequestMethod())) response.put("status", "closed");
                else errors.add("unexpected endpoint");
            }
            var bytes = JSON.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
