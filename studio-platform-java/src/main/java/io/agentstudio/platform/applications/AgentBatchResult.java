package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.node;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Persist only the legacy assertion result. Never store or expose the gateway event envelope. */
final class AgentBatchResult {
    private AgentBatchResult() {}

    static void apply(ObjectNode item, JsonNode mapping, boolean pending) {
        if (mapping.hasNonNull("runId")) item.set("runId", mapping.get("runId"));
        var result = mapping.path("projection");
        if (result.isObject() && mapping.path("runId").equals(result.get("runId"))) {
            for (var field : List.of("runStatus", "status", "failures", "observedToolNames"))
                if (result.has(field)) item.set(field, result.get(field));
        } else if (pending && !"unknown".equals(mapping.path("phase").asText())) {
            item.put("status", "running");
        } else {
            item.put("status", "unknown").putArray("failures").add("未采集到完整运行记录，未知提交不会自动重投");
        }
    }

    static ObjectNode project(JsonNode test, JsonNode run, JsonNode raw) {
        var out = ConfigurationStore.JSON.createObjectNode();
        var failures = out.putArray("failures");
        out.put("runId", run.path("id").asText()).put("runStatus", run.path("status").asText());
        String status = run.path("status").asText();
        if (!Set.of("succeeded", "failed", "cancelled", "timed_out", "unknown").contains(status))
            return out.put("status", "running");
        if (!status.equals("succeeded")) {
            failures.add("运行状态：" + status);
            return out.put("status", "failed");
        }
        String expected = test.path("expectedText").asText();
        if (!expected.isEmpty() && !run.at("/result/text").asText("").contains(expected))
            failures.add("输出未包含期望文本");
        var tools = new HashSet<String>();
        boolean missingNames = false;
        for (var event : LegacyExecutionProjection.forRun(raw, run.path("id").asText())) {
            if (!EvaluationTarget.isToolCall(event)) continue;
            String name = EvaluationTarget.toolName(event);
            if (name == null) missingNames = true;
            else tools.add(name);
        }
        if (missingNames
                && (!test.path("mustCall").isEmpty() || !test.path("mustNotCall").isEmpty())) {
            AgentTestingApi.unavailable(out, "工具调用名称未完整采集，不能判定工具断言通过");
            return out;
        }
        for (var tool : test.path("mustCall"))
            if (!tools.contains(tool.asText())) failures.add("未调用必需工具：" + tool.asText());
        for (var tool : test.path("mustNotCall"))
            if (tools.contains(tool.asText())) failures.add("调用了禁止工具：" + tool.asText());
        out.putArray("observedToolNames").addAll((ArrayNode) node(new TreeSet<>(tools)));
        return out.put("status", failures.isEmpty() ? "passed" : "failed");
    }
}
