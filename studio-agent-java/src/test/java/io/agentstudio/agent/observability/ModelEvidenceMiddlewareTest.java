package io.agentstudio.agent.observability;

import static org.junit.jupiter.api.Assertions.*;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.*;
import io.agentscope.core.message.*;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.*;

import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class ModelEvidenceMiddlewareTest {
    private static final Model MODEL =
            new Model() {
                public String getModelName() {
                    return "controlled";
                }

                public Flux<ChatResponse> stream(
                        List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    throw new AssertionError("Observer must not call model independently");
                }
            };

    @Test
    void retainsActualReplyAndZeroParametersAndRedactsAcrossChunks() {
        var input =
                new ModelCallInput(
                        List.of(
                                Msg.builder()
                                        .role(MsgRole.USER)
                                        .textContent("safe request")
                                        .build()),
                        List.of(),
                        GenerateOptions.builder().temperature(0.0).topP(0.0).maxTokens(0).build(),
                        MODEL);
        var first = new ModelCallStartEvent("reply-real");
        var last = new ModelCallEndEvent("reply-real", null);
        var calls = new AtomicInteger();
        var result =
                new ModelEvidenceMiddleware()
                        .onModelCall(
                                null,
                                RuntimeContext.empty(),
                                input,
                                ignored -> {
                                    calls.incrementAndGet();
                                    return Flux.just(
                                            first,
                                            new TextBlockDeltaEvent("reply-real", "b", "Bearer "),
                                            new TextBlockDeltaEvent(
                                                    "reply-real", "b", "secret-token"),
                                            last);
                                })
                        .collectList()
                        .block();
        assertEquals(1, calls.get());
        assertSame(first, result.get(0));
        assertSame(last, result.get(3));
        var request =
                ModelEvidenceMiddleware.safe(first.getMetadata()).path(ModelEvidenceMiddleware.KEY);
        assertEquals("reply-real", request.path("reply_id").asText());
        assertEquals(0, request.at("/request/parameters/max_tokens").asInt(-1));
        assertEquals("sdk-normalized", request.at("/request/captureKind").asText());
        var response =
                ModelEvidenceMiddleware.safe(last.getMetadata())
                        .path(ModelEvidenceMiddleware.KEY)
                        .path("response");
        assertTrue(response.toString().contains("REDACTED"));
        assertFalse(response.toString().contains("secret-token"));
        assertEquals(
                "[REDACTED]",
                ModelEvidenceMiddleware.safe(Map.of("apiKey", "credential-value"))
                        .path("apiKey")
                        .asText());
    }

    @Test
    void officialReactLoopProducesOneCompleteObservedModelResponse() {
        Model streamed =
                new Model() {
                    public String getModelName() {
                        return "controlled-local-only";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .id("chunked")
                                        .content(
                                                List.of(TextBlock.builder().text("hello ").build()))
                                        .build(),
                                ChatResponse.builder()
                                        .id("chunked")
                                        .content(List.of(TextBlock.builder().text("world").build()))
                                        .build());
                    }
                };
        var agent =
                io.agentscope.core.ReActAgent.builder()
                        .name("test")
                        .model(streamed)
                        .sysPrompt("fixed system")
                        .middleware(new ModelEvidenceMiddleware())
                        .build();
        var run =
                agent.prepareRun(
                        List.of(Msg.builder().role(MsgRole.USER).textContent("test").build()),
                        RuntimeContext.empty());
        var events = run.stream().collectList().block();
        var starts = events.stream().filter(e -> e instanceof ModelCallStartEvent).toList();
        var ends = events.stream().filter(e -> e instanceof ModelCallEndEvent).toList();
        assertEquals(1, starts.size());
        assertEquals(1, ends.size());
        var request =
                ModelEvidenceMiddleware.safe(starts.get(0).getMetadata())
                        .path(ModelEvidenceMiddleware.KEY);
        assertTrue(request.toString().contains("fixed system"));
        var response =
                ModelEvidenceMiddleware.safe(ends.get(0).getMetadata())
                        .path(ModelEvidenceMiddleware.KEY)
                        .path("response");
        assertEquals("hello world", response.path("blocks").get(0).path("delta").asText());
        assertFalse(response.path("truncated").asBoolean());
    }

    @Test
    void failureAndCancellationAreNotRetriedOrInventedAsSuccessfulResponse() {
        var input = new ModelCallInput(List.of(), List.of(), null, MODEL);
        var calls = new AtomicInteger();
        var failure = new IllegalStateException("controlled-model-failure");
        var stream =
                new ModelEvidenceMiddleware()
                        .onModelCall(
                                null,
                                RuntimeContext.empty(),
                                input,
                                ignored -> {
                                    calls.incrementAndGet();
                                    return Flux.concat(
                                            Flux.just(new ModelCallStartEvent("real")),
                                            Flux.error(failure));
                                });
        assertSame(
                failure,
                assertThrows(IllegalStateException.class, () -> stream.collectList().block()));
        assertEquals(1, calls.get());
        var collected =
                new ModelEvidenceMiddleware()
                        .onModelCall(
                                null,
                                RuntimeContext.empty(),
                                input,
                                ignored ->
                                        Flux.concat(
                                                Flux.just(new ModelCallStartEvent("cancelled")),
                                                Flux.never()))
                        .take(1)
                        .collectList()
                        .block();
        assertEquals(1, collected.size());
    }
}
