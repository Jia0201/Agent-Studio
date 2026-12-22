package io.agentstudio.platform.http;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.List;

class PublicationErrorMessageTest {
    @Test
    void explainsBothWaysToResolveAnUnsupportedTeam() {
        var message =
                PlatformServer.errorMessage("PUBLICATION_LOAD_FAILED_SANDBOX_UNSUPPORTED_TEAM");
        assertTrue(message.contains("多成员"));
        assertTrue(message.contains("返回编排"));
        assertTrue(message.contains("一个成员"));
        assertTrue(message.contains("保存"));
        assertTrue(message.contains("管理员"));
        assertFalse(message.contains("_"));
    }

    @Test
    void publicationErrorsExplainTheNextStepWithoutRepeatingTheInternalCode() {
        for (var code :
                List.of(
                        "PUBLICATION_LOAD_FAILED_SANDBOX_UNSUPPORTED_TEAM_OR_MEMORY",
                        "PUBLICATION_LOAD_FAILED_SANDBOX_UNSUPPORTED_MEMORY",
                        "PUBLICATION_LOAD_FAILED_SANDBOX_UNSUPPORTED_EXECUTION_STRATEGY",
                        "PUBLICATION_LOAD_FAILED_SANDBOX_UNSUPPORTED_MODEL_OR_BUDGET",
                        "PUBLICATION_LOAD_FAILED_SANDBOX_UNSUPPORTED_TOOL_POLICY",
                        "PUBLICATION_LOAD_FAILED_SANDBOX_SCRIPT_DISABLED",
                        "PUBLICATION_LOAD_FAILED_OFFICIAL_SCOPE_NOT_PROVISIONED",
                        "PUBLICATION_LOAD_FAILED_OFFICIAL_LOAD_UNAVAILABLE",
                        "PUBLICATION_LOAD_FAILED_CONFIGURATION_VERSION_MISMATCH",
                        "PUBLICATION_LOAD_FAILED_UNRECOGNIZED_REASON",
                        "PUBLICATION_LOAD_FAILED",
                        "PUBLICATION_LOAD_RECEIPT_INVALID",
                        "PUBLICATION_POINTER_CONFLICT",
                        "PUBLICATION_LOAD_FAILED_AGENT_RUNTIME_UNAVAILABLE",
                        "PUBLICATION_LOAD_FAILED_AGENT_RUNTIME_MISMATCH",
                        "AGENT_RELEASE_NOT_FOUND",
                        "AGENT_DEPLOYMENT_NOT_FOUND")) {
            var message = PlatformServer.errorMessage(code);
            assertFalse(message.contains("_"), code);
            assertTrue(message.contains("请"), code);
        }
    }

    @Test
    void reloadAndConflictMessagesReferToTheCorrectConfiguration() {
        assertTrue(PlatformServer.errorMessage("PUBLICATION_POINTER_CONFLICT").contains("刷新"));
        assertTrue(
                PlatformServer.errorMessage("PUBLICATION_LOAD_FAILED_AGENT_RUNTIME_UNAVAILABLE")
                        .contains("执行底座"));
        assertTrue(
                PlatformServer.errorMessage(
                                "PUBLICATION_LOAD_FAILED_SANDBOX_UNSUPPORTED_EXECUTION_STRATEGY")
                        .contains("自主执行"));
        assertEquals("请登录后继续", PlatformServer.errorMessage("UNAUTHENTICATED"));
    }
}
