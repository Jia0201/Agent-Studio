package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentstudio.agent.strategy.StrategyModel;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import reactor.core.publisher.Flux;

class SingleAttemptModelTest {
    @RegisterExtension final PinBrokerFixture broker = new PinBrokerFixture();

    private static final GenerateOptions REQUEST = GenerateOptions.builder()
            .executionConfig(ExecutionConfig.builder().timeout(Duration.ofSeconds(5)).maxAttempts(3).build())
            .maxTokens(13).temperature(0.0).build();

    @Test
    void pinnedModelDoesNotReplayAnUpstreamFailureAndStrategyRemainsVisible() throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                requests.incrementAndGet();
                exchange.sendResponseHeaders(503, -1);
            }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var json = new ObjectMapper();
            var pin = json.createObjectNode().put("baseUrl", endpoint).put("modelName", "synthetic")
                    .put("credentialRef", "TEST_PROVIDER");
            var provider = new PinnedModelProvider(Set.of(endpoint), broker.environment(Map.of(
                    "STUDIO_MODEL_APPROVED_TEST_PROVIDER_ENDPOINT", endpoint,
                    "STUDIO_MODEL_UPSTREAM_TEST_PROVIDER", "synthetic")::get));
            var model = provider.create(broker.register(json.writeValueAsBytes(pin)));
            var messages = List.of(Msg.builder().name("user").role(MsgRole.USER).textContent("ask").build());
            assertThrows(RuntimeException.class, () -> model.stream(messages, List.of(), REQUEST)
                    .collectList().block(Duration.ofSeconds(8)));
            assertEquals(1, requests.get());

            pin.set("studioExecution", json.readTree("""
                    {"mode":"react","collaboration":"supervisor","allowTargets":["child"],
                     "entryMemberKey":"lead","showProgress":false,"shareProgress":false,"replan":false,
                     "steps":5,"parallelism":1,"rounds":1,"maxTokens":123,
                     "discussion":false,"review":false,"reassign":false}
                    """));
            assertInstanceOf(StrategyModel.class, provider.create(broker.register(json.writeValueAsBytes(pin))));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void preservesCapabilitiesTimeoutAndGenerationOptionsWithoutMutatingRequest() {
        var captured = new AtomicReference<GenerateOptions>();
        var model = new SingleAttemptModel(new Model() {
            @Override public String getModelName() { return "synthetic"; }
            @Override public int getContextWindowSize() { return 4096; }
            @Override public boolean supportsNativeStructuredOutput() { return true; }
            @Override public boolean supportsNativeStructuredOutputWithTools() { return false; }
            @Override public boolean supportsToolChoiceSpecific() { return true; }
            @Override public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                captured.set(options);
                return Flux.empty();
            }
        });
        assertEquals("synthetic", model.getModelName());
        assertEquals(4096, model.getContextWindowSize());
        assertTrue(model.supportsNativeStructuredOutput());
        assertFalse(model.supportsNativeStructuredOutputWithTools());
        assertTrue(model.supportsToolChoiceSpecific());
        model.stream(List.of(), List.of(), REQUEST).blockLast();
        assertEquals(1, captured.get().getExecutionConfig().getMaxAttempts());
        assertEquals(Duration.ofSeconds(5), captured.get().getExecutionConfig().getTimeout());
        assertEquals(0.0, captured.get().getTemperature());
        assertEquals(13, captured.get().getMaxTokens());
        assertEquals(3, REQUEST.getExecutionConfig().getMaxAttempts());
        model.stream(List.of(), List.of(), null).blockLast();
        assertEquals(1, captured.get().getExecutionConfig().getMaxAttempts());
    }
}
