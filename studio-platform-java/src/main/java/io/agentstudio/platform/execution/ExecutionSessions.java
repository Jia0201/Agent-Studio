package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.ExperienceSessionDirectory.First;
import io.agentstudio.platform.resources.PythonAnalysis;
import io.agentstudio.platform.validation.RequestFields;
import io.agentstudio.platform.validation.RuntimePolicy;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Manages session reservation, gateway chat linking, snapshots, revision following and sandbox closing. */
final class ExecutionSessions {
    private final Jdbc db;
    private final ConfigurationStore configurations;
    private final OfficialServiceClient official;
    private final ExecutionRouting routing;
    private final RuntimeRegistrar registrar;

    ExecutionSessions(
            Jdbc db,
            ConfigurationStore configurations,
            OfficialServiceClient official,
            ExecutionRouting routing,
            RuntimeRegistrar registrar) {
        this.db = db;
        this.configurations = configurations;
        this.official = official;
        this.routing = routing;
        this.registrar = registrar;
    }

    JsonNode createSessionFor(
            WorkspacePrincipal resourcePrincipal,
            WorkspacePrincipal principal,
            String agentId,
            long revision,
            String key,
            PythonAnalysis.Turn python,
            boolean debug,
            String plazaRelease,
            boolean nativeToolsEnabled)
            throws Exception {
        requireKey(key);
        var saved = configurations.get(resourcePrincipal, agentId, revision);
        return openSession(
                        resourcePrincipal,
                        principal,
                        saved,
                        key,
                        python,
                        debug,
                        plazaRelease,
                        null,
                        nativeToolsEnabled)
                .link();
    }

    ExecutionLinks.SessionSnapshot openSession(
            WorkspacePrincipal resourcePrincipal,
            WorkspacePrincipal principal,
            JsonNode saved,
            String key,
            PythonAnalysis.Turn python,
            boolean debug,
            String plazaRelease,
            JsonNode registration,
            boolean nativeToolsEnabled)
            throws Exception {
        requireKey(key);
        String agentId = saved.get("id").asText();
        long revision = saved.get("revision").asLong();
        var selected = routing.select(saved.path("definition"));
        boolean managed = selected != official;
        if (managed && python != null && (!nativeToolsEnabled || !debug))
            throw Jdbc.fail(403, "PYTHON_NOT_AUTHORIZED");
        String sessionId = sessionId(principal, key);
        try {
            var snapshot = sessionSnapshot(principal, sessionId, true);
            var existing = snapshot.link();
            requireSameOrigin(snapshot, debug, plazaRelease);
            if (!existing.path("agentId").asText().equals(agentId)
                    || existing.path("configurationRevision").asLong() != revision)
                throw new ConfigurationStore.Failure(409, "IDEMPOTENCY_CONFLICT");
            officialId(existing);
            if (selected != routing.forSession(existing))
                throw Jdbc.fail(409, "SANDBOX_SESSION_MODE_MISMATCH");
            return snapshot;
        } catch (ConfigurationStore.Failure absent) {
            if (absent.status != 404) throw absent;
        }
        if (python != null) python.requireCurrent(principal, db);
        return createMissing(resourcePrincipal, principal, saved, sessionId, python, debug,
                plazaRelease, registration, nativeToolsEnabled, selected);
    }

    ExecutionLinks.SessionSnapshot openExperience(WorkspacePrincipal owner, WorkspacePrincipal consumer,
            JsonNode saved, First first) throws Exception {
        if (official.mode() != SessionMode.EXECUTION || !official.pushesTurns())
            throw Jdbc.fail(503, "AGENT_RUNTIME_UNAVAILABLE");
        // Only recover an already linked pre-upgrade UUID. An unknown old attempt must not be repeated.
        if (first.pending()) {
            String key = ConfigurationStore.hash("granted-session:" + first.pin().get("releaseId").asText()
                    + ":" + saved.get("id").asText() + ":" + ConfigurationStore.hash("experience-session:" + first.id()));
            var old = sessionSnapshot(consumer, sessionId(consumer, key), true);
            requireSameOrigin(old, false, null);
            officialId(old.link());
            if (!old.link().path("agentId").equals(saved.get("id"))
                    || old.link().path("configurationRevision").asLong() != saved.get("revision").asLong())
                throw Jdbc.fail(409, "IDEMPOTENCY_CONFLICT");
            db.tx(c -> {
                first.bind(c, old.link().get("id").asText());
                return null;
            });
            return old;
        }
        var runtime = ApplicationRuntime.from(saved.path("definition"), official.mode());
        var prepared = registrar.experiences.resolve(official, owner, saved, runtime);
        if (!prepared.receipt().path("officialTenant").equals(official.scope(consumer).path("officialTenant")))
            throw Jdbc.fail(403, "GRANTED_RUNTIME_SCOPE_INVALID");
        try {
            return linkSession(consumer, saved, null, null, Instant.now().toString(),
                    prepared, official, runtime, true, first);
        } catch (ConfigurationStore.Failure error) {
            if (!"OFFICIAL_SERVICE_HTTP_409".equals(error.getMessage())) throw error;
            registrar.experiences.forget(owner, saved);
            throw Jdbc.fail(409, "SESSION_PROVISIONING_RESULT_UNKNOWN");
        }
    }

    // The caller already looked up this deterministic ID. The unique session reservation
    // resolves races with another request that also observed a miss.
    ExecutionLinks.SessionSnapshot createMissing(
            WorkspacePrincipal resourcePrincipal, WorkspacePrincipal principal, JsonNode saved,
            String sessionId, PythonAnalysis.Turn python, boolean debug, String plazaRelease,
            JsonNode registration, boolean nativeToolsEnabled, OfficialServiceClient selected) throws Exception {
        String agentId = saved.get("id").asText();
        long revision = saved.get("revision").asLong();
        boolean managed = selected != official;
        var runtime = ApplicationRuntime.from(saved.path("definition"), selected.mode());
        // Register/read back a fixed definition before claiming a chat creation. A failed
        // registration has not submitted a chat or turn and must not strand this key.
        // Only the authorized grant path has a separate consumer. Register the frozen
        // definition under its publisher, then open the chat under the consumer.
        boolean granted = selected.scoped() && !resourcePrincipal.equals(principal);
        if (granted) requireGrantedScope(resourcePrincipal, principal);
        var prepared =
                registrar.register(
                        resourcePrincipal,
                        granted ? resourcePrincipal : principal,
                        saved,
                        debug ? RuntimeRegistrar.Preparation.DEBUG : RuntimeRegistrar.Preparation.SESSION,
                        registration,
                        python,
                        nativeToolsEnabled);
        if (granted && (prepared.epoch() == null || prepared.reference() == null
                || !prepared.receipt().hasNonNull("officialNamespace")
                || !prepared.receipt().path("officialTenant").equals(selected.scope(principal).path("officialTenant"))))
            throw Jdbc.fail(503, "GRANTED_REGISTRATION_UNAVAILABLE");
        String createdAt = Instant.now().toString();
        boolean pythonDebug = debug && (python != null || managed && nativeToolsEnabled);
        String origin = plazaRelease != null ? "origin:plaza:" + plazaRelease
                : !debug ? null : pythonDebug ? "origin:python_debug" : "origin:debug";
        var reserve = reserveSession(principal, agentId, revision, sessionId, managed, origin, createdAt, runtime.engine);
        try {
            if (debug || managed || plazaRelease != null) db.tx(reserve);
            else try (var connection = db.connection()) {
                reserve.run(connection);
            }
        } catch (SQLException e) {
            if (!Set.of("23000", "23505").contains(e.getSQLState())) throw e;
            var snapshot = sessionSnapshot(principal, sessionId, true);
            var existing = snapshot.link();
            requireSameOrigin(snapshot, debug, plazaRelease);
            if (!existing.path("agentId").asText().equals(agentId)
                    || !existing.path("configurationRevision")
                            .asText()
                            .equals(Long.toString(revision)))
                throw new ConfigurationStore.Failure(409, "IDEMPOTENCY_CONFLICT");
            officialId(existing);
            if (selected != routing.forSession(existing))
                throw Jdbc.fail(409, "SANDBOX_SESSION_MODE_MISMATCH");
            return snapshot;
        }
        return linkSession(principal, saved, sessionId, origin, createdAt, prepared, selected, runtime, granted);
    }

    static String sessionId(WorkspacePrincipal principal, String key) {
        return UUID.nameUUIDFromBytes(
                        (principal.tenantId()
                                        + "/"
                                        + principal.workspaceId()
                                        + "/"
                                        + principal.userId()
                                        + "/"
                                        + key)
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString();
    }

    Jdbc.Work<Void> reserveSession(
            WorkspacePrincipal principal,
            String agentId,
            long revision,
            String sessionId,
            boolean managed,
            String origin,
            String createdAt,
            String engine) {
        return con -> {
            Jdbc.update(
                    con,
                    "INSERT INTO studio_agent_session_view"
                        + " (tenant_id,workspace_id,user_id,session_id,agent_id,configuration_revision,engine,created_at)"
                        + " VALUES (?,?,?,?,?,?,?,?)",
                    principal.tenantId(),
                    principal.workspaceId(),
                    principal.userId(),
                    sessionId,
                    agentId,
                    revision,
                    engine,
                    createdAt);
            if (managed) routing.reserve(con, principal, sessionId, agentId, revision);
            if (origin != null) {
                // ':' is reserved for server operations and cannot be supplied as a turn key.
                Jdbc.update(con, """
                        INSERT INTO studio_agent_delivery_view
                          (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                         VALUES (?,?,?,?,?,?,'acknowledged',NULL)
                        """, principal.tenantId(), principal.workspaceId(), principal.userId(), sessionId,
                        origin, ConfigurationStore.hash(
                                ("origin:python_debug".equals(origin) ? "python-debug" : origin) + "/v1/" + sessionId));
            }
            return null;
        };
    }

    ExecutionLinks.SessionSnapshot linkSession(
            WorkspacePrincipal principal,
            JsonNode saved,
            String sessionId,
            String origin,
            String createdAt,
            RuntimeRegistrar.Prepared registration,
            OfficialServiceClient selected,
            ApplicationRuntime runtime,
            boolean granted)
            throws Exception {
        return linkSession(principal, saved, sessionId, origin, createdAt, registration, selected, runtime, granted, null);
    }

    private ExecutionLinks.SessionSnapshot linkSession(
            WorkspacePrincipal principal,
            JsonNode saved,
            String sessionId,
            String origin,
            String createdAt,
            RuntimeRegistrar.Prepared registration,
            OfficialServiceClient selected,
            ApplicationRuntime runtime,
            boolean granted, First first)
            throws Exception {
        var prepared = registration.receipt();
        String agentId = saved.get("id").asText();
        long revision = saved.get("revision").asLong();
        var scope = selected.scope(principal);
        boolean managed = selected != official;
        String officialAgent = prepared.path("officialAgentId").asText();
        ObjectNode createSession =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("tenant", scope.path("officialTenant").asText())
                        .put("namespace", scope.path("officialNamespace").asText())
                        .put("agentId", officialAgent)
                        .put("title", saved.at("/definition/name").asText());
        if (first != null) createSession.put("creationKey", ConfigurationStore.hash("experience-chat:" + first.id()));
        boolean pinned = prepared.has("definitionVersion");
        if (selected.scoped() && registration.epoch() != null)
            createSession.put("registrationEpoch", registration.epoch());
        if (granted) createSession.put("registrationNamespace", prepared.get("officialNamespace").asText())
                .put("registrationRef", registration.reference());
        if (pinned) {
            createSession.set("agentKey", prepared.get("agentKey"));
            createSession.set("definitionVersion", prepared.get("definitionVersion"));
        }
        JsonNode created;
        try {
            created = selected.request(principal, "POST", pinned ? "/api/v1/chats/registered" : "/api/v1/chats",
                    createSession, runtime);
        } catch (ConfigurationStore.Failure error) {
            if (prepared.has("debugPin")) {
                registrar.invalidateDebugPin(prepared.path("debugPin").asText());
                if (error.status == 409) throw Jdbc.fail(409, "OFFICIAL_DEFINITION_MISMATCH");
            }
            if (pinned && error.status == 409) throw Jdbc.fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
            throw error;
        }
        if (pinned && (!prepared.get("definitionVersion").equals(created.path("definitionVersion"))
                || !createSession.get("agentId").equals(created.at("/chat/agentId")))) {
            if (prepared.has("debugPin")) {
                registrar.invalidateDebugPin(prepared.path("debugPin").asText());
                throw Jdbc.fail(409, "OFFICIAL_DEFINITION_MISMATCH");
            }
            throw Jdbc.fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        }
        var chat = created.path("chat");
        runtime.verifyChat(chat);
        if (!runtime.matchesChat(chat, selected.mode()))
            throw new ConfigurationStore.Failure(502, "SANDBOX_RECEIPT_MISMATCH");
        for (String field : List.of("tenant", "namespace", "agentId"))
            if (chat.has(field) && !createSession.path(field).equals(chat.path(field)))
                throw new ConfigurationStore.Failure(502, "OFFICIAL_SCOPE_MISMATCH");
        String officialSession = chat.path("sessionId").asText();
        if (officialSession.isBlank()
                || chat.path("id").asText().isBlank()
                || chat.path("runtimeSessionId").asText().isBlank())
            throw new ConfigurationStore.Failure(502, "OFFICIAL_SESSION_ID_MISSING");
        String publicId = first == null ? sessionId : officialSession;
        if (first != null && !SessionMode.EXECUTION.matches(officialSession, chat.path("runtimeSessionId").textValue()))
            throw Jdbc.fail(502, "OFFICIAL_SESSION_RECEIPT_INVALID");
        if (first != null) {
            db.tx(connection -> {
                first.save(connection, principal, publicId, officialAgent, chat.get("id").asText(),
                        runtime.engine, createdAt);
                return null;
            });
        } else try (var connection = db.connection()) {
            if (Jdbc.update(connection, """
                    UPDATE studio_agent_session_view SET official_session_id=?,official_agent_id=?,
                        official_chat_id=?,official_runtime_session_id=?
                    WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                      AND official_session_id IS NULL AND agent_id=? AND configuration_revision=? AND created_at=?
                    """, officialSession, officialAgent, chat.get("id").asText(),
                    chat.get("runtimeSessionId").asText(), principal.tenantId(), principal.workspaceId(),
                    principal.userId(), sessionId, agentId, revision, createdAt) != 1)
                throw Jdbc.fail(409, "SESSION_LINK_CONFLICT");
        }
        var link = ConfigurationStore.JSON.createObjectNode().put("id", publicId)
                .put("agentId", agentId).put("configurationRevision", Long.toString(revision))
                .put("officialSessionId", officialSession).put("officialAgentId", officialAgent)
                .put("officialChatId", chat.get("id").asText())
                .put("officialRuntimeSessionId", chat.get("runtimeSessionId").asText())
                .put("engine", prepared.get("engine").asText()).put("createdAt", createdAt);
        if (managed) link.put("runner", "managed");
        officialId(link);
        return new ExecutionLinks.SessionSnapshot(link, origin, true);
    }

    ExecutionLinks.SessionSnapshot sessionSnapshot(
            WorkspacePrincipal principal, String id, boolean creating)
            throws Exception {
        try (var connection = db.connection();
                var statement =
                        connection.prepareStatement(
                                """
                                SELECT s.official_session_id,s.official_agent_id,s.official_chat_id,
                                       s.official_runtime_session_id,s.agent_id,s.configuration_revision,
                                       s.engine,s.created_at,m.request_sha256 AS route_digest,
                                       m.delivery_status AS route_status,o.request_key AS origin,
                                       o.delivery_status AS origin_status
                                  FROM studio_agent_session_view s
                                  LEFT JOIN studio_agent_delivery_view m
                                    ON m.tenant_id=s.tenant_id AND m.workspace_id=s.workspace_id AND m.user_id=s.user_id
                                   AND m.session_id=s.session_id AND m.request_key='origin:managed'
                                  LEFT JOIN studio_agent_delivery_view o
                                    ON o.tenant_id=s.tenant_id AND o.workspace_id=s.workspace_id AND o.user_id=s.user_id
                                   AND o.session_id=s.session_id
                                   AND (o.request_key IN ('origin:debug','origin:python_debug')
                                        OR o.request_key LIKE 'origin:plaza:%')
                                 WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=? AND s.session_id=?
                                """)) {
            bind(statement, principal);
            statement.setString(4, id);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) throw new ConfigurationStore.Failure(404, "SESSION_NOT_FOUND");
                // Never re-register a deleted session on an idempotency-key replay.
                if ("deleted".equals(rows.getString("origin_status"))) {
                    if (creating) throw Jdbc.fail(409, "SESSION_DELETED");
                    throw Jdbc.fail(404, "SESSION_NOT_FOUND");
                }
                var session = ConfigurationStore.JSON
                        .createObjectNode()
                        .put("id", id)
                        .put("agentId", rows.getString("agent_id"))
                        .put(
                                "configurationRevision",
                                Long.toString(rows.getLong("configuration_revision")))
                        .put("officialSessionId", rows.getString("official_session_id"))
                        .put("officialAgentId", rows.getString("official_agent_id"))
                        .put("officialChatId", rows.getString("official_chat_id"))
                        .put(
                                "officialRuntimeSessionId",
                                rows.getString("official_runtime_session_id"))
                        .put("engine", rows.getString("engine"))
                        .put("createdAt", rows.getString("created_at"));
                if (official != null && session.hasNonNull("officialSessionId")) {
                    routing.restore(principal, session, rows.getString("route_status"), rows.getString("route_digest"));
                    officialId(session);
                }
                String origin = "acknowledged".equals(rows.getString("origin_status")) ? rows.getString("origin") : null;
                if (rows.next()) throw Jdbc.fail(409, "SESSION_LINK_CONFLICT");
                return new ExecutionLinks.SessionSnapshot(session, origin);
            }
        }
    }

    ExecutionLinks.SessionSnapshot resume(
            WorkspacePrincipal principal,
            String sessionId,
            JsonNode saved,
            String release,
            boolean nativeToolsEnabled)
            throws Exception {
        boolean debug = release == null;
        var snapshot = sessionSnapshot(principal, RequestFields.uuid(sessionId), false);
        var link = snapshot.link();
        if (!link.path("agentId").equals(saved.get("id")))
            throw Jdbc.fail(debug ? 409 : 404, debug ? "SESSION_AGENT_MISMATCH" : "SESSION_NOT_FOUND");
        if (RuntimePolicy.gatewayRoles(saved.get("definition"))
                && (!link.get("configurationRevision").equals(saved.get("revision"))
                        || !snapshot.matchesOrigin(release))) {
            if (debug ? !snapshot.debug()
                    : snapshot.origin() == null
                            || !snapshot.origin().startsWith("origin:plaza:")
                            || !db.read(c -> DebugSessionHistory.activePlaza(c, principal, sessionId)))
                throw Jdbc.fail(404, "SESSION_NOT_FOUND");
            return followRevision(principal, snapshot, saved, release, nativeToolsEnabled);
        }
        if (!snapshot.matchesOrigin(release)) throw Jdbc.fail(404, "SESSION_NOT_FOUND");
        if (link.path("configurationRevision").asLong() != saved.get("revision").asLong())
            throw Jdbc.fail(debug ? 409 : 404, debug ? "SESSION_CONFIGURATION_CHANGED" : "SESSION_NOT_FOUND");
        if (!ExecutionLinks.matchesEngine(saved.get("definition"), link.path("engine").asText()))
            throw Jdbc.fail(409, "SESSION_ENGINE_MISMATCH");
        return snapshot;
    }

    JsonNode followPublished(
            WorkspacePrincipal principal, String sessionId, JsonNode saved, boolean nativeToolsEnabled)
            throws Exception {
        var snapshot = sessionSnapshot(principal, sessionId, false);
        if (snapshot.origin() != null || !snapshot.link().get("agentId").equals(saved.get("id")))
            throw Jdbc.fail(404, "SESSION_NOT_FOUND");
        if (!RuntimePolicy.gatewayRoles(saved.get("definition"))
                || snapshot.link().get("configurationRevision").asLong() == saved.get("revision").asLong())
            return snapshot.link();
        return followRevision(principal, snapshot, saved, null, nativeToolsEnabled).link();
    }

    private ExecutionLinks.SessionSnapshot followRevision(
            WorkspacePrincipal actor,
            ExecutionLinks.SessionSnapshot previous,
            JsonNode saved,
            String release,
            boolean nativeToolsEnabled)
            throws Exception {
        var link = previous.link();
        String id = link.get("id").asText();
        String app = saved.get("id").asText();
        long revision = saved.get("revision").asLong();
        long oldRevision = link.get("configurationRevision").asLong();
        if (official.mode() != SessionMode.EXECUTION || routing.forSession(link) != official
                || routing.select(saved.get("definition")) != official)
            throw Jdbc.fail(409, "SESSION_ENGINE_MISMATCH");
        String origin = previous.origin();
        String nextOrigin = release != null ? "origin:plaza:" + RequestFields.uuid(release) : origin;
        boolean debug = previous.debug();
        if (debug && revision < oldRevision) throw Jdbc.fail(409, "SESSION_CONFIGURATION_CHANGED");
        if (!debug) {
            var active = db.read(c -> Jdbc.one(c, """
                    SELECT d.release_id FROM studio_agent_deployment_view d
                      JOIN studio_agent_release_view r ON r.id=d.release_id AND r.tenant_id=d.tenant_id
                       AND r.space_id=d.space_id AND r.user_id=d.user_id AND r.agent_id=d.agent_id
                     WHERE d.tenant_id=? AND d.space_id=? AND d.user_id=? AND d.agent_id=?
                       AND r.configuration_revision=? AND r.configuration_hash=?
                    """, actor.tenantId(), actor.workspaceId(), actor.userId(), app, revision, saved.get("contentSha256").asText()));
            if (active == null || release != null && !release.equals(Jdbc.text(active, "release_id")))
                throw Jdbc.fail(404, "SESSION_NOT_FOUND");
        }
        var runtime = ApplicationRuntime.from(saved.get("definition"), official.mode());
        var pin = registrar.register(actor, actor, saved,
                debug ? RuntimeRegistrar.Preparation.DEBUG : RuntimeRegistrar.Preparation.SESSION,
                null, null, nativeToolsEnabled);
        var next = pin.receipt().get("officialAgentId").asText();
        var old = link.get("officialAgentId").asText();
        String chat = link.get("officialChatId").asText();
        String session = officialId(link);
        if (!old.equals(next)) {
            var receipt = official.request(actor, "POST", "/api/v1/chats/" + chat + "/configuration",
                    ConfigurationStore.JSON.createObjectNode().put("previousAgentId", old).put("agentId", next),
                    runtime, pin.epoch());
            if (!next.equals(receipt.path("agentId").textValue()) || !chat.equals(receipt.path("chatId").textValue())
                    || !session.equals(receipt.path("sessionId").textValue())
                    || !runtime.engine.equals(receipt.path("engine").textValue())
                    || !runtime.id.equals(receipt.path("runtime").textValue()))
                throw Jdbc.fail(409, "SESSION_ENGINE_MISMATCH");
        }
        db.tx(c -> {
            DebugSessionHistory.lockVisible(c, actor, id);
            if (oldRevision != revision && Jdbc.update(c, """
                    UPDATE studio_agent_session_view SET official_agent_id=?,configuration_revision=?,engine=?
                     WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND agent_id=?
                       AND official_agent_id=? AND configuration_revision=?
                    """, next, revision, runtime.engine, actor.tenantId(), actor.workspaceId(), actor.userId(),
                    id, app, old, oldRevision) != 1) throw Jdbc.fail(409, "SESSION_CONFIGURATION_CHANGED");
            if (!Objects.equals(origin, nextOrigin) && Jdbc.update(c, """
                    UPDATE studio_agent_delivery_view SET request_key=?,request_sha256=?
                     WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                       AND request_key=? AND delivery_status='acknowledged'
                    """, nextOrigin, ConfigurationStore.hash(nextOrigin + "/v1/" + id), actor.tenantId(),
                    actor.workspaceId(), actor.userId(), id, origin) != 1)
                throw Jdbc.fail(409, "SESSION_CONFIGURATION_CHANGED");
            return null;
        });
        ObjectNode updated = link.deepCopy();
        updated.put("officialAgentId", next)
                .put("configurationRevision", Long.toString(revision))
                .put("engine", runtime.engine);
        return new ExecutionLinks.SessionSnapshot(updated, nextOrigin);
    }

    JsonNode closeSandbox(WorkspacePrincipal principal, String id) throws Exception {
        if (!official.scoped()) throw new ConfigurationStore.Failure(405, "METHOD_NOT_ALLOWED");
        var link = sessionSnapshot(principal, id, false).link();
        if (!routing.forSession(link).scoped()) throw Jdbc.fail(405, "METHOD_NOT_ALLOWED");
        String sessionId = officialId(link);
        var result = official.request(principal, "DELETE", "/api/v1/sessions/" + sessionId, null);
        if (!"closed".equals(result.path("status").asText()))
            throw new ConfigurationStore.Failure(502, "SANDBOX_CLEANUP_UNCONFIRMED");
        return ConfigurationStore.JSON.createObjectNode().put("status", "closed");
    }

    void requireGrantedScope(WorkspacePrincipal resource, WorkspacePrincipal runtime) throws Exception {
        requireGrantedIdentity(resource, runtime);
        if (!official.scope(runtime).path("dynamic").asBoolean())
            throw new ConfigurationStore.Failure(503, "GRANTED_RUNTIME_REQUIRES_ISOLATED_SCOPE");
    }

    static void requireGrantedIdentity(WorkspacePrincipal resource, WorkspacePrincipal runtime) {
        if (resource == null
                || runtime == null
                || !resource.tenantId().equals(runtime.tenantId())
                || !resource.workspaceId().equals(runtime.workspaceId())
                || resource.userId().equals(runtime.userId()))
            throw new ConfigurationStore.Failure(403, "GRANTED_RUNTIME_SCOPE_INVALID");
        try {
            if (!UUID.fromString(runtime.userId()).toString().equals(runtime.userId()))
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException invalid) {
            throw new ConfigurationStore.Failure(403, "GRANTED_CONSUMER_ID_INVALID");
        }
    }

    String officialId(JsonNode session) {
        if (session.path("officialSessionId").isNull())
            throw new ConfigurationStore.Failure(409, "SESSION_PROVISIONING_RESULT_UNKNOWN");
        String id = session.path("officialSessionId").asText();
        if (!routing.forSession(session).mode().matches(id, session.path("officialRuntimeSessionId").textValue()))
            throw new ConfigurationStore.Failure(409, "SANDBOX_SESSION_MODE_MISMATCH");
        return id;
    }

    static void requireSameOrigin(ExecutionLinks.SessionSnapshot snapshot, boolean debug, String plazaRelease) {
        boolean sameOrigin = debug || plazaRelease != null
                ? snapshot.matchesOrigin(plazaRelease) : snapshot.origin() == null;
        if (!sameOrigin)
            throw Jdbc.fail(409, "IDEMPOTENCY_CONFLICT");
    }

    static void requireKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9_-]{1,64}"))
            throw new ConfigurationStore.Failure(400, "IDEMPOTENCY_KEY_REQUIRED");
    }

    static void bind(PreparedStatement statement, WorkspacePrincipal principal) throws SQLException {
        statement.setString(1, principal.tenantId());
        statement.setString(2, principal.workspaceId());
        statement.setString(3, principal.userId());
    }
}
