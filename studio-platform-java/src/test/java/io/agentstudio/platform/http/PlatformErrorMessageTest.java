package io.agentstudio.platform.http;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.List;

class PlatformErrorMessageTest {
    @Test
    void publicFallbackNeverIncludesTechnicalDetails() {
        for (var code : List.of(
                "INVALID_EXPERIENCE_QUERY",
                "API_NOT_MIGRATED",
                "OFFICIAL_SERVICE_NOT_CONFIGURED",
                "PLATFORM_UNAVAILABLE",
                "PLATFORM_BUSY",
                "MODEL_HTTP_502",
                "UNRECOGNIZED_SERVICE_ERROR")) {
            assertEquals("服务暂时不可用，请稍后再试～", PlatformServer.errorMessage(code), code);
        }
    }

    @Test
    void wireCodeIsUnchangedEvenWhenPublicMessagesAreShared() {
        var body = PlatformServer.errorBody(400, "INVALID_EXPERIENCE_QUERY");
        assertEquals("INVALID_EXPERIENCE_QUERY", body.path("code").asText());
        assertEquals("INVALID_EXPERIENCE_QUERY", body.path("error").asText());
        assertEquals("服务暂时不可用，请稍后再试～", body.path("message").asText());
        assertEquals(3, body.size());
    }

    @Test
    void newPermissionAndThrottlingCodesStillHaveActionableFallbacks() {
        assertTrue(PlatformServer.errorBody(401, "AUTH_REQUIRED").path("message").asText().contains("身份"));
        assertTrue(PlatformServer.errorBody(403, "POLICY_REJECTED").path("message").asText().contains("权限"));
        assertTrue(PlatformServer.errorBody(429, "QUOTA_EXHAUSTED").path("message").asText().contains("频繁"));
        assertTrue(PlatformServer.errorBody(502, "TOOL_RESULT_UNKNOWN").path("message").asText().contains("避免重复"));
    }

    @Test
    void actionableFailuresStillExplainWhatToDo() {
        assertTrue(PlatformServer.errorMessage("RATE_LIMITED").contains("频繁"));
        assertTrue(PlatformServer.errorMessage("RESOURCE_VERSION_CONFLICT").contains("刷新"));
        assertTrue(PlatformServer.errorMessage("DELIVERY_RESULT_UNKNOWN").contains("核对"));
        assertTrue(PlatformServer.errorMessage("CANCEL_RESULT_UNKNOWN").contains("查看运行状态"));
        assertTrue(PlatformServer.errorMessage("WORKSPACE_FORBIDDEN").contains("权限"));
        assertTrue(PlatformServer.errorMessage("BUILDER_DELIVERY_RESULT_UNKNOWN").contains("核对"));
    }
}
