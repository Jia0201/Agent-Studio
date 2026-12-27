package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.BuilderConversations;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;

/** Rebuild the API adapter for each command. Only a durable binding can resume the conversation. */
class BuilderConversationTest {
    private static long receiptRoot(Jdbc db, String id) throws Exception {
        var row = db.read(c -> Jdbc.one(c,
                "SELECT response_json AS root_ref FROM studio_biz_request_view WHERE request_key=?", id));
        assertNotNull(row);
        return Jdbc.number(row, "root_ref");
    }

    private static long nodeCount(Jdbc db, long root) throws Exception {
        return db.read(c -> Jdbc.number(Jdbc.one(c,
                "SELECT COUNT(*) AS total FROM studio_value_node WHERE root_id=?", root), "total"));
    }

    @Test
    void completingOpeningRemovesPendingNodesAndKeepsBinding() throws Exception {
        var fixture = BuilderRuntimeTest.fixture();
        var owner = fixture.actor().principal();
        var db = fixture.db();
        var store = new BuilderConversations(db);
        var id = Jdbc.id();
        var timeout = Duration.ofSeconds(90);
        var chat = JSON.createObjectNode().put("id", "first");
        long pending;
        try (var opening = store.acquire(owner, "card", id, fixture.deployment(), timeout)) {
            pending = receiptRoot(db, id);
            assertTrue(nodeCount(db, pending) > 0);
            opening.complete(chat);
            assertFalse(opening.release());
        }
        assertEquals(0, nodeCount(db, pending));
        assertNotEquals(pending, receiptRoot(db, id));
        try (var restored = store.acquire(owner, "card", id, fixture.deployment(), timeout)) {
            assertEquals(chat, restored.binding());
            assertFalse(restored.release());
        }
    }

    @Test
    void releasingOpeningRemovesPendingNodesAndReceipt() throws Exception {
        var fixture = BuilderRuntimeTest.fixture();
        var db = fixture.db();
        var store = new BuilderConversations(db);
        var id = Jdbc.id();
        long pending;
        try (var opening = store.acquire(fixture.actor().principal(), "card", id, fixture.deployment(),
                Duration.ofSeconds(90))) {
            assertNull(opening.binding());
            pending = receiptRoot(db, id);
            assertTrue(nodeCount(db, pending) > 0);
        }
        assertNull(db.read(c -> Jdbc.one(c, "SELECT 1 FROM studio_biz_request_view WHERE request_key=?", id)));
        assertEquals(0, nodeCount(db, pending));
        try (var retry = store.acquire(fixture.actor().principal(), "card", id, fixture.deployment(),
                Duration.ofSeconds(90))) {
            long next = receiptRoot(db, id);
            assertTrue(retry.release());
            assertFalse(retry.release());
            assertEquals(0, nodeCount(db, next));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedCompletionReleasesOnlyAnUncommittedOpening(boolean committed) throws Exception {
        var fixture = BuilderRuntimeTest.fixture();
        var db = fixture.db();
        var owner = fixture.actor().principal();
        var store = new BuilderConversations(db);
        var id = Jdbc.id();
        var timeout = Duration.ofSeconds(90);
        var chat = JSON.createObjectNode().put("id", "bound");
        var manager = (ConfigurableTransactionManager) db.transactionManager();
        var fault = new IllegalStateException("Simulated commit boundary failure");
        var listener = new TransactionExecutionListener() {
            @Override
            public void beforeCommit(TransactionExecution transaction) {
                if (!committed) throw fault;
            }

            @Override
            public void afterCommit(TransactionExecution transaction, Throwable failure) {
                if (committed && failure == null) throw fault;
            }
        };
        try (var opening = store.acquire(owner, "card", id, fixture.deployment(), timeout)) {
            long pending = receiptRoot(db, id);
            manager.addListener(listener);
            try {
                assertSame(fault, assertThrows(IllegalStateException.class, () -> opening.complete(chat)));
            } finally {
                manager.getTransactionExecutionListeners().remove(listener);
            }
            assertEquals(!committed, opening.release());
            assertEquals(0, nodeCount(db, pending));
        }
        try (var next = store.acquire(owner, "card", id, fixture.deployment(), timeout)) {
            assertEquals(committed ? chat : null, next.binding());
        }
    }

    @Test
    void replacingExpiredOpeningRemovesOnlyItsPendingNodes() throws Exception {
        var fixture = BuilderRuntimeTest.fixture();
        var owner = fixture.actor().principal();
        var db = fixture.db();
        var store = new BuilderConversations(db);
        var id = Jdbc.id();
        var timeout = Duration.ofSeconds(90);
        try (var stale = store.acquire(owner, "card", id, fixture.deployment(), timeout)) {
            long expired = receiptRoot(db, id);
            int changed = db.tx(c -> Jdbc.update(c,
                    "UPDATE studio_value_node SET value_text='0' WHERE root_id=? AND field_name='until'", expired));
            assertEquals(1, changed);
            try (var replacement = store.acquire(owner, "card", id, fixture.deployment(), timeout)) {
                assertNull(replacement.binding());
                long current = receiptRoot(db, id);
                assertNotEquals(expired, current);
                assertEquals(0, nodeCount(db, expired));
                assertEquals("BUILDER_DELIVERY_RESULT_UNKNOWN", assertThrows(ConfigurationStore.Failure.class,
                        () -> stale.complete(JSON.createObjectNode().put("id", "stale"))).getMessage());
                assertFalse(stale.release());
                assertEquals(current, receiptRoot(db, id));
                assertTrue(nodeCount(db, current) > 0);
                assertEquals("BUILDER_OPERATION_IN_PROGRESS", assertThrows(ConfigurationStore.Failure.class,
                        () -> store.acquire(owner, "card", id, fixture.deployment(), timeout)).getMessage());
            }
        }
    }

    @Test
    void firstCommandIsExclusiveAndOnlyItsOwnerCanResume() throws Exception {
        var fixture = BuilderRuntimeTest.fixture();
        var owner = fixture.actor().principal();
        var other = new WorkspacePrincipal(owner.tenantId(), Jdbc.id(), owner.userId());
        var id = Jdbc.id();
        var model = fixture.deployment();
        var timeout = Duration.ofSeconds(90);
        var store = new BuilderConversations(fixture.db());
        try (var first = store.acquire(owner, "card", id, model, timeout)) {
            assertNull(first.binding());
            assertEquals("BUILDER_OPERATION_IN_PROGRESS", assertThrows(ConfigurationStore.Failure.class,
                    () -> store.acquire(owner, "card", id, model, timeout)).getMessage());
        }
        var chat = JSON.createObjectNode().put("id", "first");
        try (var retry = store.acquire(owner, "card", id, model, timeout)) {
            assertNull(retry.binding());
            retry.complete(chat);
        }
        var restored = new BuilderConversations(fixture.db());
        try (var same = restored.acquire(owner, "card", id, model, timeout);
                var separate = restored.acquire(other, "card", id, model, timeout);
                var role = restored.acquire(owner, "skill", id, model, timeout);
                var fresh = restored.acquire(owner, "card", Jdbc.id(), model, timeout)) {
            assertEquals(chat, same.binding());
            assertNull(separate.binding());
            assertNull(role.binding());
            assertNull(fresh.binding());
        }
        assertEquals("BUILDER_DEFINITION_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                () -> restored.acquire(owner, "card", id, Jdbc.id(), timeout)).getMessage());
    }

    @ParameterizedTest
    @EnumSource(value = BuiltinAgent.class, names = {"CARD", "SKILL"})
    void editorCommandsReuseOneGatewayChat(BuiltinAgent role) throws Exception {
        var fixture = BuilderRuntimeTest.fixture();
        var actor = fixture.actor();
        var conversation = Jdbc.id();
        try (var stub = new BuilderGatewayStub(fixture, null, SessionMode.EXECUTION, role);
                var socket = new SkillTurnSocketFixture()) {
            String session = null;
            for (int i = 0; i < 2; i++) {
                stub.run = Jdbc.id();
                stub.builderTurn(socket, false);
                var runtime = stub.links.builderRuntime(fixture.resources());
                var records = (role == BuiltinAgent.CARD
                        ? BuilderRunRecords.forCard(null) : BuilderRunRecords.forSkill(null)).conversation(conversation);
                var result = role == BuiltinAgent.CARD
                        ? runtime.generateCard(actor, fixture.deployment(), "卡片设计", "卡片" + i, Jdbc.id(), records)
                        : runtime.generateSkill(actor, runtime.builderModel(actor, fixture.deployment()),
                                "编写技能", "技能" + i, Jdbc.id(), null, records);
                if (i == 0) session = result.sessionId();
                assertEquals(session, result.sessionId());
                assertEquals(stub.run, result.runId());
                var turn = JSON.createObjectNode();
                records.validated(turn);
                assertTrue(turn.path("records").findValuesAsText("step").contains("session_retained"));
                assertFalse(turn.has("runtimeBinding"));
            }
            assertEquals(1, stub.registrations.size());
            assertEquals(1, stub.chats.get());
            assertEquals(2, stub.turns.get());
            assertEquals(0, stub.deletes.get());
            assertEquals(0, stub.polls.get());
        }
    }
}
