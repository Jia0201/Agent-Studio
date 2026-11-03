package io.agentstudio.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.ContractValidator;
import java.sql.*;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import javax.sql.DataSource;

/** Platform configuration only. Run state, leases and execution events are not stored here. */
public final class ConfigurationStore {
    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final DataSource dataSource;
    private final ContractValidator contract = new ContractValidator("agent-definition.v1.schema.json");
    public static final class Failure extends RuntimeException {
        public final int status;
        public Failure(int status, String code) { super(code); this.status = status; }
    }
    @FunctionalInterface public interface FreezeHook { JsonNode freeze(PlatformServer.Principal principal,JsonNode definition)throws Exception; }
    private FreezeHook freezeHook=(principal,definition)->definition;
    public ConfigurationStore freezeWith(FreezeHook hook){this.freezeHook=java.util.Objects.requireNonNull(hook);return this;}
    public ConfigurationStore(DataSource dataSource) { this.dataSource = dataSource; }

    public JsonNode save(PlatformServer.Principal principal, String id, Long expectedRevision, String key, JsonNode definition) throws Exception {
        validate(definition);
        if (key == null || !key.matches("[A-Za-z0-9_-]{1,64}")) throw new Failure(400,"IDEMPOTENCY_KEY_REQUIRED");
        if (id != null && (expectedRevision == null || expectedRevision < 1)) throw new Failure(400,"EXPECTED_REVISION_REQUIRED");
        String encoded = JSON.writeValueAsString(JSON.convertValue(definition, Object.class));
        String digest = hash((id == null ? "create" : id + ":" + expectedRevision) + ":" + encoded);
        // Free the request lookup connection before resource compilation borrows from the same pool.
        // The write transaction below rechecks replay, so concurrent identical saves still commit once.
        try(var lookup=dataSource.getConnection()){
            JsonNode existing=replay(lookup,principal,key,digest);if(existing!=null)return existing;
        }
        definition=freezeHook.freeze(principal,definition);validate(definition);
        encoded=JSON.writeValueAsString(JSON.convertValue(definition,Object.class));
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                JsonNode existing = replay(connection, principal, key, digest);
                if (existing != null) { connection.rollback(); return existing; }
                if (id == null) {
                    id = UUID.randomUUID().toString();
                    try (var statement = connection.prepareStatement("INSERT INTO studio_v2_agent VALUES (?,?,?,?,?)")) {
                        bindScope(statement, principal); statement.setString(3,id); statement.setLong(4,1); statement.setString(5,principal.userId()); statement.executeUpdate();
                    }
                } else {
                    try (var statement = connection.prepareStatement("UPDATE studio_v2_agent SET current_revision=current_revision+1 WHERE tenant_id=? AND workspace_id=? AND agent_id=? AND current_revision=? AND created_by=?")) {
                        bindScope(statement,principal); statement.setString(3,id); statement.setLong(4,expectedRevision); statement.setString(5,principal.userId());
                        if (statement.executeUpdate() != 1) throw new Failure(409,"REVISION_CONFLICT");
                    }
                }
                long revision = expectedRevision == null ? 1 : Math.addExact(expectedRevision, 1);
                String createdAt = Instant.now().toString();
                try (var statement = connection.prepareStatement("INSERT INTO studio_v2_agent_revision VALUES (?,?,?,?,?,?,?,?)")) {
                    bindScope(statement,principal); statement.setString(3,id); statement.setLong(4,revision); statement.setString(5,encoded); statement.setString(6,hash(encoded)); statement.setString(7,createdAt); statement.setString(8,principal.userId()); statement.executeUpdate();
                }
                ObjectNode response = JSON.createObjectNode().put("id",id).put("revision",Long.toString(revision)).put("status","pending_publication").put("contentSha256",hash(encoded)).put("createdAt",createdAt);
                response.set("definition",definition);
                try (var statement = connection.prepareStatement("INSERT INTO studio_v2_request VALUES (?,?,?,?,?,?)")) {
                    bindScope(statement,principal); statement.setString(3,principal.userId()); statement.setString(4,key); statement.setString(5,digest); statement.setString(6,JSON.writeValueAsString(response)); statement.executeUpdate();
                }
                connection.commit(); return response;
            } catch (SQLException e) {
                connection.rollback();
                // A concurrent retry may have committed the same key. Read its immutable response;
                // never re-execute a mutation after an ambiguous commit.
                if ("23000".equals(e.getSQLState()) || "23505".equals(e.getSQLState())) {
                    JsonNode response = replay(connection,principal,key,digest);
                    if (response != null) return response;
                }
                throw e;
            } catch (Exception e) { connection.rollback(); throw e; }
        }
    }

    public JsonNode get(PlatformServer.Principal principal, String id, Long revision) throws Exception {
        String sql = "SELECT r.* FROM studio_v2_agent_revision r JOIN studio_v2_agent a ON r.tenant_id=a.tenant_id AND r.workspace_id=a.workspace_id AND r.agent_id=a.agent_id WHERE r.tenant_id=? AND r.workspace_id=? AND r.agent_id=? AND a.created_by=? AND r.revision=" + (revision == null ? "a.current_revision" : "?");
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
            bindScope(statement,principal); statement.setString(3,id); statement.setString(4,principal.userId()); if (revision != null) statement.setLong(5,revision);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) throw new Failure(404,"AGENT_NOT_FOUND");
                ObjectNode result = JSON.createObjectNode().put("id",id).put("revision",Long.toString(rows.getLong("revision"))).put("status","pending_publication").put("contentSha256",rows.getString("content_sha256")).put("createdAt",rows.getString("created_at"));
                result.set("definition", JSON.readTree(rows.getString("definition_json"))); return result;
            }
        }
    }
    public JsonNode list(PlatformServer.Principal principal) throws Exception {
        var items=JSON.createArrayNode();
        try(var connection=dataSource.getConnection();var statement=connection.prepareStatement("SELECT r.agent_id,r.revision,r.definition_json,r.created_at FROM studio_v2_agent a JOIN studio_v2_agent_revision r ON a.tenant_id=r.tenant_id AND a.workspace_id=r.workspace_id AND a.agent_id=r.agent_id AND a.current_revision=r.revision WHERE a.tenant_id=? AND a.workspace_id=? AND a.created_by=? ORDER BY r.created_at DESC LIMIT 100")) {
            bindScope(statement,principal); statement.setString(3,principal.userId());
            try(var rows=statement.executeQuery()){while(rows.next())items.addObject().put("id",rows.getString("agent_id")).put("name",JSON.readTree(rows.getString("definition_json")).path("name").asText()).put("revision",Long.toString(rows.getLong("revision"))).put("createdAt",rows.getString("created_at")).put("status","pending_publication");}
        }
        return items;
    }
    private JsonNode replay(Connection connection, PlatformServer.Principal principal, String key, String digest) throws Exception {
        try (var statement = connection.prepareStatement("SELECT request_sha256,response_json FROM studio_v2_request WHERE tenant_id=? AND workspace_id=? AND user_id=? AND request_key=?")) {
            bindScope(statement,principal); statement.setString(3,principal.userId()); statement.setString(4,key);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                if (!digest.equals(rows.getString(1))) throw new Failure(409,"IDEMPOTENCY_CONFLICT");
                return JSON.readTree(rows.getString(2));
            }
        }
    }
    private void validate(JsonNode definition) {
        if (!contract.valid(definition)) throw new Failure(400,"INVALID_AGENT_DEFINITION");
        Set<String> keys = new HashSet<>();
        for (var member : definition.path("members")) if (!keys.add(member.path("key").asText())) throw new Failure(400,"DUPLICATE_MEMBER");
        if (!keys.contains(definition.path("entryMemberKey").asText())) throw new Failure(400,"ENTRY_MEMBER_MISSING");
        for (var member : definition.path("members")) for (var target : member.path("allowTargets"))
            if (!keys.contains(target.asText()) || target.asText().equals(member.path("key").asText())) throw new Failure(400,"INVALID_DELEGATION_TARGET");
    }
    private static void bindScope(PreparedStatement statement, PlatformServer.Principal principal) throws SQLException { statement.setString(1,principal.tenantId()); statement.setString(2,principal.workspaceId()); }
    static String hash(String value) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
}
