package io.agentstudio.agent.runtime.agentscope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.AgentRuntimeEngine;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEventSink;
import io.agentstudio.agent.runtime.spi.RuntimeKind;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Delegates agentscope-pinned agents and sessions to the official AgentScope Service 2.0.5
 * Gateway and Dataplane, keeping all existing official persistence, scheduling, and SPI behavior.
 */
public final class AgentScopeProxyEngine implements AgentRuntimeEngine {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final URI gatewayBase;
    private final URI dataplaneBase;
    private final String gatewayToken;
    private final String internalToken;
    private final HttpClient http;

    public AgentScopeProxyEngine(
            URI gatewayBase, URI dataplaneBase, String gatewayToken, String internalToken) {
        this.gatewayBase = gatewayBase;
        this.dataplaneBase = dataplaneBase;
        this.gatewayToken = gatewayToken == null ? "" : gatewayToken;
        this.internalToken = internalToken == null ? "" : internalToken;
        this.http =
                HttpClient.newBuilder()
                        .proxy(HttpClient.Builder.NO_PROXY)
                        .connectTimeout(Duration.ofSeconds(5))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    @Override
    public RuntimeKind kind() {
        return RuntimeKind.AGENTSCOPE;
    }

    @Override
    public boolean isAvailable() {
        if (gatewayBase == null) {
            return false;
        }
        try {
            HttpRequest probe =
                    HttpRequest.newBuilder(gatewayBase.resolve("/actuator/health"))
                            .timeout(Duration.ofSeconds(2))
                            .GET()
                            .build();
            HttpResponse<Void> res = http.send(probe, HttpResponse.BodyHandlers.discarding());
            return res.statusCode() >= 200 && res.statusCode() < 400;
        } catch (Exception unavailable) {
            return false;
        }
    }

    @Override
    public String availabilityDetail() {
        if (gatewayBase == null) {
            return "Official AgentScope Gateway URL not configured";
        }
        return isAvailable()
                ? "Connected to official AgentScope Service at " + gatewayBase
                : "Official AgentScope Service configured at "
                        + gatewayBase
                        + " (currently offline; start AgentScope control/dataplane/scheduler/gateway)";
    }

    public JsonNode forwardGateway(
            String method, String pathAndQuery, JsonNode body, String bearerOverride)
            throws Exception {
        requireGateway();
        String token =
                bearerOverride != null && !bearerOverride.isBlank()
                        ? bearerOverride
                        : gatewayToken;
        HttpRequest.Builder req =
                HttpRequest.newBuilder(gatewayBase.resolve(pathAndQuery))
                        .timeout(Duration.ofSeconds(75))
                        .header("Content-Type", "application/json");
        if (!token.isBlank()) {
            req.header("Authorization", token.startsWith("Bearer ") ? token : "Bearer " + token);
        }
        req.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        HttpResponse<byte[]> response = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("AgentScope gateway HTTP " + response.statusCode());
        }
        return response.body().length == 0 ? JSON.createObjectNode() : JSON.readTree(response.body());
    }

    public InputStream openEventStream(String pathAndQuery, String bearerOverride) throws Exception {
        requireGateway();
        String token =
                bearerOverride != null && !bearerOverride.isBlank()
                        ? bearerOverride
                        : gatewayToken;
        HttpRequest.Builder req =
                HttpRequest.newBuilder(gatewayBase.resolve(pathAndQuery))
                        .timeout(Duration.ofSeconds(30))
                        .header("Accept", "text/event-stream")
                        .GET();
        if (!token.isBlank()) {
            req.header("Authorization", token.startsWith("Bearer ") ? token : "Bearer " + token);
        }
        HttpResponse<InputStream> response =
                http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            response.body().close();
            throw new IllegalStateException("AgentScope SSE HTTP " + response.statusCode());
        }
        return response.body();
    }

    /** A fixed, read-only preview subscription. Use service credentials, never caller headers. */
    public CompletableFuture<?> builderPreviews(RuntimeChatSession session, Consumer<byte[]> receiver) {
        if (dataplaneBase == null || internalToken.isBlank()
                || session.runtimeKind() != RuntimeKind.AGENTSCOPE
                || !session.runtimeSessionId().matches("[A-Za-z0-9_-]{1,128}"))
            throw new IllegalStateException("Invalid AgentScope preview configuration");
        String path = "/api/sessions/" + session.runtimeSessionId()
                + "/events/stream?after=0&event_deltas=agent.message";
        var request = HttpRequest.newBuilder(dataplaneBase.resolve(path))
                .timeout(Duration.ofSeconds(90))
                .header("Accept", "text/event-stream")
                .header("X-Builder-Internal-Token", internalToken)
                .header("X-Builder-Internal-User", "namespace:" + session.tenant() + ":" + session.namespace())
                .GET().build();
        return http.sendAsync(request, info -> {
            String type = info.headers().firstValue("Content-Type").orElse("").split(";", 2)[0];
            if (info.statusCode() != 200 || !type.strip().equalsIgnoreCase("text/event-stream"))
                throw new IllegalStateException("AgentScope preview unavailable");
            return HttpResponse.BodySubscribers.ofByteArrayConsumer(bytes -> bytes.ifPresent(receiver));
        });
    }

    public JsonNode forwardDataplane(
            String tenant, String namespace, String method, String pathAndQuery, JsonNode body)
            throws Exception {
        if (dataplaneBase == null) {
            throw new IllegalStateException("AgentScope dataplane URL not configured");
        }
        HttpRequest.Builder req =
                HttpRequest.newBuilder(dataplaneBase.resolve(pathAndQuery))
                        .timeout(Duration.ofSeconds(30))
                        .header("Content-Type", "application/json");
        if (!internalToken.isBlank()) {
            req.header("X-Builder-Internal-Token", internalToken);
        }
        req.header("X-Builder-Internal-User", "namespace:" + tenant + ":" + namespace);
        req.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        HttpResponse<byte[]> response = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("AgentScope dataplane HTTP " + response.statusCode());
        }
        return response.body().length == 0 ? JSON.createArrayNode() : JSON.readTree(response.body());
    }

    @Override
    public JsonNode registerAgent(String tenant, String namespace, RuntimeAgentSpec spec)
            throws Exception {
        ObjectNode create = JSON.createObjectNode();
        create.put("id", spec.id());
        create.put("tenant", tenant);
        create.put("namespace", namespace);
        create.put("agentKey", spec.agentKey());
        create.put("displayName", spec.displayName());
        create.put("ownerType", "user");
        create.set("binding", JSON.valueToTree(Map.of("kind", "managed", "priority", 100)));
        create.set("definition", spec.rawDefinition());
        return forwardGateway(
                "POST",
                "/api/v1/agents?tenant=" + tenant + "&namespace=" + namespace,
                create,
                null);
    }

    @Override
    public JsonNode getAgent(String tenant, String namespace, String agentId) throws Exception {
        return forwardGateway(
                "GET",
                "/api/v1/agents/" + agentId + "?tenant=" + tenant + "&namespace=" + namespace,
                null,
                null);
    }

    @Override
    public RuntimeChatSession createChat(
            String tenant, String namespace, RuntimeAgentSpec spec, String title) throws Exception {
        ObjectNode body = JSON.createObjectNode();
        body.put("tenant", tenant);
        body.put("namespace", namespace);
        body.put("agentId", spec.id());
        body.put("title", title == null || title.isBlank() ? spec.displayName() : title);
        JsonNode response =
                forwardGateway(
                        "POST",
                        "/api/v1/chats?tenant=" + tenant + "&namespace=" + namespace,
                        body,
                        null);
        JsonNode chat = response.path("chat");
        for (String field : java.util.List.of("tenant", "namespace", "agentId"))
            if (chat.has(field) && !body.path(field).equals(chat.path(field)))
                throw new IllegalStateException("AgentScope chat scope mismatch");
        return new RuntimeChatSession(
                chat.path("id").asText(),
                chat.path("sessionId").asText(),
                chat.path("runtimeSessionId").asText(),
                spec.id(),
                tenant,
                namespace,
                body.path("title").asText(),
                RuntimeKind.AGENTSCOPE,
                Instant.now());
    }

    @Override
    public JsonNode submitTurn(
            RuntimeChatSession session,
            RuntimeAgentSpec spec,
            String message,
            RuntimeEventSink sink)
            throws Exception {
        return forwardGateway(
                "POST",
                "/api/v1/chats/"
                        + session.chatId()
                        + "/turns?tenant="
                        + session.tenant()
                        + "&namespace="
                        + session.namespace(),
                JSON.valueToTree(Map.of("message", message)),
                null);
    }

    @Override
    public JsonNode interrupt(RuntimeChatSession session, String runId, RuntimeEventSink sink)
            throws Exception {
        JsonNode body =
                JSON.valueToTree(
                        Map.of(
                                "events",
                                List.of(
                                        Map.of(
                                                "type",
                                                "user.interrupt",
                                                "payload",
                                                Map.of("run_id", runId)))));
        return forwardDataplane(
                session.tenant(),
                session.namespace(),
                "POST",
                "/api/sessions/" + session.runtimeSessionId() + "/events",
                body);
    }

    @Override
    public JsonNode listEvents(
            RuntimeChatSession session, long after, int limit, RuntimeEventSink sink)
            throws Exception {
        return forwardGateway(
                "GET",
                "/api/v1/sessions/"
                        + session.sessionId()
                        + "/events?after="
                        + after
                        + "&limit="
                        + limit
                        + "&tenant="
                        + session.tenant()
                        + "&namespace="
                        + session.namespace(),
                null,
                null);
    }

    @Override
    public JsonNode listRuntimeEvents(
            RuntimeChatSession session, long after, RuntimeEventSink sink) throws Exception {
        return forwardDataplane(
                session.tenant(),
                session.namespace(),
                "GET",
                "/api/sessions/" + session.runtimeSessionId() + "/events?after=" + after,
                null);
    }

    private void requireGateway() {
        if (gatewayBase == null) {
            throw new IllegalStateException("Official AgentScope gateway URL not configured");
        }
    }
}
