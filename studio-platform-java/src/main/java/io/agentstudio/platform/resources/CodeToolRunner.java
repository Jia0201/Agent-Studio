package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationSecrets;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.validation.RequestFields;

import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

/** One frozen, caller-authorized business function. No user bytecode or scripts run in this JVM. */
public final class CodeToolRunner {
    static final class Busy extends ConfigurationStore.Failure {
        Busy() { super(503, "TOOL_SANDBOX_BUSY"); }
    }

    private static final int MAX_INPUT = 16_384;
    private static final Map<String, String> FILES =
            Map.of("python", "main.py", "node", "main.cjs", "java", "Main.java");
    private static final Pattern MAIN_CLASS = Pattern.compile("\\bclass\\s+Main\\s*\\{");
    private static final Pattern PYTHON_MAIN = Pattern.compile("(?m)^def\\s+main\\s*\\(");
    private static final Pattern NODE_MAIN =
            Pattern.compile("\\b(?:function\\s+main\\s*\\(|(?:const|let|var)\\s+main\\s*=)");
    private static final Pattern JAVA_MAIN = Pattern.compile("\\bmain\\s*\\(");
    private final SkillScripts scripts;
    private final SkillExecution.Sandbox sandbox;
    private final Semaphore slots;

    CodeToolRunner(SkillScripts scripts, SkillExecution.Sandbox sandbox, Semaphore slots) {
        this.scripts = scripts;
        this.sandbox = sandbox;
        this.slots = slots;
    }

    public boolean available(WorkspacePrincipal owner, String language) {
        return language != null && FILES.containsKey(language)
                && !"disabled".equals(scripts.limit("full")) && scripts.program(owner, language) != null;
    }

    public static void validate(JsonNode config) {
        String code = config == null ? null : config.path("source").textValue();
        if (code == null || code.isBlank() || code.indexOf('\0') >= 0 || !UTF_8.newEncoder().canEncode(code))
            throw fail(400, "INVALID_TOOL_SOURCE");
        if (code.getBytes(UTF_8).length > MAX_INPUT) throw fail(413, "TOOL_SOURCE_TOO_LARGE");
        boolean knownEntry = switch (config.path("kind").asText("")) {
            case "java" -> MAIN_CLASS.matcher(code).find() && JAVA_MAIN.matcher(code).find();
            case "python" -> PYTHON_MAIN.matcher(code).find();
            case "node" -> NODE_MAIN.matcher(code).find();
            default -> false;
        };
        if (!knownEntry) throw fail(400, "INVALID_TOOL_SOURCE");
    }

    public JsonNode execute(WorkspacePrincipal owner, JsonNode config, JsonNode arguments,
                            String versionId, String operationId) throws Exception {
        validate(config);
        String language = config.get("kind").textValue();
        if (!available(owner, language)) throw fail(503, "TOOL_SANDBOX_UNAVAILABLE");
        if (arguments == null || !arguments.isObject()) throw fail(400, "INVALID_TOOL_INPUT");
        ConfigurationSecrets.check(arguments);
        if (JSON.writeValueAsBytes(arguments).length > MAX_INPUT) throw fail(413, "TOOL_INPUT_TOO_LARGE");
        var spec = job(owner, config, arguments, versionId, operationId);
        if (!slots.tryAcquire()) throw new Busy();
        JsonNode response;
        try {
            response = sandbox.program(spec);
        } catch (SkillExecution.AtCapacity busy) {
            throw new Busy();
        } catch (Exception uncertain) {
            if (uncertain instanceof InterruptedException) Thread.currentThread().interrupt();
            // A failed exchange cannot prove that the remote program never ran.
            throw fail(409, "TOOL_RESULT_UNKNOWN");
        } finally {
            slots.release();
        }
        if (response == null || !response.isObject()) throw fail(409, "TOOL_RESULT_UNKNOWN");
        if (response.has("error")) throw fail(422, "TOOL_CODE_FAILED");
        String raw = response.path("output").textValue();
        if (response.size() != 1 || raw == null || raw.getBytes(UTF_8).length > spec.get("maxOutputBytes").intValue())
            throw fail(422, "TOOL_OUTPUT_INVALID");
        try {
            JsonNode output = JSON.readerFor(JsonNode.class)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readValue(raw);
            if (!output.isObject()) throw fail(422, "TOOL_OUTPUT_INVALID");
            ConfigurationSecrets.check(output);
            return output;
        } catch (Exception malformed) {
            // Do not expose source lines, stdout or an exception that could contain private data.
            throw fail(422, "TOOL_OUTPUT_INVALID");
        }
    }

    private ObjectNode job(WorkspacePrincipal owner, JsonNode config, JsonNode arguments,
                           String versionId, String operationId) throws Exception {
        for (var id : new String[] {owner.tenantId(), owner.workspaceId(), owner.userId(), versionId, operationId})
            if (id == null || !id.equals(RequestFields.uuid(id))) throw fail(400, "INVALID_IDENTIFIER");
        String language = config.get("kind").textValue();
        JsonNode policy = scripts.program(owner, language);
        SkillPackagesApi.validatePolicy(policy, scripts.local());
        if (!owner.tenantId().equals(policy.path("tenantId").textValue())
                || !owner.workspaceId().equals(policy.path("workspaceId").textValue())
                || !"deny".equals(policy.at("/network/mode").textValue())
                || policy.at("/network/maxRequests").asInt(-1) != 0)
            throw fail(503, "TOOL_SANDBOX_UNAVAILABLE");
        String path = FILES.get(language);
        byte[] bytes = entrypoint(language, config.get("source").textValue()).getBytes(UTF_8);
        var spec = JSON.createObjectNode().put("schemaVersion", "skill-sandbox/0.1.0")
                .put("executionId", UUID.randomUUID().toString()).put("leaseEpoch", 1)
                .put("tenantId", owner.tenantId()).put("workspaceId", owner.workspaceId())
                .put("ownerUserId", owner.userId()).put("operationId", operationId).put("runId", operationId)
                .put("memberKey", "code_tool").put("resourceVersionId", versionId)
                .put("environmentVersionId", policy.get("id").textValue())
                .put("image", policy.get("image").textValue()).put("entrypoint", path)
                .put("timeoutSeconds", Math.min(30, policy.get("timeoutSeconds").intValue()))
                .put("maxOutputBytes", Math.min(32_768, policy.get("maxOutputBytes").intValue()));
        spec.set("network", policy.get("network").deepCopy());
        spec.putObject("input").set("toolArguments", arguments.deepCopy());
        var files = spec.putArray("files");
        files.addObject().put("path", path).put("sha256", SkillPackagesApi.digest(bytes))
                .put("contentBase64", Base64.getEncoder().encodeToString(bytes));
        return spec.put("packageHash", SkillPackagesApi.packageHash(files));
    }

    // Wrappers are constant. JSON data travels separately, never as part of a script or command.
    private static String entrypoint(String language, String code) {
        return switch (language) {
            case "python" -> code + "\n" + """
                    import json as _studio_json
                    with open('/skill/.studio-tool-input.json', encoding='utf-8') as _studio_file:
                        _studio_result = main(_studio_json.load(_studio_file))
                    print(_studio_json.dumps(_studio_result, ensure_ascii=False, allow_nan=False, separators=(',', ':')))
                    """;
            case "node" -> code + "\n" + """
                    ;(async () => {
                      const args = JSON.parse(require('node:fs').readFileSync('/skill/.studio-tool-input.json', 'utf8'));
                      process.stdout.write(JSON.stringify(await main(args)) + '\\n');
                    })().catch(() => { process.exitCode = 1; });
                    """;
            case "java" -> {
                var declaration = MAIN_CLASS.matcher(code);
                if (!declaration.find()) throw fail(400, "INVALID_TOOL_SOURCE");
                String driver = """

                        public static void main(String[] argv) throws Exception {
                            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                            var path = java.nio.file.Path.of("/skill/.studio-tool-input.json");
                            var input = mapper.readTree(java.nio.file.Files.readAllBytes(path));
                            System.out.println(mapper.writeValueAsString(main(input)));
                        }
                        """;
                yield code.substring(0, declaration.end()) + driver + code.substring(declaration.end());
            }
            default -> throw fail(400, "INVALID_TOOL_SOURCE");
        };
    }
}
