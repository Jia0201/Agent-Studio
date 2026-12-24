package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.execution.SandboxSettingsApi;
import io.agentstudio.platform.execution.SandboxStatus;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SandboxSettingsApiTest {
    private static String id() { return UUID.randomUUID().toString(); }
    private static Accounts.Actor account(boolean admin, String role) {
        return new Accounts.Actor(id(), id(), id(), role, "member", admin, "", "", "", "");
    }

    @Test void onlyPlatformAdminsInTheirCurrentWorkspaceCanRead() {
        var admin = account(true, "member");
        assertEquals(admin.principal(), SandboxSettingsApi.authorize(admin, "GET", null));
        assertEquals(403, assertThrows(Failure.class, () ->
                SandboxSettingsApi.authorize(account(false, "admin"), "GET", null)).status);
        assertEquals(403, assertThrows(Failure.class, () ->
                SandboxSettingsApi.authorize(account(true, "removed"), "GET", null)).status);
        assertEquals(405, assertThrows(Failure.class, () ->
                SandboxSettingsApi.authorize(admin, "PUT", null)).status);
        assertEquals(400, assertThrows(Failure.class, () ->
                SandboxSettingsApi.authorize(admin, "GET", "workspaceId=other")).status);
    }

    @Test void policyNamesAndLimitsAreWorkspaceScopedAndContainNoCredentialsOrGrants() {
        var actor = account(true, "admin");
        var config = JSON.createObjectNode();
        var rules = config.putArray("policies");
        for (var workspace : java.util.List.of(actor.spaceId(), id())) {
            var rule = rules.addObject().put("id", id()).put("tenantId", actor.tenantId()).put("workspaceId", workspace)
                    .put("name", workspace.equals(actor.spaceId()) ? "Offline" : "Hidden")
                    .put("image", "private/image@sha256:" + "3".repeat(64))
                    .put("timeoutSeconds", 15).put("maxOutputBytes", 32768);
            rule.putObject("network").put("mode", "deny").put("versionId", id()).put("maxRequests", 0)
                    .put("maxResponseBytes", 1024).putArray("allowedHosts");
        }
        var api = new SandboxSettingsApi(SessionMode.EXECUTION, null, new SkillScripts(config));
        var result = api.settings(actor.principal(), new SandboxStatus("execution", true, true));
        assertEquals("execution", result.get("effectiveMode").asText());
        assertTrue(result.get("gatewayScripts").booleanValue());
        assertEquals(1, result.path("policies").size());
        assertEquals(JSON.createObjectNode().put("name", "Offline").put("network", "deny")
                .put("timeoutSeconds", 15).put("maxOutputBytes", 32768), result.at("/policies/0"));
        assertFalse(result.toString().contains(actor.tenantId()));
    }

    @Test void missingOrMismatchedGatewayNeverClaimsAConfiguredPolicyIsActive() {
        var owner = account(true, "member").principal();
        var api = new SandboxSettingsApi(SessionMode.REQUIRED, null, null);
        var offline = api.settings(owner, null);
        assertEquals("required", offline.get("configuredMode").asText());
        assertTrue(offline.get("gatewayMode").isNull());
        assertTrue(offline.get("effectiveMode").isNull());
        assertTrue(offline.get("gatewayScripts").isNull());
        var stale = api.settings(owner, new SandboxStatus("execution", true, true));
        assertEquals("execution", stale.get("gatewayMode").asText());
        assertTrue(stale.get("effectiveMode").isNull());
        var direct = new SandboxSettingsApi(SessionMode.OFF, null, null)
                .settings(owner, new SandboxStatus("off", true, false));
        assertEquals("off", direct.get("effectiveMode").asText());
        assertFalse(direct.get("scriptsEnabled").booleanValue());
    }
}
