package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

final class ExecutionFailureViewTest {
    @Test void onlyKnownPublicFailureCategoriesCrossBothBoundaries() {
        var run = JSON.createObjectNode().put("status","failed").put("errorCode","RUNTIME_TOOL_UNKNOWN")
                .put("safeMessage","upstream internal detail");
        var mobile = GrantedExperienceExecution.safeRun(run);
        assertEquals("unconfirmed", mobile.path("failureReason").asText());
        assertFalse(mobile.toString().contains("internal detail"));
        var external = ExternalAgentApi.terminal("session", "run", mobile);
        assertEquals("RUN_FAILED", external.path("code").asText());
        assertTrue(external.path("message").asText().contains("避免重复提交"));
        assertFalse(external.toString().contains("RUNTIME_TOOL_UNKNOWN"));
        run.put("errorCode", "RUNTIME_APPROVAL_TIMEOUT");
        var expired = GrantedExperienceExecution.safeRun(run);
        assertEquals("approval_timeout", expired.path("failureReason").asText());
        assertTrue(ExecutionFailureView.message(expired).contains("本次脚本未执行"));
        run.put("status", "running");
        assertFalse(GrantedExperienceExecution.safeRun(run).has("failureReason"));
        run.put("status", "failed");
        run.put("errorCode", "random");
        assertFalse(GrantedExperienceExecution.safeRun(run).has("failureReason"));
    }
}
