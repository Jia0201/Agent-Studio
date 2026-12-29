package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;

import okhttp3.*;
import okio.BufferedSink;

import java.io.IOException;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Dedicated gateway authentication. Neither the gateway nor the worker receives node credentials. */
public final class InternalSkillAccess implements HttpHandler {
    public static final String PATH = "/internal/agent-skills/execute";
    private final byte[] authorization;
    private final ServiceOrigins origins;
    private final SkillExecution execution;
    private final PythonAnalysis python;
    private final CodeToolRunner codeTools;
    private final String runtime;
    private final Semaphore slots = new Semaphore(2);

    /** The call never reached execution. Keep this distinct from an uncertain transport failure. */
    public static final class Busy extends ConfigurationStore.Failure {
        public Busy() { super(503, "SKILL_EXECUTION_BUSY"); }
    }

    public InternalSkillAccess(PlatformConfiguration config, SkillPackagesApi packages,
            SkillScripts scripts) {
        if (!config.enabled("STUDIO_SKILL_SANDBOX_ENABLED") || !config.origins().scopedSessions()
                || config.origins().sessionMode() != scripts.mode)
            throw new IllegalArgumentException("Skill scripts are disabled");
        String caller = config.required("STUDIO_SKILL_EXECUTION_TOKEN");
        String node = config.required("SKILL_SANDBOX_AUTH_KEY");
        if (!caller.matches("[!-~]{32,4096}") || !node.matches("[!-~]{32,4096}") || caller.equals(node))
            throw new IllegalArgumentException("Dedicated skill service tokens required");
        for (String key : List.of("STUDIO_PLATFORM_RESOURCE_TOKEN", "STUDIO_SESSION_SANDBOX_TOKEN",
                "STUDIO_AGENT_RUNTIME_TOKEN", "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN")) {
            if (caller.equals(config.value(key)) || node.equals(config.value(key)))
                throw new IllegalArgumentException("Dedicated skill service tokens required");
        }
        origins = config.origins();
        authorization = ("Bearer " + caller).getBytes(StandardCharsets.UTF_8);
        config.required("SKILL_SANDBOX_URL");
        runtime = scripts.local() ? "runc" : "runsc";
        var sandbox = client(origins.skillSandbox(), node, runtime);
        execution = new SkillExecution(packages, scripts, sandbox);
        python = new PythonAnalysis(packages.resources, scripts, sandbox, slots);
        codeTools = new CodeToolRunner(scripts, sandbox, slots);
        packages.resources.codeTools = codeTools;
    }

    public CodeToolRunner codeTools() { return codeTools; }

    public void sessionFiles(SessionFiles files) {
        execution.sessionFiles(files);
        python.sessionFiles(files);
    }

    public PythonAnalysis python() { return python; }

    /** Called by the authenticated native integration only. The gateway route never selects this branch. */
    public JsonNode executeManaged(JsonNode request) throws Exception {
        if (!slots.tryAcquire()) throw new Busy();
        try {
            return execution.executeManaged(request);
        } finally {
            slots.release();
        }
    }

    /** Workbench requests have their own admission checks, but share node capacity and identity. */
    SkillSandboxRun drafts(SkillWorkspaceApi workspace, SkillScripts scripts) {
        return new SkillSandboxRun(workspace, scripts, execution, slots);
    }

    public KnowledgeScripts knowledge(SkillPackagesApi packages, SkillScripts scripts) {
        return new KnowledgeScripts(packages,scripts,execution,slots);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        int status = 200;
        Object response;
        try {
            var tokens = exchange.getRequestHeaders().get("Authorization");
            if (tokens == null || tokens.size() != 1
                    || !MessageDigest.isEqual(authorization, tokens.get(0).getBytes(StandardCharsets.UTF_8))
                    || !origins.acceptsSkillCaller(exchange.getRemoteAddress().getAddress()))
                throw fail(401, "UNAUTHENTICATED");
            boolean analysis = PythonAnalysis.PATH.equals(exchange.getRequestURI().getRawPath());
            if (!"POST".equals(exchange.getRequestMethod())
                    || (!analysis && !PATH.equals(exchange.getRequestURI().getRawPath()))
                    || exchange.getRequestURI().getRawQuery() != null)
                throw fail(404, "NOT_FOUND");
            var required = exchange.getRequestHeaders().get("X-Required-Runtime");
            if (required != null && !List.of(runtime).equals(required))
                throw fail(409, "SKILL_RUNTIME_MISMATCH");
            if (!slots.tryAcquire()) throw new Busy();
            try {
                var body = HttpApi.body(exchange, 131072);
                response = analysis ? python.execute(body) : execution.executeResult(body);
            } finally {
                slots.release();
            }
        } catch (ConfigurationStore.Failure denied) {
            status = denied.status;
            response = Map.of("error", denied.getMessage());
        } catch (Exception unavailable) {
            status = 503;
            response = Map.of("error", "SKILL_EXECUTION_UNAVAILABLE");
        }
        byte[] bytes = JSON.writeValueAsBytes(response);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        try (exchange) {
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    static SkillExecution.Sandbox client(URI origin, String token, String runtime) {
        var client = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                // A script may be dispatched long after the previous connection went idle.
                .connectionPool(new okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .connectTimeout(3, TimeUnit.SECONDS).readTimeout(315, TimeUnit.SECONDS).build();
        return new SkillExecution.Sandbox() {
            public String execute(JsonNode spec) throws Exception {
                return submit(client, origin, token, runtime, spec, Mode.SCRIPT).get("output").textValue();
            }
            public JsonNode program(JsonNode spec) throws Exception {
                return submit(client, origin, token, runtime, spec, Mode.PROGRAM);
            }
            public String preview(JsonNode spec) throws Exception {
                return submit(client, origin, token, runtime, spec, Mode.PREVIEW).get("output").textValue();
            }
            public JsonNode executeWithFiles(JsonNode spec) throws Exception {
                return submit(client, origin, token, runtime, spec, Mode.FILES);
            }
        };
    }

    private enum Mode { SCRIPT, FILES, PREVIEW, PROGRAM }

    private static JsonNode submit(OkHttpClient client, URI origin, String token, String runtime,
            JsonNode spec, Mode mode) throws Exception {
        boolean transfer = mode == Mode.FILES || mode == Mode.PROGRAM && spec.has("attachments");
        if (spec.has("attachments") != transfer || spec.has("collectArtifacts") != transfer
                || transfer && (!spec.path("attachments").isArray() || !spec.path("collectArtifacts").booleanValue()))
            throw fail(400, "INVALID_SKILL_EXECUTION");
        byte[] bytes = JSON.writeValueAsBytes(spec);
        if (bytes.length > 6 << 20) throw fail(413, "SKILL_INPUT_TOO_LARGE");
        // Even a 503 Retry-After: 0 must never trigger a second POST.
        var body = new RequestBody() {
            public boolean isOneShot() { return true; }
            public long contentLength() { return bytes.length; }
            public MediaType contentType() { return MediaType.get("application/json"); }
            public void writeTo(BufferedSink sink) throws IOException { sink.write(bytes); }
        };
        var request = new Request.Builder()
                .url(origin.resolve("/internal/sandbox/approved-executions").toURL())
                .header("X-Required-Runtime", runtime)
                .header("Authorization", "Bearer " + token).post(body);
        if (mode == Mode.PREVIEW) request.header("X-Studio-Skill-Preview", "1");
        if (mode == Mode.PROGRAM) request.header("X-Studio-Program", "1");
        var call = client.newCall(request.build());
        call.timeout().timeout(spec.path("timeoutSeconds").asInt() + 15L, TimeUnit.SECONDS);
        try (var response = call.execute()) {
            boolean capacity = response.code() == 429;
            boolean confirmedFailure = (mode == Mode.PREVIEW || mode == Mode.PROGRAM) && response.code() == 422;
            if ((!capacity && !confirmedFailure && response.code() != 200) || response.body() == null
                    || !response.headers("X-Sandbox-Runtime").equals(List.of(runtime)))
                throw fail(502, "SKILL_NODE_REJECTED");
            int limit = capacity || confirmedFailure ? 1024
                    : 6 * spec.path("maxOutputBytes").asInt() + 1024 + (transfer ? 3 << 20 : 0);
            var raw = response.body().byteStream().readNBytes(limit + 1);
            if (raw.length > limit) throw fail(502, "SKILL_OUTPUT_LIMIT_EXCEEDED");
            JsonNode result = JSON.readerFor(JsonNode.class)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(raw);
            if (capacity) {
                if (!result.isObject() || result.size() != 2 || !spec.path("executionId").isTextual()
                        || !spec.get("executionId").equals(result.get("executionId"))
                        || !"SANDBOX_AT_CAPACITY".equals(result.path("error").textValue()))
                    throw fail(502, "SKILL_NODE_REJECTED");
                throw new SkillExecution.AtCapacity();
            }
            if (confirmedFailure) {
                if (mode == Mode.PROGRAM) return ScriptSteps.failure(spec, result);
                fields(result, "executionId", "error");
                String code = result.path("error").textValue();
                if (!spec.path("executionId").isTextual() || !spec.get("executionId").equals(result.get("executionId"))
                        || !SkillExecution.PreviewFailure.known(code)) throw fail(502, "SKILL_NODE_REJECTED");
                throw new SkillExecution.PreviewFailure(code);
            }
            if (transfer) {
                fields(result, "status", "exitCode", "stdout", "artifacts");
                if (!result.path("artifacts").isArray()) throw fail(502, "SKILL_NODE_FAILED");
            } else fields(result, "status", "exitCode", "stdout");
            if (!"succeeded".equals(result.path("status").textValue())
                    || !result.path("exitCode").isInt() || result.path("exitCode").intValue() != 0
                    || !result.path("stdout").isTextual())
                throw fail(502, "SKILL_NODE_FAILED");
            var out = JSON.createObjectNode().put("output", result.path("stdout").textValue());
            if (transfer) out.set("artifacts", result.get("artifacts"));
            return out;
        }
    }
}
