package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.error.EvalApiException;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Ecosystem import/export bridge for Promptfoo YAML, Google ADK .evalset.json, and Studio JSON.
 * Defensive rule: SnakeYAML strictly uses SafeConstructor + LoaderOptions limits to block
 * arbitrary Java gadget deserialization and YAML bomb (billion laughs) attacks.
 */
public final class SuiteImporter {
    private static final ObjectMapper JSON = new ObjectMapper();

    private SuiteImporter() {}

    public static ObjectNode parseImport(
            String applicationId, String format, String content, String suiteNameOverride) {
        if (content == null || content.isBlank()) {
            throw new EvalApiException(400, "Import content cannot be empty");
        }
        String fmt = format == null ? "studio_json" : format.trim().toLowerCase(Locale.ROOT);
        return switch (fmt) {
            case "promptfoo_yaml" -> parsePromptfooYaml(applicationId, content, suiteNameOverride);
            case "adk_evalset" -> parseAdkEvalset(applicationId, content, suiteNameOverride);
            case "studio_json" -> parseStudioJson(applicationId, content, suiteNameOverride);
            default -> throw new EvalApiException(400, "Unsupported import format: " + fmt);
        };
    }

    public static String exportPromptfooYaml(ObjectNode suite) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("description", suite.path("name").asText("Studio Eval Suite"));
        doc.put("prompts", List.of("{{input}}"));
        List<Map<String, Object>> tests = new ArrayList<>();
        for (JsonNode c : suite.path("cases")) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("description", c.path("name").asText(c.path("id").asText("case")));
            t.put("vars", Map.of("input", c.path("input").asText("")));
            List<Map<String, Object>> asserts = new ArrayList<>();
            String expected = c.path("expected_text").asText("");
            if (!expected.isBlank()) {
                asserts.add(Map.of("type", "contains", "value", expected));
            }
            for (JsonNode r : c.path("rubrics")) {
                if (r.isTextual() && !r.asText().isBlank()) {
                    asserts.add(Map.of("type", "llm-rubric", "value", r.asText()));
                }
            }
            t.put("assert", asserts);
            tests.add(t);
        }
        doc.put("tests", tests);

        DumperOptions opts = new DumperOptions();
        opts.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        opts.setPrettyFlow(true);
        Yaml yaml = new Yaml(opts);
        return yaml.dump(doc);
    }

    private static ObjectNode parsePromptfooYaml(
            String applicationId, String content, String suiteNameOverride) {
        LoaderOptions loaderOpts = new LoaderOptions();
        loaderOpts.setAllowDuplicateKeys(false);
        loaderOpts.setMaxAliasesForCollections(25);
        loaderOpts.setCodePointLimit(2 * 1024 * 1024);
        loaderOpts.setNestingDepthLimit(25);

        Object parsed;
        try {
            Yaml safeYaml = new Yaml(new SafeConstructor(loaderOpts));
            parsed = safeYaml.load(content);
        } catch (Exception e) {
            throw new EvalApiException(400, "Invalid or unsafe YAML payload");
        }
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new EvalApiException(400, "Promptfoo YAML root must be a mapping");
        }

        JsonNode root = JSON.valueToTree(map);
        ObjectNode suite = JSON.createObjectNode();
        suite.put("application_id", applicationId);
        String name =
                (suiteNameOverride != null && !suiteNameOverride.isBlank())
                        ? suiteNameOverride.trim()
                        : root.path("description").asText("Promptfoo Imported Suite");
        suite.put("name", name);
        suite.put("description", "Imported from Promptfoo YAML");
        suite.set("default_graders", JSON.createArrayNode());

        ArrayNode cases = JSON.createArrayNode();
        int idx = 1;
        for (JsonNode t : root.path("tests")) {
            if (!t.isObject()) continue;
            ObjectNode c = JSON.createObjectNode();
            c.put("id", "pf-case-" + idx);
            c.put("name", t.path("description").asText("Promptfoo Case " + idx));
            JsonNode vars = t.path("vars");
            String input = vars.has("input") ? vars.path("input").asText("") : vars.toString();
            c.put("input", input);
            String expected = "";
            ArrayNode rubrics = JSON.createArrayNode();
            ArrayNode caseGraders = JSON.createArrayNode();
            for (JsonNode a : t.path("assert")) {
                String atype = a.path("type").asText("").toLowerCase(Locale.ROOT);
                String aval = a.path("value").asText("");
                if (atype.equals("contains") || atype.equals("icontains")) {
                    if (expected.isEmpty()) expected = aval;
                    ObjectNode g = JSON.createObjectNode();
                    g.put("name", "contains");
                    g.put("type", "contains");
                    g.put("threshold", 1.0);
                    g.set("params", JSON.createObjectNode().put("substring", aval));
                    caseGraders.add(g);
                } else if (atype.equals("equals")) {
                    expected = aval;
                    ObjectNode g = JSON.createObjectNode();
                    g.put("name", "exact_match");
                    g.put("type", "exact_match");
                    g.put("threshold", 1.0);
                    caseGraders.add(g);
                } else if (atype.equals("regex")) {
                    ObjectNode g = JSON.createObjectNode();
                    g.put("name", "regex");
                    g.put("type", "regex");
                    g.put("threshold", 1.0);
                    g.set("params", JSON.createObjectNode().put("pattern", aval));
                    caseGraders.add(g);
                } else if (atype.equals("llm-rubric") || atype.equals("factuality")) {
                    rubrics.add(aval);
                }
            }
            c.put("expected_text", expected);
            c.set("must_call", JSON.createArrayNode());
            c.set("must_not_call", JSON.createArrayNode());
            c.set("expected_trajectory", JSON.createArrayNode());
            c.put("trajectory_match_mode", "IN_ORDER");
            c.set("expected_outcome", JSON.createObjectNode());
            c.set("rubrics", rubrics);
            if (!caseGraders.isEmpty()) c.set("graders", caseGraders);
            cases.add(c);
            idx++;
        }
        suite.set("cases", cases);
        return suite;
    }

    private static ObjectNode parseAdkEvalset(
            String applicationId, String content, String suiteNameOverride) {
        JsonNode root;
        try {
            root = JSON.readTree(content);
        } catch (Exception e) {
            throw new EvalApiException(400, "Invalid ADK evalset JSON");
        }
        ObjectNode suite = JSON.createObjectNode();
        suite.put("application_id", applicationId);
        String name =
                (suiteNameOverride != null && !suiteNameOverride.isBlank())
                        ? suiteNameOverride.trim()
                        : root.path("name").asText(root.path("eval_set_id").asText("ADK Imported Evalset"));
        suite.put("name", name);
        suite.put("description", "Imported from Google ADK .evalset.json");
        suite.set("default_graders", JSON.createArrayNode());

        ArrayNode cases = JSON.createArrayNode();
        JsonNode evalCases = root.has("eval_cases") ? root.get("eval_cases") : root;
        int idx = 1;
        if (evalCases.isArray()) {
            for (JsonNode ec : evalCases) {
                ObjectNode c = JSON.createObjectNode();
                c.put("id", ec.path("eval_id").asText("adk-case-" + idx));
                c.put("name", ec.path("name").asText("ADK Case " + idx));
                JsonNode conv = ec.path("conversation").path(0);
                String userText =
                        conv.path("user_content").path("parts").path(0).path("text").asText(ec.path("input").asText(""));
                String expectedText =
                        conv.path("final_response").path("parts").path(0).path("text").asText(ec.path("expected_text").asText(""));
                c.put("input", userText);
                c.put("expected_text", expectedText);

                ArrayNode mustCall = JSON.createArrayNode();
                ArrayNode traj = JSON.createArrayNode();
                for (JsonNode tu : conv.path("intermediate_data").path("tool_uses")) {
                    String tname = tu.path("name").asText("");
                    if (!tname.isBlank()) {
                        mustCall.add(tname);
                        ObjectNode step = JSON.createObjectNode();
                        step.put("name", tname);
                        if (tu.has("args") && tu.get("args").isObject()) {
                            step.set("args_subset", tu.get("args"));
                        }
                        traj.add(step);
                    }
                }
                c.set("must_call", mustCall);
                c.set("must_not_call", JSON.createArrayNode());
                c.set("expected_trajectory", traj);
                c.put("trajectory_match_mode", "IN_ORDER");
                c.set("expected_outcome", JSON.createObjectNode());
                c.set("rubrics", JSON.createArrayNode());
                cases.add(c);
                idx++;
            }
        }
        suite.set("cases", cases);
        return suite;
    }

    private static ObjectNode parseStudioJson(
            String applicationId, String content, String suiteNameOverride) {
        JsonNode root;
        try {
            root = JSON.readTree(content);
        } catch (Exception e) {
            throw new EvalApiException(400, "Invalid Studio JSON payload");
        }
        if (!root.isObject()) {
            throw new EvalApiException(400, "Studio JSON payload must be an object");
        }
        ObjectNode out = ((ObjectNode) root).deepCopy();
        out.put("application_id", applicationId);
        if (suiteNameOverride != null && !suiteNameOverride.isBlank()) {
            out.put("name", suiteNameOverride.trim());
        } else if (out.path("name").asText("").isBlank()) {
            out.put("name", "Imported Studio Suite");
        }
        return out;
    }
}
