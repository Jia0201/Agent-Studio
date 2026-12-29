package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.runtime.support.SandboxReply;
import io.agentstudio.agent.runtime.support.SessionCall;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class SandboxReplyTest {
    @Test void limitsApplyToDecodedOutputAndCapacityRequiresExactReceipt() throws Exception {
        var reply = new AtomicReference<byte[]>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/agent-skills/execute", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] data = reply.get();
                exchange.sendResponseHeaders(data.length > 1024 ? 200 : 503, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        server.start();
        try (var node = new SessionNode(Map.of("STUDIO_PLATFORM_RESOURCE_URL",
                "http://127.0.0.1:" + server.getAddress().getPort(), "STUDIO_SKILL_SANDBOX_ENABLED", "true",
                "STUDIO_SKILL_EXECUTION_TOKEN", UUID.randomUUID().toString()), "127.0.0.1")) {
            var body = JSON.createObjectNode();
            for (String value : new String[]{"x", "\n", "\u0001"}) {
                String output = value.repeat(1 << 20);
                reply.set(JSON.writeValueAsBytes(JSON.createObjectNode().put("output", output)));
                var result = node.script(body, new SessionCall());
                var view = SandboxReply.forModel(result);
                assertTrue(view.path("output").textValue().contains("Output truncated"));
                assertTrue(JSON.writeValueAsBytes(view).length < (1 << 20));
                assertEquals(output.length(), result.path("output").textValue().length());
            }
            reply.set(JSON.writeValueAsBytes(JSON.createObjectNode().put("output", "中".repeat(350000))));
            assertThrows(IOException.class, () -> node.script(body, new SessionCall()));
            String busy = "{\"error\":\"SKILL_EXECUTION_BUSY\"}";
            reply.set(busy.getBytes(StandardCharsets.UTF_8));
            assertThrows(SandboxReply.Busy.class, () -> node.script(body, new SessionCall()));
            for (String invalid : new String[]{busy + busy, "{\"error\":\"SKILL_EXECUTION_BUSY\",\"other\":1}",
                    "{\"error\":\"TOOL_SANDBOX_BUSY\"}", "{\"error\":\"unknown\",\"error\":\"SKILL_EXECUTION_BUSY\"}"}) {
                reply.set(invalid.getBytes(StandardCharsets.UTF_8));
                assertThrowsExactly(IOException.class, () -> node.script(body, new SessionCall()));
            }
        } finally {
            server.stop(0);
        }
    }
}
