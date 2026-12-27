package io.agentstudio.platform.parameters;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.*;

/** Parameter resolution, not model execution. Mirrors the language-neutral parameter contracts. */
public final class ModelParameters {
    private static final Set<String> AGENT_KEYS =
            Set.of("temperature", "top_p", "top_k", "max_tokens", "topP", "maxTokens");
    private static final io.agentstudio.contracts.ContractValidator parametersContract =
            new io.agentstudio.contracts.ContractValidator("legacy-parameters.schema.json");
    static final JsonNode metadata;

    static {
        try (var in = ModelParameters.class.getResourceAsStream("/parameter-metadata.json")) {
            metadata = ConfigurationStore.JSON.readTree(in);
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static boolean valid(JsonNode parameters) {
        return parametersContract.valid(parameters);
    }

    public static ArrayNode definitions(JsonNode model, String operation) {
        var definitions = configuredDefinitions(model, operation);
        // A route change can leave an older Chat contract and personal defaults on the deployment.
        if ("chat".equals(operation)
                && "openai-responses".equals(model.at("/config/endpointConfig/chat/adapter").asText())) {
            for (var item : definitions)
                if (item instanceof ObjectNode field && "top_k".equals(field.path("key").asText()))
                    field.put("support", "unsupported");
        }
        return definitions;
    }

    private static ArrayNode configuredDefinitions(JsonNode model, String operation) {
        var config = model.path("config");
        boolean supported = false;
        for (var op : config.path("capabilities").path("operations"))
            if (op.asText().equals(operation)) supported = true;
        if (!supported) throw fail(400, "OPERATION_UNSUPPORTED");
        var out = ConfigurationStore.JSON.createArrayNode();
        var published = model.path("parameterContracts").path(operation).path("definitions");
        if (published.isArray()) return published.deepCopy();
        Set<String> keys = new HashSet<>();
        config.path("capabilities").path("parameters").forEach(v -> keys.add(v.asText()));
        if ("chat".equals(operation) && keys.isEmpty() && !model.path("parameterContracts").has("chat"))
            return CatalogChatParameters.legacyDefinitions(model);
        for (var item : metadata.path(operation))
            if (keys.contains(item.path("key").asText())) {
                ObjectNode d = item.deepCopy();
                d.put(
                        "definitionVersion",
                        model.path("definitionVersion").asLong(model.path("revision").asLong()));
                String key = d.path("key").asText();
                if (config.path("parameters").has(key)) {
                    d.put("platformDefaultMode", "custom");
                    d.set("platformDefaultValue", config.path("parameters").get(key));
                }
                out.add(d);
            }
        return out;
    }

    public record Resolved(ObjectNode parameters, ArrayNode omitted, long version) {}

    /** A stored preference can outlive the model version that originally accepted it. */
    public static ObjectNode activeDefaults(ArrayNode definitions, JsonNode personal) {
        var active = ConfigurationStore.JSON.createObjectNode();
        for (var d : definitions) {
            String key = d.path("key").asText();
            if (personal.has(key) && available(d)) active.set(key, personal.get(key));
        }
        return active;
    }

    private static boolean available(JsonNode d) {
        return "supported".equals(d.path("support").asText()) && !d.hasNonNull("disabledReason");
    }

    public static final class MemberFailure extends ConfigurationStore.Failure {
        private final int number;
        private final String label;

        private MemberFailure(int number, String key, String code) {
            super(400, code);
            this.number = number;
            // Only labels owned by the server may appear in a client-visible error.
            this.label = switch (key) {
                case "temperature" -> "温度";
                case "top_p", "topP" -> "Top P";
                case "top_k" -> "Top K";
                case "maxInputTokens" -> "最大输入 Token";
                case "max_tokens", "maxTokens" -> "最大输出 Token";
                case "thinking_mode" -> "思考模式";
                case "reasoning_effort" -> "思考强度";
                case "tools" -> "工具定义";
                default -> "模型参数";
            };
        }

        public int memberIndex() {
            return number - 1;
        }

        public String parameterLabel() {
            return label;
        }

        public String guidance() {
            String problem = switch (getMessage()) {
                case "PARAMETER_UNSUPPORTED" -> "不受当前模型支持";
                case "PARAMETER_DISABLED" -> "在当前模型设置下不可用";
                case "PARAMETER_RANGE" -> "超出允许范围";
                case "PARAMETER_STEP" -> "不符合允许的步长";
                case "PARAMETER_TYPE" -> "类型不正确";
                default -> "无法用于当前智能体";
            };
            return "第 " + number + " 位成员的「" + label + "」" + problem
                    + "。请在高级设置中修改该项或恢复默认。";
        }
    }

    /** Convert explicitly supplied native parameters to the workbench's override format. */
    public static ObjectNode customSettings(JsonNode parameters) {
        var settings = ConfigurationStore.JSON.createObjectNode();
        parameters.fields().forEachRemaining(entry ->
                settings.putObject(entry.getKey()).put("mode", "custom").set("value", entry.getValue()));
        return settings;
    }

    /** Input is a per-member budget, independent of provider sampling and output parameters. */
    public static void validateInputLimit(JsonNode member, JsonNode config, int number) {
        var limit = member.path("maxInputTokens");
        if (limit.isMissingNode()) return;
        if (!limit.isIntegralNumber())
            throw new MemberFailure(number, "maxInputTokens", "PARAMETER_TYPE");
        var window = config.path("contextWindow");
        if (!limit.canConvertToInt() || limit.intValue() < 1
                || (window.isIntegralNumber() && window.longValue() > 0 && limit.intValue() > window.longValue()))
            throw new MemberFailure(number, "maxInputTokens", "PARAMETER_RANGE");
    }

    /** Native definitions can arrive without the editor's parameter resolution step. */
    public static void validateFrozenMember(JsonNode member, JsonNode model, int number) {
        validateInputLimit(member, model.path("config"), number);
        var topK = member.at("/parameters/top_k");
        if (topK.isMissingNode()) return;
        for (var definition : definitions(model, "chat")) {
            if (!"top_k".equals(definition.path("key").asText())) continue;
            try {
                validate(definition, topK);
            } catch (ConfigurationStore.Failure invalid) {
                throw new MemberFailure(number, "top_k", invalid.getMessage());
            }
            return;
        }
        throw new MemberFailure(number, "top_k", "PARAMETER_UNSUPPORTED");
    }

    /** Personal playground defaults are not overrides. Only inherit options the agent can send. */
    public static ObjectNode forMember(JsonNode model, JsonNode overrides, int number) {
        var definitions = definitions(model, "chat");
        var byKey = new HashMap<String, JsonNode>();
        for (var d : definitions) byKey.put(d.path("key").asText(), d);
        var settings = activeDefaults(definitions, model.at("/personalDefaults/chat"));
        for (var fields = overrides.fields(); fields.hasNext(); ) {
            var entry = fields.next();
            String key = entry.getKey();
            var definition = byKey.get(key);
            String mode = entry.getValue().path("mode").asText();
            if ("inherit".equals(mode)) continue;
            if (definition == null || !available(definition) || !AGENT_KEYS.contains(key)) {
                if ("provider-default".equals(mode)) continue;
                if (definition == null || !"supported".equals(definition.path("support").asText()))
                    throw new MemberFailure(number, key, "PARAMETER_UNSUPPORTED");
                if (definition.hasNonNull("disabledReason"))
                    throw new MemberFailure(number, key, "PARAMETER_DISABLED");
                throw new MemberFailure(number, key,
                        "AGENT_PARAMETER_NOT_MIGRATED_" + key.toUpperCase(Locale.ROOT));
            }
            settings.set(key, entry.getValue());
        }
        var parameters = resolve(definitions, settings, number).parameters();
        if (parameters.has("topP")) parameters.set("top_p", parameters.remove("topP"));
        if (parameters.has("maxTokens")) parameters.set("max_tokens", parameters.remove("maxTokens"));
        return parameters;
    }

    public static Resolved resolve(ArrayNode definitions, JsonNode defaults) {
        return resolve(definitions, defaults, 0);
    }

    private static Resolved resolve(ArrayNode definitions, JsonNode defaults, int memberNumber) {
        var settings = ConfigurationStore.JSON.createObjectNode();
        var parameters = ConfigurationStore.JSON.createObjectNode();
        var omitted = ConfigurationStore.JSON.createArrayNode();
        long version = 0;
        for (var d : definitions) {
            String key = d.path("key").asText();
            version = Math.max(version, d.path("definitionVersion").asLong());
            var v = ConfigurationStore.JSON.createObjectNode().put("mode", "provider-default");
            if (available(d)) {
                v.put("mode", d.path("platformDefaultMode").asText("provider-default"));
                if (d.has("platformDefaultValue")) v.set("value", d.get("platformDefaultValue"));
            }
            if (defaults.has(key) && !defaults.path(key).path("mode").asText().equals("inherit"))
                v = (ObjectNode) defaults.get(key).deepCopy();
            // Match mode-dependent controls even when the provider selects the mode.
            // The second pass still omits this key from the outgoing request.
            if ("provider-default".equals(v.path("mode").asText()) && d.has("providerDefaultValue"))
                v.set("value", d.get("providerDefaultValue"));
            settings.set(key, v);
        }
        defaults.fieldNames()
                .forEachRemaining(
                        k -> {
                            if (!settings.has(k)) throw fail(400, "PARAMETER_UNSUPPORTED");
                        });
        for (var d : definitions) {
            String key = d.path("key").asText();
            // Keep the full settings above for cross-parameter rules such as disabledWhen.
            if (memberNumber > 0 && !AGENT_KEYS.contains(key)) continue;
            var setting = settings.path(key);
            String mode = setting.path("mode").asText();
            if (mode.equals("provider-default")) {
                omitted.add(key);
                continue;
            }
            if (!mode.equals("custom")) throw fail(400, "INVALID_PARAMETER_MODE");
            try {
                for (var condition : d.path("disabledWhen")) {
                    var other = settings.path(condition.path("key").asText());
                    if (other.has("value") && other.path("value").equals(condition.path("equals")))
                        throw fail(400, "PARAMETER_DISABLED");
                }
                validate(d, setting.path("value"));
            } catch (ConfigurationStore.Failure invalid) {
                if (memberNumber == 0) throw invalid;
                throw new MemberFailure(memberNumber, key, invalid.getMessage());
            }
            if (key.equals("system") && setting.path("value").asText().isEmpty()) omitted.add(key);
            else parameters.set(key, setting.get("value"));
        }
        if (!parametersContract.valid(parameters)) throw fail(400, "INVALID_PARAMETER_VALUE");
        return new Resolved(parameters, omitted, version);
    }

    static void validate(JsonNode d, JsonNode v) {
        if (!d.path("support").asText().equals("supported"))
            throw fail(400, "PARAMETER_UNSUPPORTED");
        if (d.hasNonNull("disabledReason")) throw fail(400, "PARAMETER_DISABLED");
        String type = d.path("type").asText();
        if (type.equals("number") || type.equals("integer")) {
            if (!v.isNumber()
                    || !Double.isFinite(v.asDouble())
                    || type.equals("integer") && v.asDouble() != Math.rint(v.asDouble()))
                throw fail(400, "PARAMETER_TYPE");
            double n = v.asDouble();
            if (d.has("min")
                            && (d.path("exclusiveMin").asBoolean()
                                    ? n <= d.path("min").asDouble()
                                    : n < d.path("min").asDouble())
                    || d.has("max")
                            && (d.path("exclusiveMax").asBoolean()
                                    ? n >= d.path("max").asDouble()
                                    : n > d.path("max").asDouble()))
                throw fail(400, "PARAMETER_RANGE");
            if (d.has("step")) {
                double steps = (n - d.path("min").asDouble()) / d.path("step").asDouble();
                if (Math.abs(steps - Math.rint(steps)) > 1e-8) throw fail(400, "PARAMETER_STEP");
            }
        }
        if (type.equals("string")
                        && (!v.isTextual()
                                || d.has("maxLength")
                                        && v.asText().length() > d.path("maxLength").asInt())
                || type.equals("boolean") && !v.isBoolean()) throw fail(400, "PARAMETER_TYPE");
        if (type.equals("enum")) {
            boolean found = false;
            for (var option : d.path("options")) if (option.equals(v)) found = true;
            if (!found) throw fail(400, "PARAMETER_RANGE");
        }
    }
}
