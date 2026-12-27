package io.agentstudio.platform.channels;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Only fixed public categories are allowed past the workbench trust boundary. */
final class ExecutionFailureView {
    private ExecutionFailureView() {}

    static void project(JsonNode run, ObjectNode out) {
        if (!"failed".equals(run.path("status").asText())) return;
        String code = run.path("errorCode").asText("");
        String reason = switch (code) {
            case "RUNTIME_APPROVAL_TIMEOUT" -> "approval_timeout";
            case "TEAM_EXECUTION_TIMEOUT" -> "timeout";
            case "RUNTIME_LOOP_STALLED", "RUNTIME_BUDGET_EXHAUSTED", "RUNTIME_MEMBER_LIMIT" -> "stalled";
            case "RUNTIME_TOOL_TIMEOUT", "RUNTIME_TOOL_UNKNOWN", "RUNTIME_RUN_INTERRUPTED",
                    "MODEL_RESPONSE_UNAVAILABLE_OUTCOME_UNKNOWN" -> "unconfirmed";
            case "RUNTIME_ACCEPTANCE_FAILED" -> "incomplete";
            case "RUNTIME_CONTEXT_LIMIT" -> "context";
            default -> code.startsWith("MODEL_RESPONSE_UNAVAILABLE_") ? "model" : "";
        };
        if (!reason.isEmpty()) out.put("failureReason", reason);
    }

    static String message(JsonNode run) {
        return switch (run.path("failureReason").asText("")) {
            case "approval_timeout" -> "等待审批超时，本次脚本未执行。请重新发起请求并及时确认。";
            case "timeout" -> "本轮等待超时，请先核对已执行的步骤。";
            case "stalled" -> "任务未能继续，请核对现有结果或补充条件。";
            case "unconfirmed" -> "执行结果尚未确认，请先查询操作记录，避免重复提交。";
            case "incomplete" -> "交付条件尚未满足，请核对任务结果。";
            case "context" -> "会话已达到上下文限制，请在新会话中继续。";
            case "model" -> "模型暂时未能完成回复，请核对已执行的步骤后再试。";
            default -> "运行未成功，请在平台查看记录";
        };
    }
}
