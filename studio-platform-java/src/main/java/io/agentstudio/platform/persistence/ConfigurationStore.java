package io.agentstudio.platform.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.commons.logging.JdbcTiming.SavePhase;
import io.agentstudio.platform.context.KnowledgeAccess;
import io.agentstudio.platform.context.WorkspacePrincipal;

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

    private FreezeHook freezeHook = (principal, definition) -> {
        // Without the resource resolver we cannot bind a role to an authenticated deployment.
        DefinitionPolicy.requireRoleGateway(definition, false);
        return definition;
    };
    private KnowledgeAccess knowledge;
    private ToolReferences.StaticMcp staticMcp = (owner, agentId, pin) -> false;

    public void staticMcp(ToolReferences.StaticMcp catalog) {
        staticMcp = Objects.requireNonNull(catalog);
    }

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

    private java.util.function.BiConsumer<WorkspacePrincipal, JsonNode> onCommitted = (owner, saved) -> {};

    /** The runtime must not observe pending writes or borrow a connection from inside the save transaction. */
    public void afterSave(java.util.function.BiConsumer<WorkspacePrincipal, JsonNode> listener) {
        onCommitted = Objects.requireNonNull(listener);
    }

    private final PlatformSchema schema;

    public ConfigurationStore(DataSource dataSource) {
        this(dataSource, PlatformSchema.CURRENT);
    }

    public ConfigurationStore(DataSource dataSource, PlatformSchema schema) {
        this(new Jdbc(dataSource, schema));
    }

    public ConfigurationStore(Jdbc database) {
        this.database = Objects.requireNonNull(database);
        this.schema = database.schema;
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
        JdbcTiming.savePhase(SavePhase.VALIDATE);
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
        JdbcTiming.savePhase(SavePhase.STORE_REPLAY);
        try (var lookup = database.connection()) {
            JsonNode existing = replay(lookup, principal, key, digest);
            if (existing != null) return existing;
        }
        JdbcTiming.savePhase(SavePhase.FREEZE);
        definition = freezeHook.freeze(principal, definition);
        validate(definition);
        var pins = knowledgeBindings(definition);
        if (!pins.isEmpty()) {
            if (knowledge == null) throw new Failure(503, "KNOWLEDGE_UNAVAILABLE");
            knowledge.require(principal, pins);
        }
        encoded = JSON.writeValueAsString(JSON.convertValue(definition, Object.class));
        JsonNode committed;
        JdbcTiming.savePhase(SavePhase.TX_REPLAY);
        try (var connection = database.connection()) {
            connection.setAutoCommit(false);
            try {
                JsonNode existing = replay(connection, principal, key, digest);
                if (existing != null) {
                    connection.rollback();
                    return existing;
                }
                JdbcTiming.savePhase(SavePhase.WRITE);
                ToolReferences.lockBindings(connection, principal, id, definition, staticMcp);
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
                JdbcTiming.savePhase(SavePhase.LINKS);
                BusinessLinks.agent(connection, principal.tenantId(), principal.workspaceId(),
                        id, revision, definition);
                JdbcTiming.savePhase(SavePhase.RECEIPT);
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
                JdbcTiming.savePhase(SavePhase.COMMIT);
                connection.commit();
                committed = response;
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
        JdbcTiming.savePhase(SavePhase.PRELOAD);
        onCommitted.accept(principal, committed);
        return committed;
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
        return load(principal, id, revision, null).value();
    }

    /** Request-local proof of a scoped, strategy-checked read. Never populated from request JSON. */
    public static final class Revision {
        private final WorkspacePrincipal owner;
        private final JsonNode value;

        private final JsonNode registration;

        private Revision(WorkspacePrincipal owner, JsonNode value) {
            this(owner, value, null);
        }

        private Revision(WorkspacePrincipal owner, JsonNode value, JsonNode registration) {
            this.owner = owner;
            this.value = value;
            this.registration = registration;
        }

        public JsonNode registration() { return registration == null ? null : registration.deepCopy(); }

        public WorkspacePrincipal owner() { return owner; }
        public JsonNode saved() { return value.deepCopy(); }
    }

    public Revision byVersion(WorkspacePrincipal principal, String version) throws Exception {
        return new Revision(principal, load(principal, null, null, Objects.requireNonNull(version)).value());
    }

    public Revision forDebug(WorkspacePrincipal principal, String version) throws Exception {
        var requested = load(principal, null, null, Objects.requireNonNull(version));
        if (requested.current()) return new Revision(principal, requested.value());
        var current = get(principal, requested.value().get("id").asText(), null);
        return new Revision(principal, DefinitionPolicy.gatewayRoles(current.get("definition"))
                ? current : requested.value());
    }

    public Revision byRevision(WorkspacePrincipal principal, String id, long revision) throws Exception {
        return new Revision(principal, get(principal, id, revision));
    }

    public Revision currentRevision(WorkspacePrincipal principal, String id) throws Exception {
        return new Revision(principal, get(principal, id, null));
    }

    public record PlazaDeployment(String releaseId, Revision revision) {}

    private static final String REVISION_COLUMNS =
            "r.agent_id,r.revision,r.definition_json,r.content_sha256,r.created_at" + AgentStrategy.COLUMNS;

    // Expand each root separately through (root_id, position_no). Joining the two node sets
    // independently would multiply the definition's row count by the receipt's row count.
    private static final String PLAZA_DEPLOYMENT = """
            SELECT d.release_id,p.configuration_hash,p.load_receipt_json,%s,
                   doc.part,n.id,n.parent_id,n.position_no,n.field_name,n.value_type,n.value_text
              FROM studio_agent_deployment_view d
              JOIN studio_agent_release_view p ON p.id=d.release_id AND p.tenant_id=d.tenant_id
               AND p.space_id=d.space_id AND p.user_id=d.user_id AND p.agent_id=d.agent_id
              JOIN studio_agent_app_view a ON a.tenant_id=d.tenant_id AND a.workspace_id=d.space_id
               AND a.agent_id=d.agent_id AND a.created_by=d.user_id
              LEFT JOIN studio_agent_config_view r ON r.tenant_id=d.tenant_id AND r.workspace_id=d.space_id
               AND r.agent_id=d.agent_id AND r.revision=p.configuration_revision
              %s
              CROSS JOIN (SELECT 0 AS part UNION ALL SELECT 1) doc
              LEFT JOIN studio_value_node n ON n.root_id=CASE
                  WHEN doc.part=0 THEN r.definition_json WHEN ? THEN p.load_receipt_json END
             WHERE %s=? AND d.tenant_id=? AND d.space_id=? AND d.user_id=?
               AND EXISTS (%s AND u.id=? AND s.id=? AND t.id=?)
             ORDER BY doc.part,n.position_no
            """;

    /** Only new chats need the release pin. Read both documents in the same value-node query. */
    public PlazaDeployment byPlazaDeployment(WorkspacePrincipal principal, String deployment, boolean opening)
            throws Exception {
        return deployment(principal, deployment, opening, false);
    }

    /** Published API callers address the same deployment by application UUID. */
    public Revision publishedRevision(WorkspacePrincipal principal, String application) throws Exception {
        return deployment(principal, application, true, true).revision();
    }

    public record DeploymentPage(long nextRow, List<Revision> revisions) {}

    /** One startup batch of current deployments. Release the connection before any registration. */
    public DeploymentPage deployedPage(long after) throws Exception {
        final int limit = 24;
        String query = """
                SELECT d.studio_row_id,d.tenant_id,d.space_id,d.user_id,%s
                  FROM studio_agent_deployment_view d
                  JOIN studio_agent_release_view p ON p.id=d.release_id AND p.tenant_id=d.tenant_id
                   AND p.space_id=d.space_id AND p.user_id=d.user_id AND p.agent_id=d.agent_id
                  JOIN studio_agent_app_view a ON a.tenant_id=d.tenant_id AND a.workspace_id=d.space_id
                   AND a.agent_id=d.agent_id AND a.created_by=d.user_id
                  JOIN studio_agent_config_view r ON r.tenant_id=d.tenant_id AND r.workspace_id=d.space_id
                   AND r.agent_id=d.agent_id AND r.revision=p.configuration_revision
                   AND r.content_sha256=p.configuration_hash
                  %s
                 WHERE d.studio_row_id>? AND EXISTS (%s AND u.id=d.user_id AND s.id=d.space_id AND t.id=d.tenant_id)
                 ORDER BY d.studio_row_id LIMIT ?
                """.formatted(REVISION_COLUMNS, AgentStrategy.JOIN, WorkspaceQueries.CONTEXT);
        try (var connection = database.connection();
                var statement = connection.prepareStatement(query, ResultSet.TYPE_SCROLL_INSENSITIVE,
                        ResultSet.CONCUR_READ_ONLY)) {
            statement.setLong(1, after);
            statement.setInt(2, limit);
            try (var rows = statement.executeQuery()) {
                var roots = new LinkedHashSet<Long>();
                while (rows.next()) roots.add(rows.getLong("definition_json"));
                var documents = RelationalValues.load(connection, roots);
                rows.beforeFirst();
                var revisions = new ArrayList<Revision>();
                long last = 0;
                int count = 0;
                while (rows.next()) {
                    last = rows.getLong("studio_row_id");
                    count++;
                    var owner = new WorkspacePrincipal(rows.getString("tenant_id"),
                            rows.getString("space_id"), rows.getString("user_id"));
                    var saved = readRevision(rows, documents.get(rows.getLong("definition_json")), null);
                    revisions.add(new Revision(owner, saved));
                }
                return new DeploymentPage(count == limit ? last : 0, List.copyOf(revisions));
            }
        }
    }

    private PlazaDeployment deployment(WorkspacePrincipal principal, String id, boolean opening, boolean byAgent)
            throws Exception {
        String query = PLAZA_DEPLOYMENT.formatted(REVISION_COLUMNS, AgentStrategy.JOIN,
                byAgent ? "d.agent_id" : "d.id", WorkspaceQueries.CONTEXT);
        try (var connection = database.connection();
                var statement = Jdbc.statement(connection, query, opening, id,
                        principal.tenantId(), principal.workspaceId(), principal.userId(),
                        principal.userId(), principal.workspaceId(), principal.tenantId());
                var rows = statement.executeQuery()) {
            if (!rows.next()) {
                if (byAgent) throw new Failure(409, "AGENT_NOT_PUBLISHED");
                throw new Failure(404, "AGENT_DEPLOYMENT_NOT_FOUND");
            }
            // The left join distinguishes a missing revision from a missing or inaccessible deployment.
            if (rows.getString("agent_id") == null) throw new Failure(404, "AGENT_NOT_FOUND");
            String release = rows.getString("release_id");
            String body = deploymentDocument(rows, 0, rows.getObject("definition_json"));
            var saved = readRevision(rows, body, null);
            String hash = rows.getString("configuration_hash");
            if (hash == null || !hash.equals(saved.path("contentSha256").textValue()))
                throw new Failure(409, "PUBLICATION_CONFIGURATION_MISMATCH");
            String pin = opening ? deploymentDocument(rows, 1, rows.getObject("load_receipt_json")) : null;
            return new PlazaDeployment(release,
                    new Revision(principal, saved, pin == null ? null : JSON.readTree(pin)));
        }
    }

    /** The left join always supplies a receipt row, even when only the definition is requested. */
    private static String deploymentDocument(ResultSet rows, int part, Object root) throws Exception {
        if (rows.getInt("part") != part) throw new SQLException("Missing deployment document");
        var reader = root instanceof Number ? new RelationalValues.Reader() : null;
        boolean more;
        do {
            if (reader != null) {
                if (rows.getObject("id") == null) throw new SQLException("Missing deployment fields");
                reader.accept(rows, ((Number) root).longValue());
            }
            more = rows.next();
        } while (more && rows.getInt("part") == part);
        if (part == 0 && !more) throw new SQLException("Missing deployment receipt row");
        return reader == null ? Objects.toString(root, null) : reader.finish();
    }

    private record LoadedRevision(JsonNode value, boolean current) {}

    private final ExperienceContent previewContent = new ExperienceContent();

    public ExperienceContent previewContent() {
        return previewContent;
    }

    /** The send path only needs the immutable release identity and sandbox policy. */
    public Revision experienceRevision(WorkspacePrincipal owner, String agent, long revision,
            String digest, String runtime, Map<String, Object> policy) throws Exception {
        if (Jdbc.yes(policy, "scripted")) return byPreviewRevision(owner, agent, revision);
        var saved = JSON.createObjectNode().put("id", agent).put("revision", revision)
                .put("contentSha256", digest);
        saved.putObject("definition").put("runtime", runtime).put("name", Jdbc.text(policy, "agent_name"));
        return new Revision(owner, saved);
    }

    public Revision byPreviewRevision(WorkspacePrincipal owner, String id, long revision) throws Exception {
        return new Revision(owner, load(owner, id, revision, null, previewContent).value());
    }

    private LoadedRevision load(WorkspacePrincipal principal, String id, Long revision, String version) throws Exception {
        return load(principal, id, revision, version, null);
    }

    private LoadedRevision load(WorkspacePrincipal principal, String id, Long revision, String version,
            ExperienceContent content) throws Exception {
        // Match the exact presentation.versionId, even on snapshots predating field_path.
        String matchesVersion =
                "EXISTS (SELECT 1 FROM studio_value_node p JOIN studio_value_node v"
                        + " ON v.root_id=p.root_id AND v.parent_id=p.id"
                        + " WHERE p.root_id=r.definition_json AND p.parent_id=p.root_id"
                        + " AND p.field_name='presentation' AND p.value_type='object'"
                        + " AND v.field_name='versionId' AND v.value_type='string'"
                        + " AND v.value_text=?)";
        String sql =
                "SELECT a.current_revision," + REVISION_COLUMNS
                    + " FROM studio_agent_config_view r"
                    + AgentStrategy.JOIN
                    + " JOIN studio_agent_app_view a ON"
                    + " r.tenant_id=a.tenant_id AND r.workspace_id=a.workspace_id AND"
                    + " r.agent_id=a.agent_id WHERE r.tenant_id=? AND r.workspace_id=? AND"
                    + " a.created_by=? AND "
                    + (version != null ? matchesVersion
                            : "r.agent_id=? AND r.revision=" + (revision == null ? "a.current_revision" : "?"));
        try (var connection = database.connection();
                var statement = connection.prepareStatement(sql)) {
            bindScope(statement, principal);
            statement.setString(3, principal.userId());
            statement.setString(4, version != null ? version : id);
            if (revision != null) statement.setLong(5, revision);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) throw new Failure(404, version == null ? "AGENT_NOT_FOUND" : "AGENT_VERSION_NOT_FOUND");
                Object root = rows.getObject("definition_json");
                String body = content == null ? RelationalValues.read(connection, root)
                        : content.definition(connection, principal, id, revision, rows.getString("content_sha256"), root);
                var saved = readRevision(rows, body, version);
                return new LoadedRevision(saved, rows.getLong("revision") == rows.getLong("current_revision"));
            }
        }
    }

    private static JsonNode readRevision(ResultSet rows, String body, String version) throws Exception {
        ObjectNode result = JSON.createObjectNode()
                .put("id", rows.getString("agent_id"))
                .put("revision", Long.toString(rows.getLong("revision")))
                .put("status", "pending_publication")
                .put("contentSha256", rows.getString("content_sha256"))
                .put("createdAt", rows.getString("created_at"));
        result.set("definition", JSON.readTree(body));
        if (version != null && !version.equals(result.at("/definition/presentation/versionId").textValue()))
            throw new Failure(404, "AGENT_VERSION_NOT_FOUND");
        AgentStrategy.verify(rows, result.path("definition"));
        return result;
    }

    /** A session directory needs ownership, not the current agent definition or its resources. */
    public void requireApplication(WorkspacePrincipal principal, String id) throws Exception {
        if (database.read(c -> Jdbc.one(c, """
                SELECT a.agent_id FROM studio_agent_app_view a
                JOIN studio_agent_config_view r ON r.tenant_id=a.tenant_id AND r.workspace_id=a.workspace_id
                  AND r.agent_id=a.agent_id AND r.revision=a.current_revision
                WHERE a.tenant_id=? AND a.workspace_id=? AND a.created_by=? AND a.agent_id=?
                """, principal.tenantId(), principal.workspaceId(), principal.userId(), id)) == null)
            throw new Failure(404, "AGENT_NOT_FOUND");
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
        DefinitionPolicy.validate(definition);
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
