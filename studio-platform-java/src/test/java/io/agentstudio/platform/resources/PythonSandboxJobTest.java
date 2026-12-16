package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;

/** Only builds the job envelope. No guest code, storage or node is started. */
class PythonSandboxJobTest {
    private static ObjectNode request() {
        String grant = id();
        return JSON.createObjectNode()
                .put("tenantId", id())
                .put("workspaceId", id())
                .put("userId", id())
                .put("officialRuntimeSessionId", "sbx_" + "a".repeat(32))
                .put("requestKey", "analysis-1")
                .put("runId", grant)
                .put("grantId", grant)
                .put("operationId", grant)
                .put("code", "print(\"分析 ✅\")\r\n");
    }

    private static ObjectNode policy(JsonNode request) {
        var policy = JSON.createObjectNode()
                .put("id", id())
                .put("name", "Synthetic analysis policy")
                .put("tenantId", request.get("tenantId").asText())
                .put("workspaceId", request.get("workspaceId").asText())
                .put("image", "controlled/node@sha256:" + "a".repeat(64))
                .put("timeoutSeconds", 300)
                .put("maxOutputBytes", 65536);
        policy.putObject("network")
                .put("mode", "deny")
                .put("versionId", id())
                .put("maxRequests", 8)
                .put("maxResponseBytes", 1024)
                .putArray("allowedHosts");
        return policy;
    }

    private static void invalid(JsonNode request, int status) {
        var failure = assertThrows(Failure.class, () -> PythonSandboxJob.validate(request));
        assertEquals(status, failure.status);
    }

    @Test
    void validatesScopeAndOneOperationPerGrant() throws Exception {
        PythonSandboxJob.validate(request());
        PythonSandboxJob.validate(request().put("approvalId", id()));
        for (String field : List.of("operationId", "grantId", "runId"))
            invalid(request().put(field, id()), 400);
        invalid(request().put("approvalId", ""), 400);
        invalid(request().put("requestKey", "invalid\n"), 400);
        invalid(request().put("officialRuntimeSessionId", "old_session"), 400);
        invalid(request().put("image", "user-supplied"), 400);
        invalid(request().put("scriptMode", "full"), 400);
        invalid(null, 400);
        var nested = request();
        nested.putArray("attachments").addObject().put("client-Secret", id());
        var failure = assertThrows(Failure.class, () -> PythonSandboxJob.validate(nested));
        assertEquals("USE_CREDENTIAL_REFERENCE", failure.getMessage());
    }

    @Test
    void limitsUtf8BytesWithoutReplacingInvalidUnicode() throws Exception {
        String exact = "🙂".repeat(4096);
        PythonSandboxJob.validate(request().put("code", exact));
        invalid(request().put("code", exact + "\n"), 413);
        invalid(request().put("code", "x".repeat(16385)), 413);
        for (String value : List.of("", "\n \t", "\u3000", "\u00a0", "x\0y", "\ud800", "x\udc00"))
            invalid(request().put("code", value), 400);
        invalid(request().put("code", false), 400);
    }

    @Test
    void freezesOneSourceFileAndOnlyNodeFields() throws Exception {
        var request = request().put("approvalId", id());
        var policy = policy(request);
        String execution = id();
        var spec = PythonSandboxJob.spec(request, policy, "main", execution);
        assertEquals("skill-sandbox/0.1.0", spec.path("schemaVersion").asText());
        assertEquals(execution, spec.path("executionId").asText());
        assertEquals(1, spec.path("leaseEpoch").asInt());
        for (String field : List.of("runId", "operationId", "tenantId", "workspaceId"))
            assertEquals(request.get(field), spec.get(field));
        assertEquals(request.get("userId"), spec.get("ownerUserId"));
        assertEquals(request.get("grantId"), spec.get("resourceVersionId"));
        assertEquals(policy.get("id"), spec.get("environmentVersionId"));
        assertEquals(policy.get("image"), spec.get("image"));
        assertEquals("main", spec.path("memberKey").asText());
        assertEquals("main.py", spec.path("entrypoint").asText());
        assertEquals(JSON.createObjectNode(), spec.get("input"));
        assertEquals(1, spec.path("files").size());
        assertEquals("main.py", spec.at("/files/0/path").asText());
        assertArrayEquals(request.get("code").asText().getBytes(UTF_8),
                Base64.getDecoder().decode(spec.at("/files/0/contentBase64").asText()));
        // Independently computed against the node's compact, sorted file inventory.
        assertEquals("2a184d79abcf56ccd0b3d632d401bc9e79a96bb793b892ea1adc80af67a39fc1",
                spec.at("/files/0/sha256").asText());
        assertEquals("4c26c4f194f229df6182316970c25a3ee2a5e682dcd998705b4897d5538c4056",
                spec.path("packageHash").asText());
        assertEquals(30, spec.get("timeoutSeconds").asInt());
        assertEquals(32768, spec.get("maxOutputBytes").asInt());
        assertEquals(19, spec.size());
        assertEquals(8, policy.at("/network/maxRequests").asInt());
        policy.withObject("/network").put("mode", "approved_https");
        assertEquals("deny", spec.at("/network/mode").asText());
        assertEquals(0, spec.at("/network/maxRequests").asInt());
        assertEquals(JSON.createArrayNode(), spec.at("/network/allowedHosts"));
    }

    @Test
    void respectsStricterLimitsAndLocalNodeImageFormat() throws Exception {
        var request = request();
        var policy = policy(request).put("timeoutSeconds", 5).put("maxOutputBytes", 1024)
                .put("image", "sha256:" + "b".repeat(64));
        var spec = PythonSandboxJob.spec(request, policy, "main", id());
        assertEquals(5, spec.get("timeoutSeconds").asInt());
        assertEquals(1024, spec.get("maxOutputBytes").asInt());
        assertEquals(policy.get("image"), spec.get("image"));
    }

    @Test
    void rejectsMismatchedOrUnsafePoliciesBeforePackaging() {
        var request = request();
        var online = policy(request);
        online.withObject("/network").put("mode", "approved_https");
        var hosts = policy(request);
        hosts.withArray("/network/allowedHosts").add("test.example");
        for (var policy : List.of(online, hosts, policy(request).put("tenantId", id()),
                policy(request).put("workspaceId", id()), policy(request).put("timeoutSeconds", 0),
                policy(request).put("maxOutputBytes", 0), policy(request).put("image", "unpinned")))
            assertThrows(Failure.class, () -> PythonSandboxJob.spec(request, policy, "main", id()));
        var policy = policy(request);
        assertThrows(Failure.class, () -> PythonSandboxJob.spec(request, policy, "../main", id()));
        assertThrows(Failure.class, () -> PythonSandboxJob.spec(request, policy, "main", "invalid"));
        request.put("code", "");
        assertThrows(Failure.class, () -> PythonSandboxJob.spec(request, policy, "main", id()));
    }
}
