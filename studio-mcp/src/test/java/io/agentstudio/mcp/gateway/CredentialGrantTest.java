package io.agentstudio.mcp.gateway;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentstudio.mcp.protocol.McpFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

class CredentialGrantTest {
    @TempDir Path temporary;

    @Test
    void referenceRequiresAnOperatorGrantForThisScopeEndpointAndAlias() {
        var scope = new Gateway.Scope("t1", "w1", "a1");
        var orders = URI.create("https://example.invalid/orders");
        var other = URI.create("https://example.invalid/other");
        var grant = new Gateway.CredentialGrant(scope, orders, "ORDERS");
        var gateway = new Gateway(Set.of(orders, other), Duration.ofSeconds(1),
                Map.of(grant, "synthetic-token"), temporary.resolve("receipts"));
        assertNull(gateway.credential(scope, orders, null));
        var header = gateway.credential(scope, orders, "ORDERS");
        assertEquals("Bearer synthetic-token", header.value());
        assertFalse(header.toString().contains("synthetic-token"));
        for (var otherScope : Set.of(new Gateway.Scope("t2", "w1", "a1"),
                new Gateway.Scope("t1", "w2", "a1"), new Gateway.Scope("t1", "w1", "a2"))) {
            assertThrows(McpFailure.class, () -> gateway.credential(otherScope, orders, "ORDERS"));
        }
        assertThrows(McpFailure.class, () -> gateway.credential(scope, other, "ORDERS"));
        assertThrows(McpFailure.class, () -> gateway.credential(scope, orders, "UNBOUND"));
        assertThrows(McpFailure.class, () -> gateway.discover(orders, "ORDERS"));
    }

    @Test
    void neverPersistAnEchoedCredentialInCatalogOrToolResult() {
        var json = new ObjectMapper();
        var header = new HttpToolAdapter.SecretHeader("Authorization", "Bearer synthetic-token");
        header.rejectEcho(json.createObjectNode().put("name", "lookup"));
        for (var payload : java.util.List.of(
                json.createObjectNode().put("name", "synthetic-token"),
                json.createObjectNode().put("synthetic-token", "text"),
                json.createObjectNode().put("text", "nested Bearer synthetic-token"))) {
            assertThrows(McpFailure.class, () -> header.rejectEcho(payload));
        }
    }
}
