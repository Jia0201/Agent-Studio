package io.agentstudio.agent.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.KnowledgeMessages;
import io.agentstudio.agent.runtime.support.ModelPinClient;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

/** Expand a platform turn handle exclusively on the provider-bound copy of the messages. */
public final class KnowledgeTransport implements HttpTransport {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PREFIX = KnowledgeMessages.PREFIX;
    private final HttpTransport delegate;
    private final ModelPinClient pins;
    private final String fingerprint;
    private final Integer inputLimit;

    KnowledgeTransport(HttpTransport delegate, ModelPinClient pins, String fingerprint) {
        this(delegate, pins, fingerprint, null);
    }

    KnowledgeTransport(HttpTransport delegate, ModelPinClient pins, String fingerprint, Integer inputLimit) {
        this.inputLimit = inputLimit;
        this.delegate = delegate;
        this.pins = pins;
        this.fingerprint = fingerprint;
    }

    public static void apply(ObjectNode body, RuntimeModelConfig model) {
        KnowledgeMessages.apply(body, model);
    }

    static void apply(ObjectNode body, ModelPinClient pins, String fingerprint) {
        KnowledgeMessages.apply(body, pins, fingerprint);
    }

    private HttpRequest prepare(HttpRequest request) {
        boolean expand = request.getBody().contains(PREFIX);
        if (!expand && inputLimit == null) return request;
        try {
            var body = (ObjectNode) JSON.readTree(request.getBody());
            if (expand) apply(body, pins, fingerprint);
            MemberInputBudget.check(body, inputLimit);
            if (!expand) return request;
            return HttpRequest.builder().url(request.getUrl()).method(request.getMethod())
                    .headers(request.getHeaders()).body(JSON.writeValueAsString(body)).build();
        } catch (ModelFailure failure) {
            throw new IllegalStateException(failure.code());
        } catch (Exception failure) {
            throw new IllegalStateException("KNOWLEDGE_CONTEXT_UNAVAILABLE");
        }
    }

    @Override public HttpResponse execute(HttpRequest request) {
        return delegate.execute(prepare(request));
    }

    @Override public Flux<String> stream(HttpRequest request) {
        return Flux.<String>deferContextual(context -> {
            var prepared = prepare(request);
            var media = NativeToolsMiddleware.media(context);
            if (delegate instanceof PinnedEndpointTransport || media == null || media.isEmpty())
                return delegate.stream(prepared);
            try {
                return delegate.stream(HttpRequest.builder().url(prepared.getUrl()).method(prepared.getMethod())
                        .headers(prepared.getHeaders()).body(SessionModelProxy.attach(prepared.getBody(), media, false))
                        .build());
            } catch (Exception failure) {
                return Flux.error(new IllegalStateException("MODEL_ATTACHMENT_UNAVAILABLE"));
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override public void close() { delegate.close(); }
}
