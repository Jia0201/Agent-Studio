package io.agentstudio.platform.resources;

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

import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.transport.HttpApi;
import java.net.http.*;
import java.nio.file.Files;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/** Real platform handler + gateway process. A local script node is opt-in. No vendor credentials. */
@EnabledIfSystemProperty(named = "studio.test.sessionGateway", matches = ".+")
class LocalPythonGatewayIT {
    static final String LOCAL = "http://127.0.0.1:";
    static final String SCRIPT = """
            from pathlib import Path
            from studio_egress import save_artifact
            result = str(sum(map(int, Path(STUDIO_ATTACHMENTS[0]['path']).read_text().split(','))))
            save_artifact('sum.txt', result.encode())
            print('SUM=' + result)
            """;
    static final String FIRST = "raise ValueError('private fixture detail')";
    static final String CORRECTED = SCRIPT.replace("STUDIO_ATTACHMENTS[0]['path']", "os.environ['STUDIO_INPUT_0']")
            .replace("from pathlib", "import os\nfrom pathlib");
    final boolean multi = Boolean.getBoolean("studio.test.multiScript");
    final AtomicInteger iteration = new AtomicInteger();
    final AtomicInteger calls = new AtomicInteger();
    final AtomicInteger submitted = new AtomicInteger();
    volatile boolean reject;
    final String key = id();
    final String testClient = id();
    final boolean browser = System.getProperty("studio.test.pythonWeb") != null;
    final java.util.concurrent.atomic.AtomicReference<String> browserSession =
            new java.util.concurrent.atomic.AtomicReference<>();
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private void fixture(com.sun.net.httpserver.HttpExchange x) throws java.io.IOException {
        try (x) {
            var path = x.getRequestURI().getPath();
            var body = JSON.readTree(x.getRequestBody());
            var response = JSON.createObjectNode();
            x.getResponseHeaders().set("X-Sandbox-Runtime", "runc");
            if (path.equals("/v1/chat/completions")) {
                if (!("Bearer " + key).equals(x.getRequestHeaders().getFirst("Authorization"))) {
                    x.sendResponseHeaders(403,-1);
                    return;
                }
                var choice = response.putArray("choices").addObject();
                var message = choice.putObject("message").put("role","assistant");
                calls.incrementAndGet();
                int round = iteration.getAndIncrement();
                if (round == 0 || multi && !reject && round == 1) {
                    if (round == 1 && !body.path("messages").toString().contains("VALUE_ERROR")) {
                        x.sendResponseHeaders(400,-1);
                        return;
                    }
                    if (!body.path("tools").toString().contains("studio_python")) {
                        x.sendResponseHeaders(400,-1);
                        return;
                    }
                    choice.put("finish_reason","tool_calls");
                    message.put("content","").putArray("tool_calls").addObject().put("id","call_" + (round+1))
                            .put("type","function").putObject("function").put("name","studio_python")
                            .put("arguments",JSON.createObjectNode().put("code",multi ? (round == 0 ? FIRST : CORRECTED) : SCRIPT).toString());
                } else {
                    choice.put("finish_reason","stop");
                    String messages = body.path("messages").toString();
                    boolean ok = messages.contains(reject ? "declined" : "SUM=5");
                    var sum = java.util.regex.Pattern.compile("SUM=([0-9]+)").matcher(messages);
                    String answer = browser && sum.find() ? "合计为 " + sum.group(1) + "，结果已保存到 sum.txt。" : "verified";
                    message.put("content", ok ? answer : "missing tool result");
                }
            } else if (path.equals("/internal/sandbox/ready")) {
                response.put("status","ready").put("runtime","runc");
            } else if (path.endsWith("/step")) {
                response.set("id",body.get("id"));
                if (body.at("/value/toolCalls/0").isObject())
                    response.put("op","tool").put("name","studio_python").putObject("arguments").put("code",SCRIPT);
                else if (body.at("/value/text").isTextual())
                    response.put("op","done").set("output",body.at("/value/text"));
                else {
                    var messages = response.put("op","model").putArray("messages");
                    messages.addObject().put("role","user").put("content","calculate").putArray("toolCalls");
                    if (body.path("value").isTextual()) messages.addObject().put("role","tool")
                            .put("toolCallId","call_1").put("content",body.get("value").asText()).putArray("toolCalls");
                }
            } else if (path.equals("/internal/sandbox/approved-executions")) {
                submitted.incrementAndGet();
                if (!"Miwz".equals(body.at("/attachments/0/contentBase64").asText())
                        || !"deny".equals(body.at("/network/mode").asText())
                        || !Base64.getEncoder().encodeToString(SCRIPT.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                                .equals(body.at("/files/0/contentBase64").asText())) {
                    x.sendResponseHeaders(400,-1);
                    return;
                }
                response.put("status","succeeded").put("exitCode",0).put("stdout","SUM=5")
                        .putArray("artifacts").addObject().put("name","sum.txt").put("size",1)
                        .put("sha256","ef2d127de37b942baad06145e54b0c619a1f22327b2ebbcfbec78f5564afe39d")
                        .put("contentBase64","NQ==");
            } else if ("DELETE".equals(x.getRequestMethod())) response.put("status","closed");
            else {
                x.sendResponseHeaders(404,-1);
                return;
            }
            byte[] bytes = JSON.writeValueAsBytes(response);
            x.getResponseHeaders().set("Content-Type","application/json");
            x.sendResponseHeaders(200,bytes.length);
            x.getResponseBody().write(bytes);
        }
    }

    @Test
    void throughWorkbench(@TempDir Path temp) throws Exception {
        var mock = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        mock.createContext("/", this::fixture);
        mock.start();
        var runtime = new SkillRuntimeFilesTest();
        try {
            runtime.setup();
            var settings = new HashMap<String,String>();
            String file = System.getProperty("studio.test.localSkillNode");
            int nodePort = mock.getAddress().getPort();
            if (file == null) {
                settings.put("SKILL_SANDBOX_AUTH_KEY",id());
                settings.put("STUDIO_SESSION_SANDBOX_TOKEN",id());
                settings.put("SKILL_SANDBOX_APPROVED_IMAGES","sha256:" + "a".repeat(64));
            } else {
                nodePort = Integer.parseInt(System.getProperty("studio.test.nodePort"));
                for (String line : Files.readAllLines(Path.of(file))) {
                    String[] pair = line.split("=", 2);
                    if (Set.of("SKILL_SANDBOX_AUTH_KEY","SKILL_SANDBOX_APPROVED_IMAGES",
                            "STUDIO_SESSION_SANDBOX_TOKEN","STUDIO_ENV","STUDIO_SESSION_SANDBOX_LOCAL_DOCKER").contains(pair[0]))
                        assertTrue(pair.length == 2 && settings.putIfAbsent(pair[0],pair[1]) == null);
                }
                assertTrue("true".equals(settings.get("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER")));
                assertTrue(Set.of("test","development").contains(settings.get("STUDIO_ENV")));
            }
            if (multi) assertTrue(file != null && !browser && Boolean.getBoolean("studio.test.executionOnly"));
            exercise(runtime, temp, settings, nodePort, mock);
            if (file == null) assertEquals(browser ? 1 : 3, submitted.get());
        } finally {
            mock.stop(0);
            runtime.closeDatabase();
        }
    }

    private void exercise(SkillRuntimeFilesTest runtime, Path temp, Map<String,String> settings,
            int nodePort, HttpServer mock) throws Exception {
        var resource = runtime.fixture.resources;
        var owner = runtime.fixture.actor.principal();
        var store = new ConfigurationStore(runtime.fixture.db.source);
        boolean execution = Boolean.getBoolean("studio.test.executionOnly");
        String control = id(), events = id(), platform = id(), caller = id();
        String node = settings.get("STUDIO_SESSION_SANDBOX_TOKEN");
        var policy = JSON.createObjectNode();
        if (multi) runtime.fixture.policy.put("timeoutSeconds", 30).put("maxOutputBytes", 32768);
        policy.putArray("policies").add(runtime.fixture.policy.put("image",settings.get("SKILL_SANDBOX_APPROVED_IMAGES")));
        policy.putArray("approvals");
        policy.putArray("pythonGrants").addObject().put("userId",owner.userId())
                .set("policyVersionId",runtime.fixture.policy.get("id"));
        var policyFile = Files.writeString(temp.resolve("policies.json"),policy.toString());
        var environment = new HashMap<>(Map.of(
                "STUDIO_ENV","test",
                "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER","true","STUDIO_SKILL_SANDBOX_ENABLED","true",
                "STUDIO_SKILL_SANDBOX_POLICY_FILE",policyFile.toString(),
                "SKILL_SANDBOX_URL", LOCAL + nodePort,"STUDIO_SKILL_EXECUTION_TOKEN",caller,
                "SKILL_SANDBOX_AUTH_KEY",settings.get("SKILL_SANDBOX_AUTH_KEY")));
        if (!execution) environment.put("STUDIO_SESSION_SANDBOX_MODE", "required");
        var config = new PlatformConfiguration(environment);
        var files = new SessionFiles(resource, runtime.storage, true, config.origins().sessionMode());
        var scripts = SkillScripts.configured(config);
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
                            + home.resolve("runtime-libs/*")
                            + (execution ? System.getProperty("path.separator") + home.resolve("test-classes")
                            + System.getProperty("path.separator") + Path.of(org.h2.Driver.class.getProtectionDomain()
                                    .getCodeSource().getLocation().toURI()) : ""),
                    "io.agentstudio.agent.runtime.gateway." + (execution ? "LocalScriptGateway" : "AgentRuntimeMain"),
                    "--host=127.0.0.1", "--port=0")
                    .directory(temp.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            var env = launch.environment();
            env.clear();
            env.put("STUDIO_ENV", "test");
            if (execution) {
                env.put("STUDIO_PI_NODE", Objects.requireNonNull(System.getenv("STUDIO_TEST_PI_NODE")));
                env.put("STUDIO_PI_SDK_DIR", Objects.requireNonNull(System.getenv("STUDIO_TEST_PI_SDK_DIR")));
            } else {
                env.put("STUDIO_SESSION_SANDBOX_MODE", "required");
                env.put("STUDIO_SESSION_SANDBOX_URL", LOCAL + nodePort);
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
                var ready = new java.util.concurrent.CompletableFuture<String>();
                String marker = execution ? "test_script_gateway_ready" : "studio_agent_runtime_ready";
                var listener = java.util.regex.Pattern.compile(marker + " host=127[.]0[.]0[.]1 port=([0-9]+)");
                Thread drainer = new Thread(() -> {
                    try (var lines = gateway.inputReader()) {
                        String line;
                        while ((line = lines.readLine()) != null) {
                            var match = listener.matcher(line);
                            if (match.find()) ready.complete(match.group(1));
                        }
                    } catch (java.io.IOException closed) {
                        ready.completeExceptionally(closed);
                    } finally {
                        ready.completeExceptionally(new IllegalStateException("Gateway did not start"));
                    }
                }, "test-gateway-output");
                drainer.setDaemon(true);
                drainer.start();
                var base = URI.create(LOCAL + ready.get(60, TimeUnit.SECONDS));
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
                links.pythonAnalysis(access.python());
                var handler = new AgentApplicationsApi(store, resource, links);
                var workbench = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
                workbench.createContext("/api/", x -> {
                    try (x) {
                        try {
                            if (!testClient.equals(x.getRequestHeaders().getFirst("X-Test-Client"))) {
                                x.sendResponseHeaders(403,-1);
                                return;
                            }
                            var result = SessionFiles.handle(x,runtime.fixture.actor,files);
                            if (result == null) result = handler.handle(x,runtime.fixture.actor);
                            byte[] bytes;
                            if (result.body() instanceof HttpApi.Binary binary) {
                                bytes = binary.bytes();
                                x.getResponseHeaders().set("Content-Type",binary.type());
                            } else {
                                if (browser && x.getRequestURI().getPath().equals("/api/agent-runs"))
                                    browserSession.set(((JsonNode)result.body()).get("sessionId").asText());
                                bytes = JSON.writeValueAsBytes(result.body());
                                x.getResponseHeaders().set("Content-Type","application/json");
                            }
                            x.sendResponseHeaders(result.status(),bytes.length);
                            x.getResponseBody().write(bytes);
                        } catch (ConfigurationStore.Failure f) {
                            byte[] error = f.getMessage().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            x.sendResponseHeaders(f.status,error.length);
                            x.getResponseBody().write(error);
                        } catch (Exception e) {
                            x.sendResponseHeaders(500,-1);
                        }
                    }
                });
                workbench.start();
                try {
                    for (String mode : List.of("confirm","auto","full","reject")) {
                        iteration.set(0);
                        reject = "reject".equals(mode);
                        String kind = switch (mode) {
                            case "auto" -> "pi";
                            case "full" -> "google-adk";
                            default -> "agentscope";
                        };
                        var def = (ObjectNode) JSON.readTree(ConfigurationApiTest.DEFINITION);
                        def.put("runtime",kind);
                        if (multi) ((ObjectNode) def.get("limits")).put("timeoutMs", 120000);
                        String version = id();
                        def.putObject("presentation").put("versionId",version).put("kind","single")
                                .put("templateKey","single").put("goal","").putObject("members")
                                .putObject("main").put("role","main");
                        ((ObjectNode)def.at("/members/0")).put("systemPrompt","Calculate the sum")
                                .putObject("model").put("id","controlled").put("revision","1");
                        var saved = store.save(owner,null,null,id(),def);
                        String url = LOCAL + workbench.getAddress().getPort() + "/api/";
                        if (browser) {
                            try {
                                runBrowser(LOCAL + workbench.getAddress().getPort(),saved.get("id").asText(),version);
                                assertEquals(2,calls.get());
                                assertNotNull(browserSession.get());
                            } finally {
                                if (browserSession.get() != null) links.closeSandbox(owner,browserSession.get());
                            }
                            return;
                        }
                        var enabled = request(url+"agent-python?applicationId="+saved.get("id").asText(), null, null, 200);
                        assertTrue(enabled.path("enabled").booleanValue());
                        var turn = JSON.createObjectNode().put("applicationVersionId", version)
                                .put("input","calculate").put("scriptMode",reject ? "confirm" : mode);
                        turn.putArray("attachments").addObject().put("name","rows.csv").put("contentBase64","Miwz");
                        String eligibility = url+"agent-python?applicationId="+saved.get("id").asText()+"&sessionId=";
                        if ("confirm".equals(mode)) {
                            var plain = links.createSession(owner,saved.get("id").asText(),1,id());
                            String existing = plain.get("id").asText();
                            assertFalse(request(eligibility+existing,null,null,200).path("enabled").asBoolean());
                            // A non-debug session is hidden before consulting script permissions.
                            request(url+"agent-runs",turn.deepCopy().put("sessionId",existing),id(),404);
                            assertEquals(0, calls.get());
                            links.closeSandbox(owner,existing);
                        }
                        String key = id();
                        var result = request(url+"agent-runs",turn,key,202);
                        assertTrue(result.at("/receipt/studio/python").isMissingNode());
                        String session = result.get("sessionId").asText(), run = result.at("/receipt/runId").asText();
                        assertTrue(request(eligibility+session,null,null,200).path("enabled").asBoolean());
                        var link = links.session(owner,session);
                        assertTrue(link.path("officialSessionId").asText().startsWith(execution ? "exec_" : "sbx_"));
                        assertFalse(run.isBlank());
                        long deadline = System.nanoTime() + Duration.ofSeconds(110).toNanos();
                        Set<String> decided = new HashSet<>();
                        while (true) {
                            var eventsForRun = links.runtimeEvents(owner,session,"0");
                            var runs = LegacyExecutionProjection.runs(link,saved,eventsForRun);
                            String status = runs.at("/0/status").asText("running");
                            if (status.equals("waiting_tool_confirmation")) {
                                assertEquals("confirm",turn.get("scriptMode").asText());
                                var prompt = runs.at("/0/toolConfirmations/0");
                                assertTrue(prompt.path("canDecide").booleanValue());
                                String ticket = prompt.path("id").asText();
                                if (decided.contains(ticket)) {
                                    assertTrue(System.nanoTime() < deadline);
                                    Thread.sleep(100);
                                    continue;
                                }
                                String expected = multi ? (decided.isEmpty() ? FIRST : CORRECTED) : SCRIPT;
                                assertEquals(ConfigurationStore.hash(expected),prompt.path("inputSha256").asText());
                                var decision = JSON.createObjectNode().put("decision",reject ? "reject" : "approve");
                                String preview = url+"agent-python/approvals/"+ticket+"?sessionId="+session+"&runId="+run;
                                var source = request(preview,null,null,200);
                                assertEquals(expected,source.get("code").asText());
                                var stranger = new WorkspacePrincipal(owner.tenantId(),owner.workspaceId(),id());
                                assertThrows(ConfigurationStore.Failure.class,
                                        () -> links.previewPython(stranger,session,run,ticket));
                                String decisions = url+"agent-runs/"+run+"/tool-confirmations/"+ticket+"?sessionId="+session;
                                var ack = request(decisions,decision,id(),202);
                                assertEquals(ack,request(decisions,decision,id(),202));
                                request(preview,null,null,409);
                                assertTrue(decided.add(ticket));
                            } else if (!status.equals("running") && !status.equals("waiting_tool_confirmation")) {
                                assertEquals("succeeded",status,kind+" "+mode+" calls="+calls+" approvals="+decided.size()
                                        +" error="+runs.at("/0/error/code").asText("unknown"));
                                assertEquals("confirm".equals(turn.get("scriptMode").asText())
                                        ? (multi && !reject ? 2 : 1) : 0, decided.size());
                                assertFalse(eventsForRun.toString().contains("private fixture detail"));
                                assertFalse(eventsForRun.toString().contains("studio_egress"));
                                assertFalse(eventsForRun.toString().contains("contentBase64"));
                                assertEquals("verified",runs.at("/0/result/text").asText());
                                assertEquals(1,runs.at("/0/attachments").size());
                                var generated = runs.at("/0/generatedFiles");
                                assertEquals(reject ? 0 : 1,generated.size());
                                if (!reject) {
                                    var other = new WorkspacePrincipal(owner.tenantId(),owner.workspaceId(),id());
                                    String fileId = generated.get(0).get("id").asText();
                                    assertArrayEquals(new byte[]{53},files.download(owner,session,run,fileId));
                                    assertThrows(ConfigurationStore.Failure.class,
                                            () -> files.download(other,session,run,fileId));
                                }
                                if ("confirm".equals(mode)) {
                                    store.save(owner,saved.get("id").asText(),1L,id(),def.deepCopy().put("name","Edited"));
                                    assertFalse(request(eligibility+session,null,null,200).path("enabled").asBoolean());
                                    request(url+"agent-runs",turn.deepCopy().put("sessionId",session),id(),409);
                                }
                                assertEquals(run,request(url+"agent-runs",turn,key,202).at("/receipt/runId").asText());
                                turn.put("scriptMode", "auto".equals(mode) ? "confirm" : "auto");
                                request(url+"agent-runs",turn,key,409);
                                break;
                            }
                            assertTrue(System.nanoTime()<deadline,kind+" "+status);
                            Thread.sleep(150);
                        }
                        links.closeSandbox(owner,session);
                    }
                    assertEquals(multi ? 11 : 8,calls.get());
                } finally {
                    workbench.stop(0);
                }
            } finally {
                gateway.getOutputStream().close();
                if (!execution || !gateway.waitFor(5, TimeUnit.SECONDS)) gateway.destroy();
                if (!gateway.waitFor(30, TimeUnit.SECONDS)) gateway.destroyForcibly().waitFor();
            }
        }
    }

    private void runBrowser(String base,String app,String version) throws Exception {
        var web = Path.of(System.getProperty("studio.test.pythonWeb")).toRealPath();
        var command = new ProcessBuilder("node","node_modules/@playwright/test/cli.js","test",
                "--config=playwright.python.config.ts","--trace=off").directory(web.toFile()).inheritIO();
        var env = command.environment();
        env.keySet().retainAll(Set.of("PATH","HOME","LANG","TMPDIR","USER","SystemRoot"));
        env.put("STUDIO_TEST_PYTHON_GATEWAY",base);
        env.put("STUDIO_TEST_PYTHON_AUTH",testClient);
        env.put("STUDIO_TEST_PYTHON_APP",app);
        env.put("STUDIO_TEST_PYTHON_VERSION",version);
        var browserCheck = command.start();
        try {
            assertTrue(browserCheck.waitFor(180,TimeUnit.SECONDS));
            assertEquals(0,browserCheck.exitValue());
        } finally {
            if (browserCheck.isAlive()) browserCheck.destroy();
        }
    }

    private JsonNode request(String uri, JsonNode body, String key, int expected) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofSeconds(45))
                .header("X-Test-Client",testClient);
        if (body != null) builder.header("Content-Type","application/json").header("Idempotency-Key",key)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        var result = http.send(builder.build(),HttpResponse.BodyHandlers.ofString());
        if (uri.contains("/agent-python/approvals/") && result.statusCode() == 200)
            assertTrue(result.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertEquals(expected,result.statusCode(),() -> result.statusCode() >= 400 ? result.body() : "unexpected success");
        return expected >= 400 ? null : JSON.readTree(result.body());
    }
}
