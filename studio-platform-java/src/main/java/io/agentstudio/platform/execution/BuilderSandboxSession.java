package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.springframework.util.backoff.BackOffExecution;
import org.springframework.util.backoff.ExponentialBackOff;

import java.util.Set;
import java.util.concurrent.TimeUnit;

/** One private builder turn. Never close or interrupt a session inferred from an untrusted event. */
final class BuilderSandboxSession {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BuilderSandboxSession.class);
    private static final Set<String> TERMINAL = Set.of(
            "session.status_idle", "session.interrupted", "session.error",
            "session.run_finished", "session.run_failed", "session.run_cancelled");
    private final OfficialServiceClient gateway;
    private final WorkspacePrincipal owner;
    private final String id;
    private final String chatId;
    private boolean claimed;
    private Receipt accepted;
    private String runId;
    private boolean finished;

    BuilderSandboxSession(OfficialServiceClient gateway, WorkspacePrincipal owner, JsonNode chat) {
        id = chat.path("runtimeSessionId").asText();
        chatId = chat.path("id").asText("");
        if (!gateway.scoped() || !chatId.matches("[A-Za-z0-9_-]{1,128}")
                || !ApplicationRuntime.AGENTSCOPE.matchesChat(chat, gateway.mode()))
            throw unavailable(gateway);
        this.gateway = gateway;
        this.owner = owner;
    }

    static ConfigurationStore.Failure unavailable(OfficialServiceClient gateway) {
        return fail(503, gateway.isolated() ? "BUILDER_SESSION_SANDBOX_UNAVAILABLE" : "BUILDER_RUNTIME_UNAVAILABLE");
    }

    record Receipt(String runId, long beforeSequence) {}

    // A private session has no public application link. Its owner and gateway are pinned at admission.
    synchronized String claim(OfficialServiceClient selected, WorkspacePrincipal principal) {
        if (selected != gateway || !owner.equals(principal) || claimed)
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        claimed = true;
        return chatId;
    }

    synchronized Receipt submitted(JsonNode receipt, JsonNode turn) {
        if (!claimed || runId != null
                || !ApplicationRuntime.AGENTSCOPE.matchesTurn(receipt, gateway.mode(), chatId, id, id)
                || turn.has("fileContext") && !turn.at("/fileContext/runId").equals(receipt.get("runId")))
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        runId = receipt.get("runId").textValue();
        accepted = new Receipt(runId, GatewayTurns.beforeSequence(receipt));
        return accepted;
    }

    synchronized String takeStream(OfficialServiceClient selected, WorkspacePrincipal principal, Receipt receipt) {
        if (selected != gateway || !owner.equals(principal) || accepted == null || accepted != receipt)
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        accepted = null;
        return id;
    }

    /** Check each frame before either the live preview or the durable projection sees it. */
    void verifyEvent(JsonNode event) {
        if (event.has("sessionId") && !id.equals(event.path("sessionId").textValue()))
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        if ("session.status_created".equals(LegacyExecutionProjection.type(event))) return;
        if (runId == null || !runId.equals(event.at("/payload/run_id").textValue())
                || event.has("runId") && !runId.equals(event.get("runId").textValue())
                || event.has("run_id") && !runId.equals(event.get("run_id").textValue()))
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
    }

    void verify(JsonNode events, JsonNode run, String context) {
        if (runId == null || !runId.equals(run.path("id").textValue()))
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        int inputs = 0, starts = 0;
        for (var event : events) {
            String type = LegacyExecutionProjection.type(event);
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

    void cancelUnfinished() {
        if (runId == null || finished) return;
        try {
            interrupt();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            LOG.warn("builder_interrupt_unconfirmed reason=interrupted");
        } catch (Exception unavailable) {
            LOG.warn("builder_interrupt_unconfirmed reason=unavailable");
        }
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
                    LOG.warn("builder_interrupt_unconfirmed reason=interrupted");
                } catch (Exception unavailable) {
                    LOG.warn("builder_interrupt_unconfirmed reason=unavailable");
                }
            }
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            var policy = new ExponentialBackOff(150L, 2.0);
            policy.setMaxInterval(1_000);
            policy.setMaxElapsedTime(5_000);
            var retry = policy.start();
            do {
                try {
                    var response = gateway.request(owner, "DELETE", "/api/v1/sessions/" + id, null);
                    if ("closed".equals(response.path("status").textValue())) return;
                    break;
                } catch (ConfigurationStore.Failure refused) {
                    if (!"SANDBOX_SESSION_BUSY".equals(refused.getMessage())) throw refused;
                    long delay = retry.nextBackOff();
                    if (delay == BackOffExecution.STOP
                            || TimeUnit.MILLISECONDS.toNanos(delay) >= until - System.nanoTime()) break;
                    Thread.sleep(delay);
                }
            } while (System.nanoTime() < until);
        } catch (InterruptedException stopped) {
            interrupted = true;
            throw cleanupFailure(stopped);
        } catch (Exception unavailable) {
            throw cleanupFailure(unavailable);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
        throw cleanupFailure(null);
    }

    private static ConfigurationStore.Failure cleanupFailure(Exception cause) {
        LOG.warn("builder_session_close_unconfirmed");
        var failure = fail(502, "BUILDER_SANDBOX_CLEANUP_UNCONFIRMED");
        if (cause != null) failure.initCause(cause);
        return failure;
    }
}
