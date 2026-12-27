package io.agentstudio.agent.model;

import java.io.IOException;

/** Only a controlled category crosses the SDK boundary. Provider bodies, headers and causes stay private. */
public final class ModelFailure extends IOException {
    ModelFailure(String category) {
        super("MODEL_RESPONSE_UNAVAILABLE_" + category);
    }

    public String code() { return getMessage(); }

    static ModelFailure from(IOException failure) {
        if (failure instanceof ModelFailure known) return known;
        if (failure instanceof ResponsesCodec.MissingContinuation) return new ModelFailure("TOOL_CONTINUATION");
        if (failure instanceof java.net.UnknownHostException) return new ModelFailure("DNS");
        if (failure instanceof javax.net.ssl.SSLException) return new ModelFailure("TLS");
        if (failure instanceof java.net.SocketTimeoutException) return new ModelFailure("TIMEOUT");
        if (failure instanceof java.net.SocketException) return new ModelFailure("CONNECTION");
        if (failure instanceof java.io.EOFException) return new ModelFailure("TRUNCATED");
        if (failure instanceof com.fasterxml.jackson.core.JsonProcessingException) return new ModelFailure("JSON");
        return new ModelFailure("PROTOCOL");
    }
}
