package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.github.benmanes.caffeine.cache.Scheduler;
import io.agentstudio.contracts.GatewayTurnProtocol;
import io.agentstudio.platform.config.GatewaySocketSettings;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.concurrent.TimeUnit;

/** Bridges the durable admission receipt to the consumer, which may arrive on a different HTTP request. */
final class GatewayTurns {
    private record Key(WorkspacePrincipal principal, String session, String run) {}
    private record Pending(long after, GatewayTurnSocket connection) {}
    private final Cache<Key, Pending> waiting;
    private final OfficialServiceClient client;
    private final GatewaySocketSettings settings;

    static final class Rejected extends ConfigurationStore.Failure {
        Rejected(int status, String code) { super(status, code); }
    }

    static void checkRejection(JsonNode frame) {
        int status = GatewayTurnProtocol.rejectionStatus(frame);
        if (status != 0) throw new Rejected(status, frame.get("code").textValue());
    }

    GatewayTurns(OfficialServiceClient client, GatewaySocketSettings settings) {
        this.client = client;
        this.settings = settings;
        // A consumer removes the handle atomically. Only expiry or capacity eviction owns closing it.
        waiting = Caffeine.newBuilder()
                .maximumSize(settings.pendingLimit())
                .expireAfterWrite(settings.pendingSeconds(), TimeUnit.SECONDS)
                .scheduler(Scheduler.systemScheduler())
                .executor(Runnable::run)
                .evictionListener((Key key, Pending pending, RemovalCause cause) -> pending.connection().close())
                .build();
    }

    GatewaySocketSettings settings() { return settings; }

    static long beforeSequence(JsonNode receipt) {
        String seq = receipt.path("inputEventSeq").asText("");
        if (seq.matches("[1-9][0-9]{0,18}")) {
            try {
                return Long.parseLong(seq) - 1;
            } catch (NumberFormatException overflow) {
                // The gateway cursor must fit in a signed long.
            }
        }
        throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
    }

    JsonNode submit(WorkspacePrincipal principal, String chatId, JsonNode turn) throws Exception {
        var command = ConfigurationStore.JSON.createObjectNode().put("op", "submit").put("chatId", chatId);
        command.set("turn", turn);
        var ws = client.connect(principal, command, true, 0);
        boolean transferred = false;
        try {
            var receipt = ws.read(System.nanoTime() + TimeUnit.SECONDS.toNanos(settings.ackSeconds()));
            checkRejection(receipt);
            if (receipt == null || !receipt.path("accepted").isBoolean() || !receipt.get("accepted").booleanValue()
                    || !chatId.equals(receipt.path("chatId").textValue())
                    || !receipt.path("runId").isTextual() || receipt.get("runId").textValue().isBlank()
                    || !receipt.path("runtimeSessionId").isTextual() || receipt.get("runtimeSessionId").textValue().isBlank())
                throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
            var key = new Key(principal, receipt.get("runtimeSessionId").asText(), receipt.get("runId").asText());
            var pending = new Pending(beforeSequence(receipt), ws);
            transferred = waiting.asMap().putIfAbsent(key, pending) == null;
            return receipt;
        } finally {
            if (!transferred) ws.close();
        }
    }

    TurnStream follow(WorkspacePrincipal principal, String session, String run, long after) {
        if (after < 0 || session == null || !session.matches("[a-zA-Z0-9_-]{1,128}") || run == null || run.isBlank())
            throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
        var pending = waiting.asMap().remove(new Key(principal, session, run));
        if (pending != null && pending.after() != after) {
            pending.connection().close();
            pending = null;
        }
        return new TurnStream(settings, pending == null ? null : pending.connection(), after, (cursor, deadline) -> {
            var command = ConfigurationStore.JSON.createObjectNode().put("op", "subscribe")
                    .put("sessionId", session).put("after", Long.toString(cursor));
            return client.connect(principal, command, false, deadline);
        });
    }
}
