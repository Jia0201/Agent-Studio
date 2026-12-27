package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.context.WorkspacePrincipal;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.Duration;

/** The durable receipt for opening a private assistant chat. No commands or answers are stored here. */
public final class BuilderConversations {
    private final Jdbc db;

    public BuilderConversations(Jdbc db) {
        this.db = db;
    }

    private record Key(String actor, String scope, String conversation, String deployment) {}

    private record Receipt(String digest, Object root) {
        boolean replace(Connection c, Key key, Receipt next) throws SQLException {
            int changed = update(c, """
                    UPDATE studio_biz_request_view SET digest=?,response_json=?
                     WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=? AND response_json=?
                    """, next.digest(), next.root(), key.actor(), key.scope(), key.conversation(), digest, root);
            if (changed != 1) return false;
            removeNodes(c);
            return true;
        }

        void removeNodes(Connection c) throws SQLException {
            // The pending document belongs only to this reservation.
            update(c, "DELETE FROM studio_value_node WHERE root_id=?", root);
        }
    }

    private static Receipt reference(Connection c, Key key) throws SQLException {
        var row = one(c, """
                SELECT digest,response_json AS root_ref FROM studio_biz_request_view
                 WHERE actor_id=? AND scope_id=? AND request_key=?
                """, key.actor(), key.scope(), key.conversation());
        return row == null ? null : new Receipt(text(row, "digest"), row.get("root_ref"));
    }

    private record Saved(Receipt receipt, JsonNode value) {}

    private static Saved readReceipt(Connection c, Key key) throws Exception {
        var receipt = reference(c, key);
        if (receipt == null) return null;
        String value;
        try {
            value = RelationalValues.read(c, receipt.root());
        } catch (SQLException failure) {
            // A concurrent owner may have retired the pending root between the two reads.
            // Retry only a changed reference, once. Completed chats never need a lock.
            var current = reference(c, key);
            if (receipt.equals(current)) throw failure;
            if (current == null) return null;
            receipt = current;
            value = RelationalValues.read(c, receipt.root());
        }
        return new Saved(receipt, JSON.readTree(value));
    }

    /** Only a first turn reserves a row. The gateway serializes turns on an already bound chat. */
    public Opening acquire(WorkspacePrincipal owner, String role, String conversation, String deployment,
            Duration timeout) throws Exception {
        var key = new Key(owner.userId(), hash(String.join("/", "builtin-chat-v1", owner.tenantId(),
                owner.workspaceId(), role)), conversation, deployment);
        var previous = db.read(c -> readReceipt(c, key));
        long now = System.currentTimeMillis();
        if (previous != null) {
            var saved = previous.value();
            if (!deployment.equals(saved.path("deployment").textValue()))
                throw fail(409, "BUILDER_DEFINITION_MISMATCH");
            if (saved.get("chat") instanceof ObjectNode binding)
                return new Opening(key, null, binding);
            if (!saved.path("until").isIntegralNumber() || saved.path("until").longValue() > now)
                throw fail(409, "BUILDER_OPERATION_IN_PROGRESS");
        }

        // A crashed first caller may be replaced after its entire execution deadline plus cleanup.
        String token = hash(id());
        var pending = JSON.createObjectNode().put("deployment", deployment)
                .put("until", now + timeout.toMillis() + 30_000);
        try {
            var reserved = db.tx(c -> {
                var receipt = new Receipt(token, document(c, json(pending)));
                boolean changed = previous == null
                        ? update(c, """
                                INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)
                                VALUES (?,?,?,?,?)
                                """, key.actor(), key.scope(), conversation, token, receipt.root()) == 1
                        : previous.receipt().replace(c, key, receipt);
                if (!changed) throw fail(409, "BUILDER_OPERATION_IN_PROGRESS");
                return receipt;
            });
            return new Opening(key, reserved, null);
        } catch (SQLIntegrityConstraintViolationException raced) {
            if (raced.getErrorCode() != 1062 && !"23505".equals(raced.getSQLState())) throw raced;
            throw fail(409, "BUILDER_OPERATION_IN_PROGRESS");
        }
    }

    public final class Opening implements AutoCloseable {
        private final Key key;
        private Receipt pending;
        private final ObjectNode binding;

        private Opening(Key key, Receipt pending, ObjectNode binding) {
            this.key = key;
            this.pending = pending;
            this.binding = binding;
        }

        public ObjectNode binding() { return binding; }

        public void complete(JsonNode chat) throws Exception {
            if (pending == null) return;
            var receipt = JSON.createObjectNode().put("deployment", key.deployment());
            receipt.set("chat", chat);
            String value = json(receipt);
            db.tx(c -> {
                if (!pending.replace(c, key, new Receipt(hash(value), document(c, value))))
                    throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
                return null;
            });
            pending = null;
        }

        /** True only when this opening removed its own still-pending reservation. */
        public boolean release() throws Exception {
            if (pending == null) return false;
            var reservation = pending;
            // A lost acknowledgement must not cause close() to submit a second release.
            pending = null;
            return db.tx(c -> {
                int removed = update(c, """
                        DELETE FROM studio_biz_request_view
                         WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=? AND response_json=?
                        """, key.actor(), key.scope(), key.conversation(), reservation.digest(), reservation.root());
                if (removed != 1) return false;
                reservation.removeNodes(c);
                return true;
            });
        }

        @Override
        public void close() throws Exception {
            release();
        }
    }
}
