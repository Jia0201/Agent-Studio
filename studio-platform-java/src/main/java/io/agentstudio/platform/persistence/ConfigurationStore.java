package io.agentstudio.platform.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.context.KnowledgeAccess;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.validation.RuntimePolicy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Instant;
import java.util.*;

import javax.sql.DataSource;

/** Platform configuration only. Run state, leases and execution events are not stored here. */
public class ConfigurationStore {
    public static final ObjectMapper JSON =
            new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final Jdbc database;

    public PlatformSchema schema() {
        return schema;
    }

    private final ContractValidator contract =
            new ContractValidator("agent-definition.v1.schema.json");

    public static class Failure extends RuntimeException {
        public final int status;

        public Failure(int status, String code) {
            super(code);
            this.status = status;
        }
    }

    @FunctionalInterface
    public interface FreezeHook {
        JsonNode freeze(WorkspacePrincipal principal, JsonNode definition) throws Exception;
    }

    private FreezeHook freezeHook = (principal, definition) -> definition;
    private KnowledgeAccess knowledge;

    public ConfigurationStore knowledge(KnowledgeAccess access) {
        this.knowledge = Objects.requireNonNull(access);
        return this;
    }

    public KnowledgeAccess knowledge() {
        return knowledge;
    }

    /** Shared retrieval is scoped to the entry member, never the union of a team's grants. */
    public static JsonNode knowledgeBindings(JsonNode definition) {
        var pins = JSON.createArrayNode();
        Set<String> seen = new HashSet<>();
        for (var member : definition.path("members")) {
            for (var pin : member.path("knowledgeBindings")) {
                if (!member.path("key").equals(definition.path("entryMemberKey")))
                    throw new Failure(422, "KNOWLEDGE_ENTRY_MEMBER_ONLY");
                if (!seen.add(pin.path("id").asText()))
                    throw new Failure(400, "DUPLICATE_RESOURCE_BINDING");
                pins.add(pin);
            }
        }
        return pins;
    }

    public ConfigurationStore freezeWith(FreezeHook hook) {
        this.freezeHook = java.util.Objects.requireNonNull(hook);
        return this;
    }

    private final PlatformSchema schema;

    public ConfigurationStore(DataSource dataSource) {
        this(dataSource, PlatformSchema.CURRENT);
    }

    public ConfigurationStore(DataSource dataSource, PlatformSchema schema) {
        this.schema = schema;
        this.database = new Jdbc(dataSource, schema);
    }

    public JsonNode save(
            WorkspacePrincipal principal,
            String id,
            Long expectedRevision,
            String key,
            JsonNode definition)
            throws Exception {
        return save(principal, id, expectedRevision, key, definition, (connection, response) -> {});
    }

    @FunctionalInterface
    public interface OnSaved {
        void record(Connection connection, JsonNode saved) throws Exception;
    }

    /** Persist associated state within the original write transaction, never on replay. */
    public JsonNode save(
            WorkspacePrincipal principal,
            String id,
            Long expectedRevision,
            String key,
            JsonNode definition,
            OnSaved onSaved)
            throws Exception {
        validate(definition);
        if (key == null || !key.matches("[A-Za-z0-9_-]{1,64}"))
            throw new Failure(400, "IDEMPOTENCY_KEY_REQUIRED");
        if (id != null && (expectedRevision == null || expectedRevision < 1))
            throw new Failure(400, "EXPECTED_REVISION_REQUIRED");
        String encoded = JSON.writeValueAsString(JSON.convertValue(definition, Object.class));
        String digest = hash((id == null ? "create" : id + ":" + expectedRevision) + ":" + encoded);
        // Free the request lookup connection before resource compilation borrows from the same
        // pool.
        // The write transaction below rechecks replay, so concurrent identical saves still commit
        // once.
        try (var lookup = database.connection()) {
            JsonNode existing = replay(lookup, principal, key, digest);
            if (existing != null) return existing;
        }
        definition = freezeHook.freeze(principal, definition);
        validate(definition);
        var pins = knowledgeBindings(definition);
        if (!pins.isEmpty()) {
            if (knowledge == null) throw new Failure(503, "KNOWLEDGE_UNAVAILABLE");
            knowledge.require(principal, pins);
        }
        encoded = JSON.writeValueAsString(JSON.convertValue(definition, Object.class));
        try (var connection = database.connection()) {
            connection.setAutoCommit(false);
            try {
                JsonNode existing = replay(connection, principal, key, digest);
                if (existing != null) {
                    connection.rollback();
                    return existing;
                }
                if (id == null) {
                    id = UUID.randomUUID().toString();
                    Jdbc.update(
                            connection,
                            "INSERT INTO studio_agent_app_view"
                                + " (tenant_id,workspace_id,agent_id,current_revision,created_by)"
                                + " VALUES (?,?,?,?,?)",
                            principal.tenantId(),
                            principal.workspaceId(),
                            id,
                            1,
                            principal.userId());
                } else {
                    try (var statement =
                            connection.prepareStatement(
                                    "UPDATE studio_agent_app_view SET current_revision=current_revision+1"
                                        + " WHERE tenant_id=? AND workspace_id=? AND agent_id=? AND"
                                        + " current_revision=? AND created_by=?")) {
                        bindScope(statement, principal);
                        statement.setString(3, id);
                        statement.setLong(4, expectedRevision);
                        statement.setString(5, principal.userId());
                        if (statement.executeUpdate() != 1)
                            throw new Failure(409, "REVISION_CONFLICT");
                    }
                }
                long revision = expectedRevision == null ? 1 : Math.addExact(expectedRevision, 1);
                String createdAt = Instant.now().toString();
                Jdbc.update(
                        connection,
                        "INSERT INTO studio_agent_config_view"
                            + " (tenant_id,workspace_id,agent_id,revision,definition_json,content_sha256,created_at,created_by)"
                            + " VALUES (?,?,?,?,?,?,?,?)",
                        principal.tenantId(),
                        principal.workspaceId(),
                        id,
                        revision,
                        Jdbc.document(connection, encoded),
                        hash(encoded),
                        createdAt,
                        principal.userId());
                BusinessLinks.agent(connection, principal.tenantId(), principal.workspaceId(),
                        id, revision, definition);
                ObjectNode response =
                        JSON.createObjectNode()
                                .put("id", id)
                                .put("revision", Long.toString(revision))
                                .put("status", "pending_publication")
                                .put("contentSha256", hash(encoded))
                                .put("createdAt", createdAt);
                response.set("definition", definition);
                Jdbc.update(
                        connection,
                        "INSERT INTO studio_agent_request_view"
                            + " (tenant_id,workspace_id,user_id,request_key,request_sha256,response_json)"
                            + " VALUES (?,?,?,?,?,?)",
                        principal.tenantId(),
                        principal.workspaceId(),
                        principal.userId(),
                        key,
                        digest,
                        Jdbc.document(connection, JSON.writeValueAsString(response)));
                onSaved.record(connection, response);
                connection.commit();
                return response;
            } catch (SQLException e) {
                connection.rollback();
                // A concurrent retry may have committed the same key. Read its immutable response;
                // never re-execute a mutation after an ambiguous commit.
                if ("23000".equals(e.getSQLState()) || "23505".equals(e.getSQLState())) {
                    JsonNode response = replay(connection, principal, key, digest);
                    if (response != null) return response;
                }
                throw e;
            } catch (Exception e) {
                connection.rollback();
                throw e;
            }
        }
    }

    public void delete(WorkspacePrincipal principal, String id) throws Exception {
        try (var connection = database.connection()) {
            connection.setAutoCommit(false);
            try {
                try (var check =
                        connection.prepareStatement(
                                "SELECT agent_id FROM studio_agent_app WHERE tenant_id=? AND"
                                    + " space_id=? AND agent_id=? AND created_by=?")) {
                    bindScope(check, principal);
                    check.setString(3, id);
                    check.setString(4, principal.userId());
                    try (var rows = check.executeQuery()) {
                        if (!rows.next()) throw new Failure(404, "AGENT_NOT_FOUND");
                    }
                }
                Jdbc.update(
                        connection,
                        "DELETE FROM studio_agent_delivery WHERE tenant_id=? AND space_id=? AND"
                            + " session_id IN (SELECT session_id FROM studio_agent_session WHERE"
                            + " tenant_id=? AND space_id=? AND agent_id=?)",
                        principal.tenantId(),
                        principal.workspaceId(),
                        principal.tenantId(),
                        principal.workspaceId(),
                        id);
                for (String table :
                        List.of(
                                "studio_agent_session",
                                "studio_agent_deployment",
                                "studio_agent_deploy_log",
                                "studio_agent_release",
                                "studio_agent_strategy",
                                "studio_agent_delegation",
                                "studio_agent_binding",
                                "studio_agent_member",
                                "studio_agent_config")) {
                    Jdbc.update(
                            connection,
                            "DELETE FROM "
                                    + table
                                    + " WHERE tenant_id=? AND space_id=? AND agent_id=?",
                            principal.tenantId(),
                            principal.workspaceId(),
                            id);
                }
                int deleted =
                        Jdbc.update(
                                connection,
                                "DELETE FROM studio_agent_app WHERE tenant_id=? AND space_id=? AND"
                                    + " agent_id=? AND created_by=?",
                                principal.tenantId(),
                                principal.workspaceId(),
                                id,
                                principal.userId());
                if (deleted != 1) throw new Failure(404, "AGENT_NOT_FOUND");
                connection.commit();
            } catch (Exception e) {
                connection.rollback();
                throw e;
            }
        }
    }

    public JsonNode get(WorkspacePrincipal principal, String id, Long revision) throws Exception {
        String sql =
                "SELECT"
                    + " r.tenant_id,r.workspace_id,r.agent_id,r.revision,r.definition_json,r.content_sha256,r.created_at,r.created_by"
                    + AgentStrategy.COLUMNS
                    + " FROM studio_agent_config_view r"
                    + AgentStrategy.JOIN
                    + " JOIN studio_agent_app_view a ON"
                    + " r.tenant_id=a.tenant_id AND r.workspace_id=a.workspace_id AND"
                    + " r.agent_id=a.agent_id WHERE r.tenant_id=? AND r.workspace_id=? AND"
                    + " r.agent_id=? AND a.created_by=? AND r.revision="
                        + (revision == null ? "a.current_revision" : "?");
        try (var connection = database.connection();
                var statement = connection.prepareStatement(sql)) {
            bindScope(statement, principal);
            statement.setString(3, id);
            statement.setString(4, principal.userId());
            if (revision != null) statement.setLong(5, revision);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) throw new Failure(404, "AGENT_NOT_FOUND");
                ObjectNode result =
                        JSON.createObjectNode()
                                .put("id", id)
                                .put("revision", Long.toString(rows.getLong("revision")))
                                .put("status", "pending_publication")
                                .put("contentSha256", rows.getString("content_sha256"))
                                .put("createdAt", rows.getString("created_at"));
                result.set(
                        "definition",
                        JSON.readTree(
                                RelationalValues.read(
                                        connection, rows.getObject("definition_json"))));
                AgentStrategy.verify(rows, result.path("definition"));
                return result;
            }
        }
    }

    public JsonNode list(WorkspacePrincipal principal) throws Exception {
        var items = JSON.createArrayNode();
        try (var connection = database.connection();
                var statement =
                        connection.prepareStatement(
                                "SELECT r.agent_id,r.revision,"
                                        + "r.agent_name"
                                        + ",r.created_at FROM studio_agent_app_view a JOIN"
                                        + " studio_agent_config_view r ON a.tenant_id=r.tenant_id"
                                        + " AND a.workspace_id=r.workspace_id AND"
                                        + " a.agent_id=r.agent_id AND a.current_revision=r.revision"
                                        + " WHERE a.tenant_id=? AND a.workspace_id=? AND"
                                        + " a.created_by=? ORDER BY r.created_at DESC LIMIT 100")) {
            bindScope(statement, principal);
            statement.setString(3, principal.userId());
            try (var rows = statement.executeQuery()) {
                while (rows.next())
                    items.addObject()
                            .put("id", rows.getString("agent_id"))
                            .put("name", rows.getString("agent_name"))
                            .put("revision", Long.toString(rows.getLong("revision")))
                            .put("createdAt", rows.getString("created_at"))
                            .put("status", "pending_publication");
            }
        }
        return items;
    }

    private JsonNode replay(
            Connection connection, WorkspacePrincipal principal, String key, String digest)
            throws Exception {
        try (var statement =
                connection.prepareStatement(
                        "SELECT request_sha256,response_json FROM studio_agent_request_view WHERE"
                            + " tenant_id=? AND workspace_id=? AND user_id=? AND request_key=?")) {
            bindScope(statement, principal);
            statement.setString(3, principal.userId());
            statement.setString(4, key);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                if (!digest.equals(rows.getString(1)))
                    throw new Failure(409, "IDEMPOTENCY_CONFLICT");
                return JSON.readTree(RelationalValues.read(connection, rows.getObject(2)));
            }
        }
    }

    private void validate(JsonNode definition) {
        ConfigurationSecrets.check(definition);
        if (!contract.valid(definition)) throw new Failure(400, "INVALID_AGENT_DEFINITION");
        RuntimePolicy.validate(definition);
        AgentStrategy.validate(definition);
        Set<String> keys = new HashSet<>();
        for (var member : definition.path("members"))
            if (!keys.add(member.path("key").asText())) throw new Failure(400, "DUPLICATE_MEMBER");
        if (!keys.contains(definition.path("entryMemberKey").asText()))
            throw new Failure(400, "ENTRY_MEMBER_MISSING");
        for (var member : definition.path("members"))
            for (var target : member.path("allowTargets"))
                if (!keys.contains(target.asText())
                        || target.asText().equals(member.path("key").asText()))
                    throw new Failure(400, "INVALID_DELEGATION_TARGET");
    }

    private static void bindScope(PreparedStatement statement, WorkspacePrincipal principal)
            throws SQLException {
        statement.setString(1, principal.tenantId());
        statement.setString(2, principal.workspaceId());
    }

    public static String hash(String value) throws Exception {
        return HexFormat.of()
                .formatHex(
                        MessageDigest.getInstance("SHA-256")
                                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
