package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.transport.HttpApi;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Validation and admission failures before the first progress frame retain ordinary HTTP errors. */
public final class BuilderEventStream implements HttpApi.EventStream {
    @FunctionalInterface
    public interface Command {
        JsonNode execute(Consumer<String> delta, Consumer<JsonNode> progress) throws Exception;
    }

    @FunctionalInterface
    public interface SkillCommand {
        JsonNode execute(Consumer<String> delta, Consumer<JsonNode> progress, Consumer<JsonNode> preview)
                throws Exception;
    }

    private final SkillCommand command;
    private final String terminalField;
    private final WorkspacePrincipal owner;
    private long checked = System.nanoTime();
    private boolean started;
    private boolean disconnected;
    private boolean revoked;

    BuilderEventStream(WorkspacePrincipal owner, Command command) {
        this(owner, (delta, progress, preview) -> command.execute(delta, progress), "session");
    }

    public static BuilderEventStream skill(WorkspacePrincipal owner, SkillCommand command) {
        return new BuilderEventStream(owner, command, "result");
    }

    private BuilderEventStream(WorkspacePrincipal owner, SkillCommand command, String terminalField) {
        this.terminalField = terminalField;
        this.owner = owner;
        this.command = command;
    }

    private boolean authorized(Callable<WorkspacePrincipal> current, boolean terminal) {
        if (revoked || disconnected) return false;
        if (!terminal && System.nanoTime() - checked < TimeUnit.SECONDS.toNanos(15)) return true;
        try {
            if (owner.equals(current.call())) {
                checked = System.nanoTime();
                return true;
            }
        } catch (Exception unavailable) {
            // A failed check must not disclose the previous workspace's reply or snapshot.
        }
        revoked = true;
        return false;
    }

    @Override
    public void write(HttpExchange exchange, Callable<WorkspacePrincipal> current) throws Exception {
        boolean draftProgress = "session".equals(terminalField)
                && "draft-progress".equals(exchange.getRequestHeaders().getFirst("Prefer"));
        try {
            var result = command.execute(text -> {
                if (authorized(current, false)) emit(exchange, Map.of("type", "delta", "text", text));
            }, record -> {
                if (!draftProgress && "draft".equals(record.path("step").asText())) return;
                if (authorized(current, false)) emit(exchange, Map.of("type", "progress", "record", record));
            }, patch -> {
                if (authorized(current, false)) emit(exchange, Map.of("type", "preview", "patch", patch));
            });
            if (authorized(current, true)) emit(exchange, Map.of("type", "done", terminalField, result));
            else if (revoked) throw new Failure(401, "UNAUTHENTICATED");
        } catch (Exception error) {
            if (!started) throw error;
            if (error instanceof Failure f && f.getMessage() != null
                    && f.getMessage().matches("[A-Z][A-Z0-9_]{1,95}")) {
                emit(exchange, Map.of("type", "error", "status", f.status, "error", f.getMessage()));
            } else {
                emit(exchange, Map.of("type", "error", "status", 500, "error", "BUILDER_OPERATION_FAILED"));
            }
        }
    }

    private void emit(HttpExchange exchange, Map<String, ?> frame) {
        if (disconnected) return;
        try {
            if (!started) {
                var headers = exchange.getResponseHeaders();
                headers.set("Content-Type", "text/event-stream; charset=utf-8");
                headers.set("Cache-Control", "no-cache, no-store");
                headers.set("X-Accel-Buffering", "no");
                headers.set("X-Content-Type-Options", "nosniff");
                started = true;
                exchange.sendResponseHeaders(200, 0);
            }
            var out = exchange.getResponseBody();
            out.write(("data: " + JSON.writeValueAsString(frame) + "\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException disconnectedClient) {
            // Finish the original claim even when the browser disconnects after admission.
            disconnected = true;
        }
    }
}
