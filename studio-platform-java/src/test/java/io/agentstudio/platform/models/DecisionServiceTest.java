package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.update;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

public class DecisionServiceTest {
    @Test
    void executesChoiceScoreAndNoulWithoutFabricatingNoulConfidenceOrUsage() throws Exception {
        var receivedAuth = new AtomicReference<String>();
        var receivedBody = new AtomicReference<String>();
        var mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mock.createContext(
                "/v1/systemone",
                exchange -> {
                    receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    receivedBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    byte[] payload =
                            """
                            {
                              "model": "jev-1.14.0",
                              "answers": {
                                "route": {
                                  "type": "choice",
                                  "choice": "order",
                                  "confidence": 0.91,
                                  "probabilities": {"order": 0.93, "knowledge": 0.05, "clarify": 0.02}
                                },
                                "urgency": {
                                  "type": "score",
                                  "score": 1.8,
                                  "confidence": 0.84,
                                  "legend": {"0": "低", "1": "中", "2": "高"},
                                  "probabilities": {"0": 0.05, "1": 0.15, "2": 0.80}
                                },
                                "needs_refund": {
                                  "type": "noul",
                                  "noul": 0.92
                                }
                              }
                            }
                            """
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, payload.length);
                    exchange.getResponseBody().write(payload);
                    exchange.close();
                });
        mock.start();
        try {
            var db = ModelDatabaseFixture.install();
            var accounts = new Accounts(db, true);
            String baseUrl = "http://127.0.0.1:" + mock.getAddress().getPort() + "/v1";
            var resources =
                    new Resources(db, new byte[32], Set.of(baseUrl, baseUrl + "/systemone"));
            var ids =
                    accounts.bootstrap("19900000099", "Decision-" + UUID.randomUUID() + "A1!", "决策测试员");
            String token = Passwords.token();
            long now = System.currentTimeMillis();
            db.tx(
                    c ->
                            update(
                                    c,
                                    "INSERT INTO studio_auth_session_view"
                                        + " (token_hash,user_id,space_id,expires_at,last_seen,revoked)"
                                        + " VALUES (?,?,?,?,?,FALSE)",
                                    Passwords.digest(token),
                                    ids.get("userId"),
                                    ids.get("workspaceId"),
                                    now + 3_600_000,
                                    now));
            var actor = accounts.authenticate(token);
            assertNotNull(actor);
            String secret = "jv-test-token-" + UUID.randomUUID();
            var model =
                    resources.createModel(
                            actor,
                            ConfigurationStore.JSON.valueToTree(
                                    Map.of(
                                            "name",
                                            "Jev 路由测试",
                                            "model",
                                            "jev-latest",
                                            "protocol",
                                            "jev",
                                            "baseUrl",
                                            baseUrl,
                                            "apiKey",
                                            secret,
                                            "capabilities",
                                            Map.of("operations", List.of("decision")))));
            var service = new DecisionService(resources);
            JsonNode out =
                    (JsonNode)
                            service.run(
                                    actor,
                                    ConfigurationStore.JSON.valueToTree(
                                            Map.of(
                                                    "deploymentId",
                                                    model.path("id").asText(),
                                                    "state",
                                                    "用户：我的订单三天还没发货，帮我查一下并加急处理。",
                                                    "questions",
                                                    Map.of(
                                                            "route",
                                                            Map.of(
                                                                    "type",
                                                                    "choice",
                                                                    "instructions",
                                                                    "应路由给哪个团队？",
                                                                    "criteria",
                                                                    Map.of(
                                                                            "order",
                                                                            "订单与物流",
                                                                            "knowledge",
                                                                            "知识咨询",
                                                                            "clarify",
                                                                            "信息不足")),
                                                            "urgency",
                                                            Map.of(
                                                                    "type",
                                                                    "score",
                                                                    "instructions",
                                                                    "紧急程度评分",
                                                                    "criteria",
                                                                    List.of("低", "中", "高")),
                                                            "needs_refund",
                                                            Map.of(
                                                                    "type",
                                                                    "noul",
                                                                    "instructions",
                                                                    "是否涉及退款诉求？")))));

            assertEquals("Bearer " + secret, receivedAuth.get());
            assertFalse(receivedBody.get().contains("temperature"));
            assertEquals("jev-1.14.0", out.path("model").asText());
            assertEquals("order", out.at("/answers/route/choice").asText());
            assertEquals(0.92, out.at("/answers/needs_refund/noul").asDouble(), 0.0001);
            assertFalse(out.at("/answers/needs_refund").has("confidence"));
            assertTrue(out.path("usage").isNull());

            // Invalid question payload must be rejected with 400
            var failure =
                    assertThrows(
                            ConfigurationStore.Failure.class,
                            () ->
                                    service.run(
                                            actor,
                                            ConfigurationStore.JSON.valueToTree(
                                                    Map.of(
                                                            "deploymentId",
                                                            model.path("id").asText(),
                                                            "state",
                                                            "hello",
                                                            "questions",
                                                            Map.of(
                                                                    "bad",
                                                                    Map.of(
                                                                            "type",
                                                                            "choice",
                                                                            "instructions",
                                                                            "only one",
                                                                            "criteria",
                                                                            Map.of("only", "one")))))));
            assertEquals(400, failure.status);
        } finally {
            mock.stop(0);
        }
    }
}
