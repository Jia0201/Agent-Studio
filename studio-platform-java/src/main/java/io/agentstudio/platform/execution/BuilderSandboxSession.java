package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.Set;
import java.util.concurrent.TimeUnit;

/** One private builder turn. Never close or interrupt a session inferred from an untrusted event. */
final class BuilderSandboxSession {
    private static final Set<String> TERMINAL = Set.of(
            "session.status_idle", "session.interrupted", "session.error",
            "session.run_finished", "session.run_failed", "session.run_cancelled");
    private final OfficialServiceClient gateway;
    private final WorkspacePrincipal owner;
    private final String id;
    private String runId;
    private boolean finished;

    BuilderSandboxSession(OfficialServiceClient gateway, WorkspacePrincipal owner, JsonNode chat) {
        id = chat.path("runtimeSessionId").asText();
        if (!gateway.scoped() || !ApplicationRuntime.AGENTSCOPE.matchesChat(chat, gateway.mode()))
            throw unavailable(gateway);
        this.gateway = gateway;
        this.owner = owner;
    }

    static ConfigurationStore.Failure unavailable(OfficialServiceClient gateway) {
        return fail(503, gateway.isolated() ? "BUILDER_SESSION_SANDBOX_UNAVAILABLE" : "BUILDER_RUNTIME_UNAVAILABLE");
    }

    void submitted(JsonNode receipt, String chatId) {
        if (!ApplicationRuntime.AGENTSCOPE.matchesTurn(receipt, gateway.mode(), chatId, id, id))
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        runId = receipt.path("runId").textValue();
    }

    void verify(JsonNode events, JsonNode run, String context) {
        if (runId == null || !runId.equals(run.path("id").textValue()))
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        int inputs = 0, starts = 0;
        for (var event : events) {
            String type = LegacyExecutionProjection.type(event);
            if (event.has("sessionId") && !id.equals(event.path("sessionId").textValue()))
                throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            if ("session.status_created".equals(type)) continue;
            if (!runId.equals(event.at("/payload/run_id").textValue())
                    || event.has("runId") && !runId.equals(event.get("runId").textValue())
                    || event.has("run_id") && !runId.equals(event.get("run_id").textValue()))
                throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            if (TERMINAL.contains(type)) finished = true;
            if ("user.message".equals(type)) {
                if (!context.equals(event.at("/payload/text").textValue()))
                    throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
                inputs++;
            }
            if ("session.run_started".equals(type)) starts++;
        }
        if (inputs != 1 || starts != 1) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        if ("failed".equals(run.path("status").asText()) || "cancelled".equals(run.path("status").asText()))
            throw fail(502, "BUILDER_SANDBOX_EXECUTION_FAILED");
    }

    private void interrupt() throws Exception {
        var body = JSON.createObjectNode();
        body.putArray("events").addObject().put("type", "user.interrupt")
                .putObject("payload").put("run_id", runId);
        gateway.runtimeRequest(owner, "POST", "/api/sessions/" + id + "/events", body);
    }

    /** A busy rejection is definite. Do not replay a DELETE with an unknown outcome. */
    void close() {
        boolean interrupted = Thread.interrupted();
        try {
            if (runId != null && !finished) {
                try {
                    interrupt();
                } catch (InterruptedException stopped) {
                    interrupted = true;
                } catch (Exception unavailable) {
                    // A terminal run may still be closed, even if the interrupt was not acknowledged.
                }
            }
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try {
                    var response = gateway.request(owner, "DELETE", "/api/v1/sessions/" + id, null);
                    if ("closed".equals(response.path("status").textValue())) return;
                    break;
                } catch (ConfigurationStore.Failure refused) {
                    if (!"SANDBOX_SESSION_BUSY".equals(refused.getMessage()) || System.nanoTime() >= until)
                        break;
                    Thread.sleep(150);
                }
            }
        } catch (InterruptedException stopped) {
            interrupted = true;
        } catch (Exception unavailable) {
            // Only an explicit closed receipt is conclusive.
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
        throw fail(502, "BUILDER_SANDBOX_CLEANUP_UNCONFIRMED");
    }
}
