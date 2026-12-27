package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.Resources;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Controlled published versions and turn pushes for the original test-batch API. */
public final class EvaluationBatchFixture extends EvaluationGatewayFixture implements AutoCloseable {
    private final BuilderRuntimeTest.Fixture fixture = BuilderRuntimeTest.fixture();
    public final ConfigurationStore store = new ConfigurationStore(fixture.source());
    public final Jdbc db = fixture.db();
    public final Accounts.Actor actor = fixture.actor();
    public final Resources resources = fixture.resources();
    public final AgentPublications publications =
            new AgentPublications(store, resources, (owner, saved) -> AgentPublicationsTest.receipt(saved));
    public final String app = store.save(actor.principal(), null, null, "create", definition("First")).get("id").asText();
    public final ExecutionLinks execution;
    public final AtomicInteger turns = new AtomicInteger();
    public final CountDownLatch submitted = new CountDownLatch(1);
    public final CountDownLatch release = new CountDownLatch(1);
    private final String owner = String.join("/", actor.tenantId(), actor.spaceId(), actor.userId());
    private final String token = id(), control = id();
    private final HttpServer server;
    private final SkillTurnSocketFixture sockets = new SkillTurnSocketFixture();
    private final FutureTask<Void> peer = new FutureTask<>(this::serve);
    private volatile boolean stopped;

    public EvaluationBatchFixture(boolean push) throws Exception {
        server = gateway(SessionMode.EXECUTION, owner);
        var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var origins = new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", push ? "execution" : "off"));
        var official = new OfficialServiceClient(base, control, JSON.createArrayNode(), 8, origins)
                .dynamicScopes("default").runtime(base, token);
        if (push) official.eventPort(sockets.port());
        execution = new ExecutionLinks(fixture.source(), store, new DefinitionCompiler(JSON.createObjectNode(), resources), official);
        var thread = new Thread(peer, "evaluation-batch-peer");
        thread.setDaemon(true);
        thread.start();
    }

    public JsonNode definition(String name) throws Exception {
        var target = (ObjectNode) AgentPublicationsTest.definition(name);
        target.putObject("presentation").put("versionId", id()).put("kind", "single")
                .put("templateKey", "single").put("goal", name).putObject("members")
                .putObject("main").put("role", "main");
        var member = (ObjectNode) target.at("/members/0");
        member.put("systemPrompt", "Test");
        member.putObject("model").put("id", fixture.deployment()).put("revision","1");
        return new ExecutionResources(resources).freezeDefinition(actor.principal(), target);
    }

    public void publish(long revision, long pointer) throws Exception {
        publications.publish(actor, app, JSON.createObjectNode().put("expectedRevision", revision)
                .put("expectedDeploymentRevision", pointer), "publish-" + revision);
    }

    public Map<String, JsonNode> events() { return history; }
    public void verifyNoHttp() { assertTrue(violations.isEmpty(), violations::toString); }

    private Void serve() throws Exception {
        while (!stopped) {
            try (var socket = sockets.accept(owner, token, control)) {
                var command = socket.command();
                assertEquals("submit", command.path("op").asText());
                String chat = command.get("chatId").asText();
                String session = sessions.get(chat);
                String message = command.at("/turn/message").asText();
                turns.incrementAndGet();
                if ("unknown".equals(message)) {
                    socket.disconnect();
                    continue;
                }
                var events = JSON.createArrayNode();
                var run = id();
                events.addObject().put("id", id()).put("seq", 1).put("type", "user.message")
                        .putObject("payload").put("text", message);
                events.addObject().put("seq", 2).put("type", "session.run_started").putObject("payload");
                events.addObject().put("seq", 3).put("type", "agent.tool_use")
                        .putObject("payload").put("id", id()).put("name", "controlled__lookup_order");
                events.addObject().put("seq", 4).put("type", "agent.message")
                        .putObject("payload").put("text", "Controlled answer");
                events.addObject().put("seq", 5).put("type", "session.status_idle").putObject("payload");
                events.forEach(event -> ((ObjectNode) event.get("payload")).put("run_id", run));
                if ("foreign-delta".equals(message)) {
                    events.insertObject(2).put("type", "agent.output.delta").putObject("payload")
                            .put("run_id", id()).put("delta", "other");
                    for (int i = 0; i < events.size(); i++) ((ObjectNode) events.get(i)).put("seq", i + 1);
                }
                history.put(session, events);
                socket.emit(JSON.createObjectNode().put("runtime","agentscope").put("engine", ENGINE)
                        .put("sessionId", session).put("runtimeSessionId", session).put("chatId", chat)
                        .put("isolation","execution").put("accepted",true).put("runId",run)
                        .put("inputEventSeq","1").put("inputEventId", events.get(0).get("id").asText()));
                for (var event : events) {
                    if (event.path("seq").asInt() == 3 && "paused".equals(message)) {
                        submitted.countDown();
                        assertTrue(release.await(15, TimeUnit.SECONDS));
                    }
                    socket.emit(event);
                }
                awaitClientClose(socket);
            } catch (java.net.SocketException closed) {
                if (!stopped) throw closed;
            }
        }
        return null;
    }

    @Override public void close() throws Exception {
        stopped = true;
        release.countDown();
        sockets.close();
        server.stop(0);
        peer.get(10, TimeUnit.SECONDS);
    }
}
