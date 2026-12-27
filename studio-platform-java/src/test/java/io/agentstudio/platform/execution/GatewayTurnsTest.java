package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.context.WorkspacePrincipal;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class GatewayTurnsTest {
    private final WorkspacePrincipal owner = new WorkspacePrincipal("tenant", "workspace", "user");
    private final String session = "exec_" + UUID.randomUUID().toString().replace("-", "");
    private final String run = UUID.randomUUID().toString();
    private final List<String> frames = new CopyOnWriteArrayList<>();
    private final CountDownLatch ready = new CountDownLatch(1);
    private final CountDownLatch gracefulClose = new CountDownLatch(1);
    private volatile boolean loseReceipt;
    private volatile String rejected;
    private OfficialServiceClient client;

    private final WebSocketServer server = new WebSocketServer(new InetSocketAddress("127.0.0.1", 0), 1) {
        @Override public void onOpen(WebSocket ws, ClientHandshake handshake) {
            if (!"/internal/isolated/api/turns/ws".equals(handshake.getResourceDescriptor())
                    || !"tenant/workspace/user".equals(handshake.getFieldValue("X-Studio-Owner"))
                    || !handshake.hasFieldValue("X-Builder-Internal-Token")
                    || !handshake.hasFieldValue("X-Builder-Internal-User")) ws.close();
            ws.setAttachment(handshake.hasFieldValue("Authorization"));
        }

        @Override public void onMessage(WebSocket ws, String text) {
            try {
                var cmd = JSON.readTree(text);
                String op = cmd.path("op").asText();
                frames.add(op + ":" + cmd.path("after").asText());
                if ("submit".equals(op) && Boolean.TRUE.equals(ws.getAttachment())) {
                    if (rejected != null) {
                        ws.send(JSON.createObjectNode().put("accepted", false).put("code", rejected).toString());
                    } else if (!loseReceipt) {
                        ws.send(JSON.createObjectNode().put("accepted", true).put("runtimeSessionId", session)
                                .put("chatId", "chat").put("inputEventSeq", "7").put("runId", run).toString());
                        ws.send(event(7, "user.message"));
                        ws.send(event(8, "session.run_started"));
                    }
                    ws.close();
                } else if ("subscribe".equals(op) && Boolean.FALSE.equals(ws.getAttachment())
                        && session.equals(cmd.path("sessionId").asText())) {
                    ws.send(event(8, "session.run_started"));
                    ws.send(event(9, "session.status_idle"));
                } else ws.close();
            } catch (Exception invalid) {
                ws.close();
            }
        }

        @Override public void onClose(WebSocket ws, int code, String reason, boolean remote) {
            if (remote && code == 1000 && Boolean.FALSE.equals(ws.getAttachment())) gracefulClose.countDown();
        }
        @Override public void onError(WebSocket ws, Exception error) { if (ws != null) ws.close(); }
        @Override public void onStart() { ready.countDown(); }
    };

    private static String event(int sequence, String kind) {
        return JSON.createObjectNode().put("seq", sequence).put("type", kind).toString();
    }

    @BeforeEach void start() throws Exception {
        server.start();
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        var origin = URI.create("http://127.0.0.1:1");
        client = new OfficialServiceClient(origin, UUID.randomUUID().toString(), JSON.createArrayNode(), 8,
                new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", "execution")))
                .dynamicScopes("test").runtime(origin, UUID.randomUUID().toString()).eventPort(server.getPort());
    }

    @AfterEach void stop() throws Exception { server.stop(1000); }

    @Test void reusesSubmissionAndResumesOnlyFromConsumedCursor() throws Exception {
        var receipt = client.submitTurn(owner, "chat", JSON.createObjectNode().put("message", "test"));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try (var stream = client.followTurn(owner, session, run, receipt.get("inputEventSeq").asLong() - 1)) {
            for (int n = 7; n <= 9; n++) assertEquals(n, stream.next(deadline).get("seq").asLong());
        }
        assertEquals(List.of("submit:", "subscribe:8"), frames);
        assertTrue(gracefulClose.await(3, TimeUnit.SECONDS), "Expected a normal WebSocket close frame");
    }

    @Test void subscriptionHandshakeAndSendShareTheReadDeadline() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        long handshake = GatewayTurnSocket.budget(5, deadline);
        long send = GatewayTurnSocket.budget(10, deadline);
        assertTrue(handshake <= TimeUnit.SECONDS.toNanos(1));
        assertTrue(send <= handshake);
        assertThrows(java.util.concurrent.TimeoutException.class,
                () -> GatewayTurnSocket.budget(10, System.nanoTime() - 1));
        assertEquals(TimeUnit.SECONDS.toNanos(5), GatewayTurnSocket.budget(5, 0));
    }

    @Test void rejectsInvalidCommandBeforeConnecting() {
        var failure = assertThrows(GatewayTurns.Rejected.class,
                () -> client.submitTurn(owner, "chat", JSON.createObjectNode().put("message", false)));
        assertEquals(400, failure.status);
        assertTrue(frames.isEmpty());
    }

    @Test void preservesConfirmedRejectionWithoutResending() {
        rejected = "SANDBOX_SESSION_BUSY";
        var failure = assertThrows(GatewayTurns.Rejected.class,
                () -> client.submitTurn(owner, "chat", JSON.createObjectNode().put("message", "test")));
        assertEquals(409, failure.status);
        assertEquals(rejected, failure.getMessage());
        assertEquals(List.of("submit:"), frames);
    }

    @Test void unknownRejectionCannotProveTheMessageWasNotDelivered() {
        rejected = "SANDBOX_ADMISSION_UNKNOWN";
        var failure = assertThrows(io.agentstudio.platform.persistence.ConfigurationStore.Failure.class,
                () -> client.submitTurn(owner, "chat", JSON.createObjectNode().put("message", "test")));
        assertEquals("DELIVERY_RESULT_UNKNOWN", failure.getMessage());
        assertEquals(List.of("submit:"), frames);
    }

    @Test void neverResubmitsWhenReceiptIsLost() {
        loseReceipt = true;
        assertThrows(java.io.IOException.class,
                () -> client.submitTurn(owner, "chat", JSON.createObjectNode().put("message", "test")));
        assertEquals(List.of("submit:"), frames);
    }
}
