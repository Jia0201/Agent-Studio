package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ChatMessage;
import io.agentstudio.agent.runtime.support.SessionCall;
import io.agentstudio.contracts.model.ModelGateway;
import io.agentstudio.contracts.model.ModelGatewayFactory;
import io.agentstudio.modelgateway.http.LoopbackFixture;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class SessionModelGatewayTest {
    @Test
    void runtimeHasOneOkHttpImplementationForTheGatewayAndAgentScope() throws IOException {
        var loader = SessionModelGatewayTest.class.getClassLoader();
        assertEquals(1, java.util.Collections.list(loader.getResources("okhttp3/OkHttpClient.class")).size());
    }

    @Test
    void sessionTransportMustPassThroughAdmissionAndReportsStreamingUsage() throws Exception {
        var attempts = new AtomicInteger();
        var tokens = new AtomicInteger();
        var limited = new AtomicInteger();
        var traffic = ModelGatewayFactory.installed().create(new ModelGateway.Store() {
            public ModelGateway.Policy load() { return new ModelGateway.Policy(0, 0, 1, 10); }
            public ModelGateway.Totals totals() { return new ModelGateway.Totals(0, 0, 0, 0, 0); }
            public void add(ModelGateway.Totals delta) {
                tokens.addAndGet((int) delta.tokens());
                limited.addAndGet((int) delta.limited());
            }
        });
        var vendor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var url = "http://127.0.0.1:" + vendor.getAddress().getPort() + "/v1";
        vendor.createContext("/v1/chat/completions", x -> {
            try (x) {
                attempts.incrementAndGet();
                x.getRequestBody().readAllBytes();
                x.getResponseHeaders().set("Content-Type", "text/event-stream");
                x.sendResponseHeaders(200, 0);
                x.getResponseBody().write("""
                        data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}

                        data: {"choices":[],"usage":{"total_tokens":12}}

                        data: [DONE]

                        """.getBytes(StandardCharsets.UTF_8));
            }
        });
        vendor.start();
        try (var gateway = LoopbackFixture.bind(traffic, url)) {
            var model = new RuntimeModelConfig("studio-model", "test", url, UUID.randomUUID().toString(),
                    "openai-chat", Duration.ofSeconds(10), null, null, null, Map.of());
            var input = List.of(ChatMessage.user("hello"));
            assertNotNull(traffic.admit());
            var denied = assertThrows(ModelFailure.class, () -> SessionModelProxy.complete(model, Set.of(url), input,
                    List.of(), new SessionCall(), null));
            assertEquals("MODEL_RESPONSE_UNAVAILABLE_GATEWAY_RATE_LIMIT", denied.code());
            assertEquals(0, attempts.get());
            assertEquals(1, limited.get());
            traffic.finish(false, -1);
            assertEquals("ok", SessionModelProxy.complete(model, Set.of(url), input,
                    List.of(), new SessionCall(), null).text());
            assertEquals(1, attempts.get());
            assertEquals(12, tokens.get());
        } finally {
            vendor.stop(0);
        }
    }
}
