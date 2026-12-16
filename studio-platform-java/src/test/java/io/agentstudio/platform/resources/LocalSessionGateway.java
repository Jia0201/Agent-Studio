package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationApiTest.send;
import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.*;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.net.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Optional end-to-end variant of LocalSkillNodeIT. Only the model, database and blob storage are fixtures. */
final class LocalSessionGateway {
    private static final String PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    private static final String LOCAL = "http://127.0.0.1:";

    static void exercise(SkillRuntimeFilesTest runtime, SkillScripts scripts, JsonNode published,
            PlatformConfiguration config, String caller, String node, String marker, Path temp) throws Exception {
        var resource = runtime.fixture.resources;
        var owner = runtime.fixture.actor.principal();
        var store = new ConfigurationStore(runtime.fixture.db.source);
        String key = id(), control = id(), events = id(), platform = id();
        boolean transfer = Boolean.getBoolean("studio.test.files");
        boolean execution = Boolean.getBoolean("studio.test.executionOnly");
        var files = new SessionFiles(resource, runtime.storage, true, config.origins().sessionMode());
        var calls = new AtomicInteger();
        var mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mock.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                if (!("Bearer " + key).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                int step = calls.getAndIncrement() % (transfer ? 5 : 2);
                var body = JSON.createObjectNode();
                var choice = body.putArray("choices").addObject();
                var message = choice.putObject("message").put("role", "assistant");
                if (transfer && step == 4) {
                    boolean isolated = !request.path("tools").toString().contains("studio_read_text")
                            && !request.path("tools").toString().contains("studio_write_text")
                            && !request.toString().contains(PNG);
                    choice.put("finish_reason", "stop");
                    message.put("content", isolated ? "plain" : "unexpected");
                } else if (transfer && step < 2) {
                    var log = request.path("messages");
                    String user = "";
                    for (var msg : log) if ("user".equals(msg.path("role").asText()))
                        user = msg.at("/content/0/text").asText();
                    var found = java.util.regex.Pattern.compile("\"id\":\"([0-9a-f-]{36})\"").matcher(user);
                    if (!found.find() || !request.toString().contains("data:image/png;base64," + PNG)
                            || step == 1 && !log.get(log.size()-1).path("content").asText().contains("abc")) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                    var args = step == 0 ? JSON.createObjectNode().put("id", found.group(1))
                            : JSON.createObjectNode().put("name", "report.txt").put("text", "processed");
                    choice.put("finish_reason", "tool_calls");
                    message.put("content", "").putArray("tool_calls").addObject().put("id", id())
                            .put("type", "function").putObject("function")
                            .put("name", step == 0 ? "studio_read_text" : "studio_write_text")
                            .put("arguments", args.toString());
                } else if (step == (transfer ? 2 : 0)) {
                    choice.put("finish_reason", "tool_calls");
                    message.put("content", "").putArray("tool_calls").addObject().put("id", id())
                            .put("type", "function").putObject("function")
                            .put("name", request.at("/tools/0/function/name").asText()).put("arguments", "{}");
                } else {
                    var log = request.path("messages");
                    var last = log.get(log.size() - 1);
                    choice.put("finish_reason", "stop");
                    message.put("content", "tool".equals(last.path("role").asText())
                            && last.path("content").asText().contains(marker) ? "verified" : "unexpected");
                }
                byte[] bytes = JSON.writeValueAsBytes(body);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        mock.start();
        String endpoint = LOCAL + mock.getAddress().getPort() + "/v1";
        try (var internal = new PlatformServer(0, store, Map.of())) {
            internal.modelCredentials(new InternalModelAccess(resource, platform).sessionFiles(files));
            var access = new InternalSkillAccess(config, new SkillPackagesApi(resource, runtime.storage, scripts), scripts);
            access.sessionFiles(files);
            internal.skillExecution(access);
            internal.start();
            var home = Path.of(System.getProperty("studio.test.sessionGateway")).toAbsolutePath();
            var javaBin = Path.of(System.getProperty("java.home"), "bin", "java");
            var launch = new ProcessBuilder(javaBin.toString(), "-XX:TieredStopAtLevel=1",
                    "-Duser.home=" + temp, "-Djava.io.tmpdir=" + temp, "-cp",
                    home.resolve("studio-agent-java-0.1.0.jar") + System.getProperty("path.separator")
                            + home.resolve("runtime-libs/*"),
                    "io.agentstudio.agent.runtime.gateway.AgentRuntimeMain", "--host=127.0.0.1", "--port=0")
                    .directory(temp.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            var env = launch.environment();
            env.clear();
            env.put("STUDIO_ENV", "test");
            // Exercise the actual default without a session worker address or credential.
            if (!execution) {
                env.put("STUDIO_SESSION_SANDBOX_MODE", "required");
                env.put("STUDIO_SESSION_SANDBOX_URL", LOCAL + Integer.getInteger("studio.test.nodePort", 8092));
                env.put("STUDIO_SESSION_SANDBOX_TOKEN", node);
            }
            env.put("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true");
            env.put("STUDIO_PLATFORM_RESOURCE_URL", LOCAL + internal.port());
            env.put("STUDIO_PLATFORM_RESOURCE_TOKEN", platform);
            env.put("STUDIO_AGENT_RUNTIME_TOKEN", control);
            env.put("STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", events);
            env.put("STUDIO_SKILL_SANDBOX_ENABLED", "true");
            env.put("STUDIO_SKILL_EXECUTION_TOKEN", caller);
            env.put("STUDIO_MODEL_ALLOWED_ENDPOINTS", endpoint);
            env.put("STUDIO_MODEL_APPROVED_FIXTURE_ENDPOINT", endpoint);
            env.put("STUDIO_MODEL_UPSTREAM_FIXTURE", key);
            Process gateway = launch.start();
            try {
                var line = gateway.inputReader().readLine();
                assertNotNull(line, "Gateway did not start");
                var match = java.util.regex.Pattern.compile("listening on 127[.]0[.]0[.]1:([0-9]+)").matcher(line);
                assertTrue(match.find());
                var base = URI.create(LOCAL + match.group(1));
                var client = new OfficialServiceClient(base, control, JSON.createArrayNode(), 8,
                        config.origins()).dynamicScopes("default").runtime(base, events);
                var catalog = JSON.createObjectNode().put("environmentId", "local");
                catalog.putArray("vaultIds");
                catalog.putArray("mcpBindings");
                catalog.putArray("models").addObject().put("id", "controlled").put("revision","1")
                        .put("tenantId", owner.tenantId()).put("workspaceId", owner.workspaceId())
                        .putObject("configuration").put("baseUrl", endpoint)
                        .put("modelName","fixture").put("credentialRef","FIXTURE");
                var compiler = new DefinitionCompiler(catalog, resource).skillScripts(scripts);
                var links = new ExecutionLinks(runtime.fixture.db.source, store, compiler, client);
                links.sessionFiles(files);
                var other = new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), id());
                try (var api = new PlatformServer(0, store, Map.of("test-a", owner, "test-b", other), links)) {
                    api.start();
                    for (String kind : List.of("agentscope","pi","google-adk")) {
                        var def = (ObjectNode) JSON.readTree(ConfigurationApiTest.DEFINITION);
                        def.put("runtime", kind);
                        var member = (ObjectNode) def.at("/members/0");
                        member.put("systemPrompt", "Run the approved report")
                                .putObject("model").put("id","controlled").put("revision","1");
                        member.withArray("skills").addObject().put("id",published.path("id").asText())
                                .put("revision",published.path("version").asText());
                        var saved = store.save(owner, null, null, id(), def);
                        var create = JSON.createObjectNode().put("agentId", saved.path("id").asText())
                                .put("configurationRevision", "1").toString();
                        var created = send(api,"POST","/v2/sessions","test-a",create,id());
                        assertEquals(201, created.statusCode(), () -> kind + " creation " + created.body());
                        var link = JSON.readTree(created.body());
                        String session = link.path("id").asText(), path = "/v2/sessions/" + session;
                        assertTrue(link.path("officialSessionId").asText().startsWith(execution ? "exec_" : "sbx_"));
                        assertEquals(404, send(api,"DELETE",path,"test-b",null,null).statusCode());
                        var turn = JSON.createObjectNode().put("text", "report");
                        if (transfer) {
                            var uploads = turn.putArray("attachments");
                            uploads.addObject().put("name", "样本.txt").put("contentBase64", "YWJj");
                            uploads.addObject().put("name", "pixel.png").put("contentBase64", PNG);
                        }
                        String requestKey = id();
                        var receipt = send(api,"POST",path + "/messages","test-a",turn.toString(),requestKey);
                        assertEquals(202, receipt.statusCode(), kind + " delivery");
                        String run = JSON.readTree(receipt.body()).path("runId").asText();
                        assertFalse(run.isBlank());
                        long deadline = System.nanoTime() + Duration.ofSeconds(115).toNanos();
                        while (true) {
                            var timeline = links.runtimeEvents(owner, session, "0");
                            var runs = LegacyExecutionProjection.runs(link, saved, timeline);
                            if (runs.size() == 1 && !"running".equals(runs.get(0).path("status").asText())) {
                                assertEquals(run, runs.at("/0/id").asText());
                                assertEquals("succeeded", runs.at("/0/status").asText(), kind + " calls=" + calls);
                                assertEquals("report", runs.at("/0/input").asText());
                                assertEquals("verified", runs.at("/0/result/text").asText());
                                if (transfer) {
                                    assertFalse(timeline.toString().contains("contentBase64"));
                                    assertFalse(timeline.toString().contains(PNG));
                                    assertEquals(JSON.readTree(receipt.body()).get("inputEventId"), runs.at("/0/inputEventId"));
                                    assertEquals(2, runs.at("/0/attachments").size());
                                    var generated = runs.at("/0/generatedFiles");
                                    assertEquals(2, generated.size());
                                    for (var item : generated) {
                                        String file = item.get("id").asText();
                                        String expected = "report.txt".equals(item.path("name").asText()) ? "processed" : "cba";
                                        assertArrayEquals(expected.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                                files.download(owner, session, run, file));
                                        assertThrows(ConfigurationStore.Failure.class, () -> files.download(other, session, run, file));
                                    }
                                    assertEquals(202, send(api,"POST",path + "/messages","test-a",turn.toString(),requestKey).statusCode());
                                    ((ObjectNode) turn.at("/attachments/0")).put("contentBase64", "ZGVm");
                                    assertEquals(409, send(api,"POST",path + "/messages","test-a",turn.toString(),requestKey).statusCode());
                                }
                                break;
                            }
                            assertTrue(System.nanoTime() < deadline, kind + " terminal event missing");
                            Thread.sleep(150);
                        }
                        if (transfer) {
                            var follow = send(api, "POST", path + "/messages", "test-a",
                                    JSON.createObjectNode().put("text", "ordinary turn").toString(), id());
                            assertEquals(202, follow.statusCode());
                            String next = JSON.readTree(follow.body()).get("runId").asText();
                            long until = System.nanoTime() + Duration.ofSeconds(90).toNanos();
                            while (true) {
                                var rounds = LegacyExecutionProjection.runs(link, saved, links.runtimeEvents(owner, session, "0"));
                                if (rounds.size() == 2 && !"running".equals(rounds.at("/1/status").asText())) {
                                    assertEquals(next, rounds.at("/1/id").asText());
                                    assertEquals("plain", rounds.at("/1/result/text").asText(), kind);
                                    assertFalse(rounds.get(1).has("attachments"));
                                    assertFalse(rounds.get(1).has("generatedFiles"));
                                    String firstFile = rounds.at("/0/generatedFiles/0/id").asText();
                                    assertThrows(ConfigurationStore.Failure.class,
                                            () -> files.download(owner, session, next, firstFile));
                                    break;
                                }
                                assertTrue(System.nanoTime() < until, "missing plain reply");
                                Thread.sleep(150);
                            }
                        }
                        assertEquals(200, send(api,"DELETE",path,"test-a",null,null).statusCode());
                    }
                    assertEquals(transfer ? 15 : 6, calls.get());
                }
            } finally {
                gateway.destroy();
                if (!gateway.waitFor(30, TimeUnit.SECONDS)) gateway.destroyForcibly().waitFor();
            }
        } finally {
            mock.stop(0);
        }
    }
}
