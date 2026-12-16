package io.agentstudio.mcp.http;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.mcp.gateway.Gateway;
import io.agentstudio.mcp.identity.ResourceTestScope;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Service-issued consumer identities are restricted to one immutable binding. */
final class ServiceCapabilities {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String serviceToken;

    ServiceCapabilities(String token) {
        if (token == null || token.length() < 32)
            throw new IllegalArgumentException("Service token too short");
        serviceToken = token;
    }

    boolean service(String header) {
        return header != null
                && header.startsWith("Bearer ")
                && MessageDigest.isEqual(
                        serviceToken.getBytes(StandardCharsets.UTF_8),
                        header.substring(7).getBytes(StandardCharsets.UTF_8));
    }

    String issue(Gateway.Scope scope, String connection, String revision) throws Exception {
        String payload =
                Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(
                                JSON.writeValueAsBytes(
                                        Map.of(
                                                "scope",
                                                scope,
                                                "connectionId",
                                                connection,
                                                "revision",
                                                revision)));
        return "mcp1." + payload + "." + sign(payload);
    }

    McpService.Principal verify(String header) {
        if (header == null || !header.startsWith("Bearer mcp1.") || header.length() > 4096)
            return null;
        String token = header.substring(7);
        String[] parts = token.split("\\.");
        try {
            if (parts.length != 3
                    || !MessageDigest.isEqual(
                            sign(parts[1]).getBytes(StandardCharsets.UTF_8),
                            parts[2].getBytes(StandardCharsets.UTF_8))) return null;
            var body = JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
            return new McpService.Principal(
                    token,
                    "consumer",
                    JSON.treeToValue(body.path("scope"), Gateway.Scope.class),
                    body.path("connectionId").asText(),
                    body.path("revision").asText());
        } catch (Exception invalid) {
            return null;
        }
    }

    String issueTest(ResourceTestScope scope, String bindingId) throws Exception {
        String payload =
                Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(
                                JSON.writeValueAsBytes(
                                        Map.of("scope", scope, "bindingId", bindingId)));
        return "mcptest1." + payload + "." + signTest(payload);
    }

    record TestConsumer(ResourceTestScope scope, String bindingId) {}

    TestConsumer verifyTest(String header) {
        if (header == null || !header.startsWith("Bearer mcptest1.") || header.length() > 4096)
            return null;
        try {
            String[] p = header.substring(7).split("\\.");
            if (p.length != 3
                    || !MessageDigest.isEqual(
                            signTest(p[1]).getBytes(StandardCharsets.UTF_8),
                            p[2].getBytes(StandardCharsets.UTF_8))) return null;
            var node = JSON.readTree(Base64.getUrlDecoder().decode(p[1]));
            String binding = node.path("bindingId").asText();
            if (!binding.matches("[a-f0-9]{64}")) return null;
            return new TestConsumer(
                    JSON.treeToValue(node.path("scope"), ResourceTestScope.class), binding);
        } catch (Exception e) {
            return null;
        }
    }

    private String signTest(String payload) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(serviceToken.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(
                        mac.doFinal(
                                ("studio-mcp-management-consumer-v1:" + payload)
                                        .getBytes(StandardCharsets.UTF_8)));
    }

    private String sign(String payload) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(serviceToken.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(
                        mac.doFinal(
                                ("studio-mcp-consumer-v1:" + payload)
                                        .getBytes(StandardCharsets.UTF_8)));
    }
}
