package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.persistence.ConfigurationSecrets;
import io.agentstudio.platform.validation.RequestFields;

import java.util.Base64;
import java.util.List;

/** Freezes a single analysis program for the isolated node. Admission is checked by the caller. */
final class PythonSandboxJob {
    private static final ContractValidator CONTRACT =
            new ContractValidator("agent-python-execution.v1.schema.json");
    private static final int MAX_SOURCE_BYTES = 16_384;
    static String signedSource(JsonNode request) {
        String language = request.path("language").asText("python");
        return (language.equals("python") ? "" : "studio_" + language + "\0") + request.get("code").textValue();
    }

    private PythonSandboxJob() {}

    static void validate(JsonNode request) throws Exception {
        validate(request, false);
    }

    static void validate(JsonNode request, boolean managed) throws Exception {
        if (request == null || !request.isObject()) throw fail(400, "INVALID_PYTHON_EXECUTION");
        ConfigurationSecrets.check(request);
        String code = request.path("code").textValue();
        if (code == null) throw fail(400, "INVALID_PYTHON_CODE");
        if (code.length() > MAX_SOURCE_BYTES || code.getBytes(UTF_8).length > MAX_SOURCE_BYTES)
            throw fail(413, "PYTHON_CODE_TOO_LARGE");
        if (!UTF_8.newEncoder().canEncode(code)
                || code.indexOf('\0') >= 0
                || code.codePoints().allMatch(c -> Character.isWhitespace(c)
                        || Character.isSpaceChar(c) || c == 0xfeff))
            throw fail(400, "INVALID_PYTHON_CODE");
        if (managed) {
            io.agentstudio.platform.persistence.Jdbc.fields(request, "tenantId", "workspaceId", "userId",
                    "officialRuntimeSessionId", "runId", "operationId", "grantId", "requestKey",
                    "code", "approvalId", "memberKey", "step");
            ManagedTurn.Key.from(request);
            if (!ManagedTurn.runtime(request.path("officialRuntimeSessionId").textValue()))
                throw fail(400, "INVALID_PYTHON_EXECUTION");
        } else if (!CONTRACT.valid(request)
                || !io.agentstudio.platform.config.SessionMode.anyScopedId(
                        request.path("officialRuntimeSessionId").textValue()))
            throw fail(400, "INVALID_PYTHON_EXECUTION");
        ScriptSteps.validate(request);
        canonicalId(request.path("operationId").textValue());
        // Java regex end anchors may accept a trailing line break, even for identifiers.
        for (String field : List.of("tenantId", "workspaceId", "userId", "grantId"))
            canonicalId(request.path(field).textValue());
        if (request.has("approvalId")) canonicalId(request.get("approvalId").textValue());
        if (!request.path("requestKey").asText().matches("[A-Za-z0-9_-]{1,64}"))
            throw fail(400, "INVALID_PYTHON_EXECUTION");
    }

    private static void canonicalId(String value) {
        if (value == null || !value.equals(RequestFields.uuid(value)))
            throw fail(400, "INVALID_IDENTIFIER");
    }

    static ObjectNode spec(JsonNode request, JsonNode policy, String memberKey, String executionId)
            throws Exception {
        return spec(request, policy, memberKey, executionId, false);
    }

    static ObjectNode spec(JsonNode request, JsonNode policy, String memberKey, String executionId,
            boolean managed) throws Exception {
        validate(request, managed);
        canonicalId(executionId);
        if (memberKey == null || !memberKey.matches("[A-Za-z0-9_-]{1,64}"))
            throw fail(400, "INVALID_MEMBER_KEY");
        if (policy == null || !policy.isObject()) throw fail(400, "INVALID_SANDBOX_POLICY");
        // The deployment loader and node enforce which pinned image form the runtime may use.
        String image = policy.path("image").asText();
        SkillPackagesApi.validatePolicy(policy, image.startsWith("sha256:"));
        canonicalId(policy.get("id").textValue());
        canonicalId(policy.at("/network/versionId").textValue());
        if (!image.equals(image.strip())
                || !policy.get("tenantId").equals(request.get("tenantId"))
                || !policy.get("workspaceId").equals(request.get("workspaceId"))
                || !"deny".equals(policy.at("/network/mode").textValue())
                || !policy.at("/network/allowedHosts").isEmpty())
            throw fail(400, "INVALID_SANDBOX_POLICY");

        String entrypoint = switch (request.path("language").asText("python")) {
            case "python" -> "main.py";
            case "node" -> "main.cjs";
            case "java" -> "Main.java";
            case "shell" -> "main.sh";
            default -> throw fail(400, "INVALID_SCRIPT_LANGUAGE");
        };
        var job = JSON.createObjectNode()
                .put("schemaVersion", "skill-sandbox/0.1.0")
                .put("executionId", executionId)
                .put("leaseEpoch", 1)
                .put("tenantId", request.get("tenantId").asText())
                .put("workspaceId", request.get("workspaceId").asText())
                .put("ownerUserId", request.get("userId").asText())
                .put("memberKey", memberKey)
                .put("runId", request.get("runId").asText())
                .put("operationId", request.get("operationId").asText())
                .put("resourceVersionId", request.get("grantId").asText())
                .put("environmentVersionId", policy.get("id").asText())
                .put("image", image)
                .put("timeoutSeconds", Math.min(30, policy.get("timeoutSeconds").asInt()))
                .put("maxOutputBytes", Math.min(32_768, policy.get("maxOutputBytes").asInt()))
                .put("entrypoint", entrypoint);
        job.putObject("input");
        ObjectNode network = policy.get("network").deepCopy();
        job.set("network", network.put("maxRequests", 0));

        // Keep the exact UTF-8 bytes covered by the decision, including any final newline.
        byte[] bytes = request.get("code").textValue().getBytes(UTF_8);
        var files = job.putArray("files");
        files.addObject()
                .put("path", entrypoint)
                .put("sha256", SkillPackagesApi.digest(bytes))
                .put("contentBase64", Base64.getEncoder().encodeToString(bytes));
        job.put("packageHash", SkillPackagesApi.packageHash(files));
        return job;
    }
}
