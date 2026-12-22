package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import io.agentstudio.platform.config.SessionMode;

/** A revision chooses one engine. Neither a global gateway default nor a browser binding can change it. */
enum ApplicationRuntime {
    AGENTSCOPE("agentscope", "agentscope-service-java-2.0.5"),
    PI("pi", "pi-agent-java-0.1.0"),
    PI_NATIVE("pi", "pi-coding-agent-1.10.0"),
    GOOGLE_ADK("google-adk", "google-adk-java-1.16.0");

    final String id;
    final String engine;

    ApplicationRuntime(String id, String engine) {
        this.id = id;
        this.engine = engine;
    }

    static ApplicationRuntime from(JsonNode definition) {
        if (!definition.has("runtime")) return AGENTSCOPE;
        for (var runtime : values())
            if (runtime.id.equals(definition.path("runtime").textValue())) return runtime;
        throw fail(400, "INVALID_AGENT_RUNTIME");
    }

    static ApplicationRuntime from(JsonNode definition, SessionMode mode) {
        var selected = from(definition);
        return selected == PI && mode == SessionMode.EXECUTION ? PI_NATIVE : selected;
    }

    static ApplicationRuntime byEngine(String engine) {
        for (var runtime : values()) if (runtime.engine.equals(engine)) return runtime;
        throw fail(409, "AGENT_RUNTIME_MISMATCH");
    }

    private String runner() { return this == AGENTSCOPE ? "harness" : id; }

    boolean available(JsonNode catalog, SessionMode mode) {
        if (!mode.setting.equals(catalog.path("sessionIsolation").textValue())
                || !catalog.path("runtimes").isArray()) return false;
        boolean found = false;
        for (var entry : catalog.path("runtimes")) {
            if (!id.equals(entry.path("id").textValue())) continue;
            if (found || !engine.equals(entry.path("engineId").textValue())
                    || !BooleanNode.TRUE.equals(entry.get("enabled"))
                    || !BooleanNode.TRUE.equals(entry.get("available"))) return false;
            if (mode.scoped() && (!runner().equals(entry.path("runner").textValue())
                    || !entry.path("capabilities").isArray())) return false;
            boolean execution = false, session = false;
            for (var capability : entry.path("capabilities")) {
                if ("execution-isolation".equals(capability.textValue())) execution = true;
                if ("session-isolation".equals(capability.textValue())) session = true;
            }
            if (execution != (mode == SessionMode.EXECUTION)
                    || session != (mode == SessionMode.REQUIRED)) return false;
            found = true;
        }
        return found;
    }

    void requireAvailable(OfficialServiceClient official) throws InterruptedException {
        checkCatalog(official, false);
    }

    String checkCatalog(OfficialServiceClient official, boolean scripts) throws InterruptedException {
        // The original direct AgentScope endpoint has no multi-runtime catalogue.
        if (this == AGENTSCOPE && !official.scoped()) return null;
        JsonNode catalog;
        try {
            catalog = official.request("GET", "/api/v1/runtimes", null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (Exception unavailable) {
            throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
        }
        if (!available(catalog, official.mode())) throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
        if (scripts && !BooleanNode.TRUE.equals(catalog.get("pythonAnalysis")))
            throw fail(403, "PYTHON_NOT_AUTHORIZED");
        String epoch = catalog.path("registrationEpoch").asText("");
        return official.scoped() && epoch.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}") ? epoch : null;
    }

    void verifyChat(JsonNode chat) {
        if (this != AGENTSCOPE && chat.path("agentId").asText("").isBlank())
            throw fail(502, "OFFICIAL_SCOPE_MISMATCH");
        verifyReceipt(chat);
    }

    boolean matchesChat(JsonNode chat, SessionMode mode) {
        return mode.matches(chat.path("sessionId").textValue(), chat.path("runtimeSessionId").textValue())
                && matchesBoundary(chat, mode)
                && (!mode.scoped() || runner().equals(chat.path("runner").textValue()));
    }

    private boolean matchesBoundary(JsonNode receipt, SessionMode mode) {
        if (!mode.scoped()) return !receipt.has("isolation");
        return mode.matchesIsolation(receipt.path("isolation").textValue())
                && id.equals(receipt.path("runtime").textValue())
                && engine.equals(receipt.path("engine").textValue());
    }

    boolean matchesTurn(JsonNode receipt, SessionMode mode, String chatId, String control, String runtime) {
        if (receipt == null || !receipt.isObject() || !matchesBoundary(receipt, mode)) return false;
        // Native services may omit correlation fields. Never accept conflicting ones.
        if (!mode.scoped()) return (!receipt.has("sessionId") || control.equals(receipt.path("sessionId").textValue()))
                && (!receipt.has("runtimeSessionId") || runtime.equals(receipt.path("runtimeSessionId").textValue()));
        return mode.matches(control, runtime) && control.equals(receipt.path("sessionId").textValue())
                && runtime.equals(receipt.path("runtimeSessionId").textValue())
                && chatId.equals(receipt.path("chatId").textValue())
                && BooleanNode.TRUE.equals(receipt.get("accepted"))
                && receipt.path("runId").isTextual()
                && receipt.path("runId").textValue().matches("[A-Za-z0-9_-]{1,128}");
    }

    void verifyReceipt(JsonNode receipt) {
        if (this == AGENTSCOPE && !receipt.has("runtime") && !receipt.has("engine")) return;
        if (!id.equals(receipt.path("runtime").textValue())
                || !engine.equals(receipt.path("engine").textValue()))
            throw fail(502, "AGENT_RUNTIME_MISMATCH");
    }
}
