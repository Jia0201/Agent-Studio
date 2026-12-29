package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Uses an authenticated loopback stub; source is never executed by the test JVM. */
class CodeToolRunnerTest {
    private static final Map<String, String> SAMPLE = Map.of(
            "python", "def main(input):\n    return {'message': input['name']}",
            "node", "async function main(input) { return {message: input.name}; }",
            "java", "import com.fasterxml.jackson.databind.JsonNode;\n"
                    + "public class Main { public static Object main(JsonNode input) { return input; } }");
    private static String id() { return UUID.randomUUID().toString(); }

    private final WorkspacePrincipal actor = new WorkspacePrincipal(id(), id(), id());
    private final String version = id(), operation = id();
    private final Semaphore slots = new Semaphore(1);
    private final ObjectNode args = JSON.createObjectNode().put("name", "控制输入\"%s\n")
            .put("number", 0).put("active", false);

    private static ObjectNode source(String lang) {
        return JSON.createObjectNode().put("kind", lang).put("source", SAMPLE.get(lang));
    }

    private SkillScripts scripts(String mode) {
        var policy = JSON.createObjectNode().put("maxScriptMode", mode);
        var versions = policy.putObject("languagePolicies");
        var policies = policy.putArray("policies");
        for (String lang : SAMPLE.keySet()) {
            String id = id();
            versions.put(lang, id);
            var row = policies.addObject().put("id", id).put("tenantId", actor.tenantId())
                    .put("workspaceId", actor.workspaceId()).put("name", lang)
                    .put("image", "studio/" + lang + "@sha256:" + "b".repeat(64))
                    .put("timeoutSeconds", 60).put("maxOutputBytes", 100000);
            row.putObject("network").put("versionId", id()).put("mode", "deny")
                    .put("maxRequests", 0).put("maxResponseBytes", 1024).putArray("allowedHosts");
        }
        return new SkillScripts(policy);
    }

    @ParameterizedTest
    @CsvSource({"python,main.py", "node,main.cjs", "java,Main.java"})
    void approvedProgramEndpointReceivesFrozenOfflineJob(String lang, String path) throws Exception {
        String secret = id();
        var node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var seen = new AtomicReference<JsonNode>();
        var calls = new AtomicInteger();
        node.createContext("/internal/sandbox/approved-executions", request -> {
            try (request) {
                calls.incrementAndGet();
                var headers = request.getRequestHeaders();
                if (!"POST".equals(request.getRequestMethod())
                        || !("Bearer " + secret).equals(headers.getFirst("Authorization"))
                        || !"1".equals(headers.getFirst("X-Studio-Program"))
                        || !"runsc".equals(headers.getFirst("X-Required-Runtime"))) {
                    request.sendResponseHeaders(403, -1);
                    return;
                }
                var job = JSON.readTree(request.getRequestBody());
                seen.set(job);
                var response = JSON.createObjectNode().put("status","succeeded")
                        .put("exitCode", 0).put("stdout", "{\"message\":\"value\"}\n");
                byte[] bytes = JSON.writeValueAsBytes(response);
                request.getResponseHeaders().set("X-Sandbox-Runtime", "runsc");
                request.sendResponseHeaders(200, bytes.length);
                request.getResponseBody().write(bytes);
            }
        });
        node.start();
        try {
            var client = InternalSkillAccess.client(
                    URI.create("http://127.0.0.1:" + node.getAddress().getPort()), secret, "runsc");
            var runner = new CodeToolRunner(scripts("full"), client, slots);
            assertTrue(runner.available(actor, lang));
            assertEquals("value", runner.execute(actor, source(lang), args, version, operation).get("message").asText());
            assertEquals(1, calls.get());
            var job = seen.get();
            assertEquals(path, job.get("entrypoint").textValue());
            assertEquals(1, job.get("files").size());
            assertEquals(path, job.at("/files/0/path").textValue());
            assertEquals(SkillPackagesApi.packageHash(job.get("files")), job.get("packageHash").asText());
            assertEquals(version, job.get("resourceVersionId").asText());
            assertEquals(operation, job.get("operationId").asText());
            assertEquals(actor.userId(), job.get("ownerUserId").asText());
            assertEquals(actor.tenantId(), job.get("tenantId").asText());
            assertEquals(actor.workspaceId(), job.get("workspaceId").asText());
            assertEquals("deny", job.at("/network/mode").textValue());
            assertEquals(0, job.at("/network/maxRequests").intValue());
            assertEquals(30, job.get("timeoutSeconds").intValue());
            assertEquals(32_768, job.get("maxOutputBytes").intValue());
            assertFalse(job.has("attachments") || job.has("workspaceKey") || job.has("collectArtifacts"));
            assertFalse(job.toString().contains(secret));
            assertTrue(new ContractValidator("code-tool-input.v1.schema.json").valid(job.get("input")));
            assertEquals(args, job.at("/input/toolArguments"));
            var bytes = Base64.getDecoder().decode(job.at("/files/0/contentBase64").asText());
            assertEquals(SkillPackagesApi.digest(bytes), job.at("/files/0/sha256").textValue());
            var wrapper = new String(bytes, UTF_8);
            assertTrue(wrapper.contains("/skill/.studio-tool-input.json"));
            assertFalse(wrapper.contains("控制输入"));
            assertEquals(1, slots.availablePermits());
        } finally {
            node.stop(0);
        }
    }

    @Test void malformedOrUnauthorizedJobsNeverDispatch() {
        SkillExecution.Sandbox trap = job -> fail("must not dispatch");
        var runner = new CodeToolRunner(scripts("full"), trap, slots);
        var disabled = new CodeToolRunner(scripts("disabled"), trap, slots);
        assertFalse(disabled.available(actor, "java"));
        assertFalse(runner.available(actor, "shell"));
        assertThrows(Failure.class, () -> disabled.execute(actor, source("node"), args, version, operation));
        assertThrows(Failure.class, () -> runner.execute(actor, source("python"), args, "1-2-3-4-5", operation));
        assertThrows(Failure.class, () -> CodeToolRunner.validate(source("java").put("source", "class Wrong {}")));
        assertThrows(Failure.class, () -> CodeToolRunner.validate(source("python").put("source", "x".repeat(16_385))));
        assertThrows(Failure.class, () -> runner.execute(actor, source("node"),
                args.deepCopy().put("extra", "x".repeat(16_384)), version, operation));
        assertThrows(Failure.class, () -> runner.execute(actor, source("node"),
                args.deepCopy().put("password", "blocked"), version, operation));
        assertTrue(slots.tryAcquire());
        assertEquals("TOOL_SANDBOX_BUSY", assertThrows(Failure.class,
                () -> runner.execute(actor, source("java"), args, version, operation)).getMessage());
    }

    @Test void resultMustBeOneSafeBoundedObject() {
        for (String raw : new String[]{"invalid", "[]", "null", "{}{}", "{\"x\":0,\"x\":1}",
                "{\"nested\":{\"secret\":\"unsafe\"}}", " ".repeat(32_768) + "{}"}) {
            var runner = new CodeToolRunner(scripts("full"), job -> raw, slots);
            assertEquals("TOOL_OUTPUT_INVALID", assertThrows(Failure.class,
                    () -> runner.execute(actor, source("node"), args, version, operation)).getMessage());
            assertEquals(1, slots.availablePermits());
        }
    }

    @Test void onlyAnAttestedScriptErrorIsDefinitive() throws Exception {
        String secret = id();
        var node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        node.createContext("/internal/sandbox/approved-executions", request -> {
            try (request) {
                var job = JSON.readTree(request.getRequestBody());
                int attempt = calls.getAndIncrement();
                var execution = attempt % 2 == 0 ? job.get("executionId").asText() : id();
                var reply = JSON.createObjectNode().put("executionId", execution);
                if (attempt < 2) reply.put("error", "SYNTAX_ERROR").put("line", 2);
                else reply.put("error", "SANDBOX_AT_CAPACITY");
                byte[] body = JSON.writeValueAsBytes(reply);
                request.getResponseHeaders().set("X-Sandbox-Runtime", "runsc");
                request.sendResponseHeaders(attempt < 2 ? 422 : 429, body.length);
                request.getResponseBody().write(body);
            }
        });
        node.start();
        try {
            var client = InternalSkillAccess.client(
                    URI.create("http://127.0.0.1:" + node.getAddress().getPort()), secret, "runsc");
            var runner = new CodeToolRunner(scripts("full"), client, slots);
            for (String error : new String[]{"TOOL_CODE_FAILED", "TOOL_RESULT_UNKNOWN",
                    "TOOL_SANDBOX_BUSY", "TOOL_RESULT_UNKNOWN"})
                assertEquals(error, assertThrows(Failure.class,
                        () -> runner.execute(actor, source("python"), args, version, id())).getMessage());
            assertEquals(4, calls.get());
            assertEquals(1, slots.availablePermits());
        } finally {
            node.stop(0);
        }
    }

    @Test void disconnectDoesNotReplayAndDoesNotLeakRunnerState() {
        var calls = new AtomicInteger();
        var runner = new CodeToolRunner(scripts("full"), job -> {
            calls.incrementAndGet();
            throw new IOException("synthetic private error");
        }, slots);
        assertEquals("TOOL_RESULT_UNKNOWN", assertThrows(Failure.class,
                () -> runner.execute(actor, source("java"), args, version, operation)).getMessage());
        assertEquals(1, calls.get());
        assertEquals(1, slots.availablePermits());
    }
}
