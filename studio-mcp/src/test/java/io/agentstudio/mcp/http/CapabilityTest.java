package io.agentstudio.mcp.http;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.mcp.gateway.Gateway;

import org.junit.jupiter.api.Test;

import java.util.*;

class CapabilityTest {
    @Test
    void capabilityCannotBecomeAdminOrCrossBinding() {
        var issuer = new ServiceCapabilities("service-secret-for-controlled-unit-test-only");
        var scope = new Gateway.Scope("tenant-a", "space-a", "application-a");
        try {
            String token = issuer.issue(scope, "connection-a", "2");
            var p = issuer.verify("Bearer " + token);
            assertNotNull(p);
            assertEquals("consumer", p.role());
            assertEquals(scope, p.scope());
            assertEquals("connection-a", p.connectionId());
            assertEquals("2", p.revision());
            assertFalse(issuer.service("Bearer " + token));
            assertNull(issuer.verify("Bearer service-secret-for-controlled-unit-test-only"));
            String[] parts = token.split("\\.");
            String body =
                    new String(
                                    Base64.getUrlDecoder().decode(parts[1]),
                                    java.nio.charset.StandardCharsets.UTF_8)
                            .replace("tenant-a", "tenant-b");
            assertNull(
                    issuer.verify(
                            "Bearer "
                                    + parts[0]
                                    + "."
                                    + Base64.getUrlEncoder()
                                            .withoutPadding()
                                            .encodeToString(
                                                    body.getBytes(
                                                            java.nio.charset.StandardCharsets
                                                                    .UTF_8))
                                    + "."
                                    + parts[2]));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
