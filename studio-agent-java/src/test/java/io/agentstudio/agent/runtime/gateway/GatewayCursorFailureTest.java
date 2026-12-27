package io.agentstudio.agent.runtime.gateway;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.agentstudio.agent.runtime.gateway.storage.RuntimeJournal;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Only the isolated in-memory journal, without a gateway listener or a model. */
final class GatewayCursorFailureTest extends GatewayResumeFixture {
    @Test void listenerFailureIsDistinctFromNormalCloseAndDoesNotUndoTheCommittedEvent() throws Exception {
        assumeTrue(mysqlFile == null && redisFile == null);
        String session = "exec_cursor";
        var chat = new RuntimeChatSession("chat_cursor", session, session, "agent", "tenant", "space",
                "Cursor", RuntimeKind.PI, Instant.now());
        var spec = new RuntimeAgentSpec("agent", "tenant", "space", "notes", "Notes", "model", "test",
                3, "ws", List.of(), List.of(), Map.of(), SessionNode.JSON.createObjectNode());
        try (var db = openLocalDatabase(); var store = storage()) {
            store.journal.create(new RuntimeJournal.Binding(chat, OWNER, spec));
            store.journal.begin(session, OWNER, "run");
            var failure = new IllegalArgumentException("private-listener-detail");
            try (var cursor = (GatewayPersistence.Cursor) store.subscribe(session, 0, event -> { throw failure; })) {
                var event = store.emit(session, "tool.call", "run", null, null, SessionNode.JSON.createObjectNode());
                var error = assertThrows(ExecutionException.class,
                        () -> cursor.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
                assertEquals("RUNTIME_STREAM_INTERRUPTED", error.getCause().getMessage());
                assertSame(failure, error.getCause().getCause());
                assertTrue(cursor.closed());
                assertEquals(event.seq(), store.list(session, 0, 5).get(0).seq());
            }
            var normal = (GatewayPersistence.Cursor) store.subscribe(session, 1, event -> fail());
            normal.close();
            assertNull(normal.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }
}
