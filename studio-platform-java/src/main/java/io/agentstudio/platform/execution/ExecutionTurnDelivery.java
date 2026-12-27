package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.commons.logging.JdbcTiming.TurnPhase;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.RelationalValues;
import io.agentstudio.platform.resources.PythonAnalysis;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Idempotent turn submission, cancellation, Python approval preview and tool decisions. */
final class ExecutionTurnDelivery {
    private final ExecutionLinks links;
    private final Jdbc db;
    private final ConfigurationStore configurations;
    private final DefinitionCompiler compiler;
    private final OfficialServiceClient official;
    private final ExecutionRouting routing;
    private final KnowledgeTurns knowledge;
    private final RuntimeRegistrar registrar;
    private final ExecutionSessions sessions;

    ExecutionTurnDelivery(
            ExecutionLinks links,
            Jdbc db,
            ConfigurationStore configurations,
            DefinitionCompiler compiler,
            OfficialServiceClient official,
            ExecutionRouting routing,
            KnowledgeTurns knowledge,
            RuntimeRegistrar registrar,
            ExecutionSessions sessions) {
        this.links = links;
        this.db = db;
        this.configurations = configurations;
        this.compiler = compiler;
        this.official = official;
        this.routing = routing;
        this.knowledge = knowledge;
        this.registrar = registrar;
        this.sessions = sessions;
    }

    /** Commit the session origin and delivery claim before returning a pending ticket. */
    ObjectNode startWorkbench(
            ConfigurationStore.Revision revision,
            String existing,
            String release,
            String sessionKey,
            String turnKey,
            String clientKey,
            String text,
            ArrayNode files,
            PythonAnalysis.Turn python)
            throws Exception {
        var owner = revision.owner();
        var saved = revision.saved();
        boolean first = existing == null;
        boolean debug = release == null;
        if (!debug) RequestFields.uuid(release);
        ExecutionSessions.requireKey(sessionKey);
        ExecutionSessions.requireKey(turnKey);
        requireMessage(text);
        String id = first ? ExecutionSessions.sessionId(owner, sessionKey) : RequestFields.uuid(existing);
        var selected = routing.select(saved.path("definition"));
        boolean managed = selected != official;
        boolean nativeToolsEnabled = links.nativeTools() != null;
        boolean pythonDebug = debug && (python != null || managed && nativeToolsEnabled);
        var runtime = ApplicationRuntime.from(saved.path("definition"), selected.mode());
        String origin = !debug ? "origin:plaza:" + release : pythonDebug ? "origin:python_debug" : "origin:debug";
        String created = Instant.now().toString();
        var snapshot = first ? null : sessions.resume(owner, id, saved, release, nativeToolsEnabled);
        if (!first) {
            sessions.officialId(snapshot.link());
            if (routing.forSession(snapshot.link()) != selected)
                throw Jdbc.fail(409, "SANDBOX_SESSION_MODE_MISMATCH");
        }
        boolean allowsScripts = first ? pythonDebug : "origin:python_debug".equals(snapshot.origin());
        var attachments = validateTurnFiles(managed, managed && nativeToolsEnabled && allowsScripts,
                allowsScripts, files, python);
        String hash = turnHash(text, attachments, python);
        var ticket = WorkbenchDispatch.pending(id, clientKey,
                saved.at("/definition/presentation/versionId").asText(saved.path("id").asText()));
        try {
            if (first) {
                var reserve = sessions.reserveSession(owner, saved.get("id").asText(),
                        saved.get("revision").asLong(), id, managed, origin, created, runtime.engine);
                db.tx(c -> {
                    reserve.run(c);
                    return insertClaim(c, owner, id, turnKey, hash);
                });
            } else claimDelivery(owner, id, turnKey, hash);
        } catch (SQLException duplicate) {
            if (!Set.of("23000", "23505").contains(duplicate.getSQLState())) throw duplicate;
            sessions.resume(owner, id, saved, release, nativeToolsEnabled);
            var match = db.read(c -> Jdbc.one(c, """
                    SELECT request_sha256 FROM studio_agent_delivery_view WHERE tenant_id=? AND workspace_id=?
                     AND user_id=? AND session_id=? AND request_key=?
                    """, owner.tenantId(), owner.workspaceId(), owner.userId(), id, turnKey));
            if (match == null || !hash.equals(Jdbc.text(match, "request_sha256")))
                throw Jdbc.fail(409, "IDEMPOTENCY_CONFLICT");
            return ticket;
        }
        JdbcTiming.mark(TurnPhase.CLAIM);
        var workbench = links.workbench();
        workbench.schedule(owner, id, turnKey, hash, () -> {
            ExecutionLinks.SessionSnapshot target = snapshot;
            try {
                if (!selected.scoped()) compiler.requireModelConnections(owner, saved);
                if (first) {
                    var pin = registrar.register(owner, owner, saved,
                            debug ? RuntimeRegistrar.Preparation.DEFERRED_DEBUG : RuntimeRegistrar.Preparation.SESSION,
                            debug ? null : revision.registration(), python, nativeToolsEnabled);
                    target = sessions.linkSession(owner, saved, id, origin, created, pin, selected, runtime, false);
                }
            } catch (Exception error) {
                workbench.reject(owner, id, turnKey, hash, error);
                throw error;
            }
            JdbcTiming.mark(first ? TurnPhase.CREATE : TurnPhase.RESUME);
            var receipt = dispatch(owner, owner, id, turnKey, text, attachments, python, true, target, saved, hash, owner);
            if (first && links.sessionHistory != null) links.sessionHistory.firstAccepted(owner, target.link(), text);
            return receipt;
        });
        return ticket;
    }

    JsonNode dispatch(
            WorkspacePrincipal owner,
            WorkspacePrincipal principal,
            String id,
            String key,
            String text,
            ArrayNode files,
            PythonAnalysis.Turn python,
            boolean workbench)
            throws Exception {
        return dispatch(owner, principal, id, key, text, files, python, workbench, null, null, null, principal);
    }

    JsonNode dispatch(
            WorkspacePrincipal owner,
            WorkspacePrincipal principal,
            String id,
            String key,
            String text,
            ArrayNode files,
            PythonAnalysis.Turn python,
            boolean workbench,
            ExecutionLinks.SessionSnapshot verified,
            JsonNode revision,
            String claimedHash,
            WorkspacePrincipal verifiedMember)
            throws Exception {
        if (verifiedMember != null && !owner.equals(verifiedMember))
            throw Jdbc.fail(403, "KNOWLEDGE_SCOPE_DENIED");
        if (claimedHash == null) {
            ExecutionSessions.requireKey(key);
            requireMessage(text);
        }
        var snapshot = verified != null ? verified : sessions.sessionSnapshot(principal, id, false);
        var link = snapshot.link();
        var selected = routing.forSession(link);
        String officialSession = sessions.officialId(link);
        boolean managed = selected != official;
        boolean fromReceipt = selected.scoped() || managed && workbench;
        // Only granted H5 sessions use a consumer distinct from the publication owner.
        boolean experience = !owner.equals(principal);
        if (experience && (!selected.pushesTurns() || verified == null || revision == null))
            throw Jdbc.fail(503, "AGENT_RUNTIME_UNAVAILABLE");
        boolean pythonDebug = links.scopedSessions() && "origin:python_debug".equals(snapshot.origin());
        var nativeTools = links.nativeTools();
        boolean nativeDebug = managed && nativeTools != null && owner.equals(principal) && pythonDebug;
        boolean claimed = claimedHash != null;
        if (!claimed) files = validateTurnFiles(managed, nativeDebug, pythonDebug, files, python);
        String hash = claimed ? claimedHash : turnHash(text, files, python);
        if (!claimed) {
            JsonNode replay = claimOrReplayTurn(principal, id, key, hash, snapshot.origin() != null);
            if (replay != null) return replay;
        }
        JdbcTiming.mark(TurnPhase.CLAIM);
        long before = 0;
        ObjectNode metadata = ConfigurationStore.JSON.createObjectNode();
        var turn = ConfigurationStore.JSON.createObjectNode();
        ApplicationRuntime runtime;
        NativeToolTurns.Grant grant = null;
        try {
            runtime = ApplicationRuntime.byEngine(link.path("engine").textValue());
            if (!snapshot.checkedOnCreate() && (!experience || python != null))
                runtime.checkCatalog(selected, python != null);
            if (claimed) links.workbench().requireActive(principal, link, snapshot.origin(), key, hash);
            if (python != null) python.requireCurrent(owner, db);
            JsonNode history = fromReceipt ? null : links.readRuntimeEventsUnobserved(principal, link);
            if (history != null) {
                for (var event : history)
                    before = Math.max(before, event.path("seq").asLong());
            }
            if (!experience || python != null) JdbcTiming.mark(TurnPhase.CURSOR);
            JsonNode saved = revision;
            if (saved == null && (files != null || nativeDebug || configurations.knowledge() != null))
                saved = configurations.get(owner, link.get("agentId").asText(), link.get("configurationRevision").asLong());
            // Scoped runtimes check the live deployment when the model is actually invoked.
            if (!claimed && saved != null && !selected.scoped()) compiler.requireModelConnections(owner, saved);
            if (!managed && selected.mode() == SessionMode.EXECUTION) {
                turn.put("expectedAgentId", link.get("officialAgentId").asText());
                if (snapshot.debug() && owner.equals(principal)) turn.put("debugCapture", true);
                if (saved != null && owner.equals(principal)
                        && saved.at("/definition/presentation/versionId").isTextual()) {
                    if (!link.path("agentId").equals(saved.get("id"))
                            || link.path("configurationRevision").asLong() != saved.path("revision").asLong())
                        throw Jdbc.fail(409, "SESSION_CONFIGURATION_CHANGED");
                    turn.put("applicationVersionId", RequestFields.uuid(
                            saved.at("/definition/presentation/versionId").textValue()));
                }
            }
            // H5 sends the original question. No pre-retrieval, in-memory passages or knowledge receipt.
            turn.put("message", experience ? text
                    : knowledge.prepare(verifiedMember, principal, link, key, text, metadata, saved,
                            () -> history != null ? history : links.readRuntimeEventsUnobserved(principal, link)));
            if (files != null && saved != null) {
                links.checkAttachments(saved, files);
                if (files.isEmpty() && !saved.at("/definition/sandbox/write").asBoolean(true)) files = null;
            }
            if (files != null) {
                String runId = UUID.nameUUIDFromBytes(("studio-files/" + id + "/" + key + "/" + hash)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
                turn.putObject("fileContext").put("runId", runId)
                        .set("attachments", links.sessionFiles().begin(
                                principal,
                                managed ? link.get("officialRuntimeSessionId").asText() : officialSession,
                                runId,
                                files));
                if (saved != null && !saved.at("/definition/sandbox/write").asBoolean(true)) {
                    if (managed) throw Jdbc.fail(403, "SESSION_FILE_WRITE_FORBIDDEN");
                    links.sessionFiles().restrictOutputs(principal, officialSession, runId);
                    ((ObjectNode) turn.get("fileContext")).put("write", false);
                }
            }
            if (python != null) python.bind(link, key, turn, metadata);
            if (nativeDebug) {
                var definition = saved.path("definition");
                String entry = definition.path("entryMemberKey").asText();
                JsonNode compiled = ConfigurationStore.JSON.createObjectNode();
                for (var member : definition.path("members"))
                    if (entry.equals(member.path("key").textValue()) && !member.path("skills").isEmpty())
                        compiled = compiler.compile(owner, saved);
                grant = nativeTools.stage(owner, link, key, entry, turn, compiled);
            }
            JdbcTiming.mark(TurnPhase.CONTEXT);
            metadata.put("requestKey", key).put("submittedAt", Instant.now().toString());
            if (!fromReceipt) metadata.put("beforeSequence", Long.toString(before));
            // Plain gateway turns have no pre-admission callback. Keep the durable
            // dispatch claim and write the metadata once with the gateway receipt.
            boolean plainGateway = fromReceipt && files == null && !nativeDebug && snapshot.origin() == null;
            if ((!workbench && !plainGateway) || python != null || metadata.has("knowledgeTurn")) {
                persistTurnMetadata(principal, id, key, hash, metadata);
            }
        } catch (Exception e) {
            throw markPreDispatchFailure(principal, id, key, hash, claimed, nativeDebug, files, python, e);
        }
        JdbcTiming.mark(TurnPhase.SAVE);
        JsonNode receipt;
        try {
            receipt =
                    selected.submitTurn(principal, link.path("officialChatId").asText(), turn);
        } catch (GatewayTurns.Rejected refused) {
            throw markPreDispatchFailure(principal, id, key, hash, claimed, nativeDebug, files, python, refused);
        } catch (Exception e) {
            throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
        }
        JdbcTiming.mark(TurnPhase.DISPATCH);
        if (!runtime.matchesTurn(receipt, selected.mode(), link.path("officialChatId").asText(),
                        officialSession, link.path("officialRuntimeSessionId").asText())
                || !managed && files != null && !turn.at("/fileContext/runId").equals(receipt.get("runId"))
                || !managed && python != null && !turn.at("/scriptContext/grantId").equals(receipt.get("runId")))
            throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
        if (fromReceipt) metadata.put("beforeSequence", Long.toString(GatewayTurns.beforeSequence(receipt)));
        if (receipt instanceof ObjectNode object) object.set("studio", metadata);
        acknowledgeTurn(principal, id, key, hash, metadata, fromReceipt, receipt);
        if (grant != null) grant.admitted.complete(receipt.deepCopy());
        return KnowledgeTurns.publicReceipt(receipt);
    }

    private JsonNode claimOrReplayTurn(WorkspacePrincipal principal, String id, String key, String hash,
            boolean hasHistoryMarker) throws Exception {
        try {
            // Only debug and plaza sessions have a mutable visibility marker to lock.
            if (hasHistoryMarker) claimDelivery(principal, id, key, hash);
            else try (var connection = db.connection()) {
                insertClaim(connection, principal, id, key, hash);
            }
            return null;
        } catch (SQLException e) {
            if (!Set.of("23000", "23505").contains(e.getSQLState())) throw e;
            try (var connection = db.connection();
                    var statement =
                            connection.prepareStatement(
                                    "SELECT"
                                        + " tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json"
                                        + " FROM studio_agent_delivery_view WHERE tenant_id=? AND"
                                        + " workspace_id=? AND user_id=? AND session_id=? AND"
                                        + " request_key=?")) {
                ExecutionSessions.bind(statement, principal);
                statement.setString(4, id);
                statement.setString(5, key);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next() || !hash.equals(rows.getString("request_sha256")))
                        throw new ConfigurationStore.Failure(409, "IDEMPOTENCY_CONFLICT");
                    if ("acknowledged".equals(rows.getString("delivery_status")))
                        return KnowledgeTurns.publicReceipt(ConfigurationStore.JSON.readTree(
                                RelationalValues.read(connection, rows.getObject("receipt_json"))));
                    if (!"not_dispatched".equals(rows.getString("delivery_status")))
                        throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
                }
            }
            db.tx(con -> {
                DebugSessionHistory.lockVisible(con, principal, id);
                if (Jdbc.update(con, """
                        UPDATE studio_agent_delivery_view SET delivery_status='dispatching'
                         WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                           AND request_key=? AND request_sha256=? AND delivery_status='not_dispatched'
                        """, principal.tenantId(), principal.workspaceId(), principal.userId(), id, key, hash) != 1)
                    throw Jdbc.fail(409, "DELIVERY_RESULT_UNKNOWN");
                return null;
            });
            return null;
        }
    }

    private void persistTurnMetadata(
            WorkspacePrincipal principal, String id, String key, String hash, ObjectNode metadata)
            throws Exception {
        String serialized = ConfigurationStore.JSON.writeValueAsString(Map.of("studio", metadata));
        db.tx(tx -> {
            if (Jdbc.update(
                            tx,
                            "UPDATE studio_agent_delivery_view SET receipt_json=? WHERE"
                                + " tenant_id=? AND workspace_id=? AND user_id=? AND"
                                + " session_id=? AND request_key=? AND request_sha256=? AND delivery_status='dispatching'",
                            Jdbc.document(tx, serialized),
                            principal.tenantId(),
                            principal.workspaceId(),
                            principal.userId(),
                            id,
                            key,
                            hash)
                    != 1)
                throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
            return null;
        });
    }

    private ConfigurationStore.Failure markPreDispatchFailure(
            WorkspacePrincipal principal,
            String id,
            String key,
            String hash,
            boolean claimed,
            boolean nativeDebug,
            ArrayNode files,
            PythonAnalysis.Turn python,
            Exception e)
            throws Exception {
        if (claimed) links.workbench().reject(principal, id, key, hash, e);
        else try (var connection = db.connection();
                var statement =
                        connection.prepareStatement(
                                "UPDATE studio_agent_delivery_view SET delivery_status='not_dispatched'"
                                    + " WHERE tenant_id=? AND workspace_id=? AND user_id=? AND"
                                    + " session_id=? AND request_key=? AND"
                                    + " delivery_status='dispatching'")) {
            ExecutionSessions.bind(statement, principal);
            statement.setString(4, id);
            statement.setString(5, key);
            statement.executeUpdate();
        }
        if (e instanceof GatewayTurns.Rejected refused) return refused;
        if (e instanceof ConfigurationStore.Failure failure
                && (nativeDebug || files != null || python != null
                        || failure.getMessage().startsWith("KNOWLEDGE_")
                        || failure.getMessage().equals("MODEL_DEPLOYMENT_UNAVAILABLE")
                        || failure.getMessage().startsWith("AGENT_RUNTIME_"))) return failure;
        return new ConfigurationStore.Failure(503, "OFFICIAL_EVIDENCE_UNAVAILABLE");
    }

    private void acknowledgeTurn(
            WorkspacePrincipal principal,
            String id,
            String key,
            String hash,
            ObjectNode metadata,
            boolean fromReceipt,
            JsonNode receipt)
            throws Exception {
        db.tx(tx -> {
            if (metadata.has("knowledgeTurn") && receipt instanceof ObjectNode object) {
                var current = KnowledgeTurns.delivery(tx, principal, id, key,
                        metadata.path("knowledgeTurn").asText());
                if (fromReceipt && current.path("studio") instanceof ObjectNode stored)
                    stored.set("beforeSequence", metadata.get("beforeSequence"));
                object.set("studio", current.get("studio"));
            }
            String serialized = ConfigurationStore.JSON.writeValueAsString(receipt);
            if (Jdbc.update(
                            tx,
                            "UPDATE studio_agent_delivery_view SET"
                                + " delivery_status='acknowledged',receipt_json=? WHERE"
                                + " tenant_id=? AND workspace_id=? AND user_id=? AND"
                                + " session_id=? AND request_key=? AND request_sha256=? AND delivery_status='dispatching'",
                            Jdbc.document(tx, serialized),
                            principal.tenantId(),
                            principal.workspaceId(),
                            principal.userId(),
                            id,
                            key,
                            hash)
                    != 1)
                throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
            return null;
        });
    }

    JsonNode cancel(WorkspacePrincipal principal, String id, String runId) throws Exception {
        if (runId == null || !runId.matches("[A-Za-z0-9_-]{1,128}"))
            throw new ConfigurationStore.Failure(400, "RUN_ID_REQUIRED");
        var link = sessions.sessionSnapshot(principal, id, false).link();
        var selected = routing.forSession(link);
        sessions.officialId(link);
        var nativeTools = links.nativeTools();
        if (nativeTools != null && selected != official) nativeTools.revoke(principal, id, runId);
        String key = "cancel:" + ConfigurationStore.hash(runId).substring(0, 56),
                hash = ConfigurationStore.hash("user.interrupt:" + runId);
        return dispatchOnce(principal, id, key, hash, "CANCEL_RESULT_UNKNOWN",
                () -> selected.runtimeRequest(
                        principal,
                        "POST",
                        "/api/sessions/" + link.path("officialRuntimeSessionId").asText() + "/events",
                        ConfigurationStore.JSON.valueToTree(
                                Map.of("events", List.of(Map.of(
                                        "type", "user.interrupt",
                                        "payload", Map.of("run_id", runId)))))));
    }

    JsonNode previewPython(WorkspacePrincipal principal, String id, String runId, String confirmationId)
            throws Exception {
        var link = sessions.sessionSnapshot(principal, id, false).link();
        var selected = routing.forSession(link);
        String runtimeId = sessions.officialId(link);
        var nativeTools = links.nativeTools();
        if (selected != official && nativeTools != null) {
            var ticket = nativeTools.current(principal, id, runId, confirmationId);
            return ConfigurationStore.JSON.createObjectNode().put("code", ticket.code())
                    .put("approvalId", confirmationId).put("runId", runId)
                    .put("inputSha256", ConfigurationStore.hash(ticket.code()));
        }
        if (!selected.scoped() || links.analysis() == null)
            throw Jdbc.fail(404, "PYTHON_PREVIEW_UNAVAILABLE");
        var ticket = ToolConfirmations.current(link, links.runtimeEvents(principal, id, "0"), runId, confirmationId);
        if (!ToolConfirmations.script(ticket.get("toolName").textValue()))
            throw Jdbc.fail(404, "PYTHON_PREVIEW_UNAVAILABLE");
        var response = selected.runtimeRequest(principal, "GET",
                "/api/sessions/" + runtimeId + "/python-approvals/" + confirmationId + "?runId=" + runId, null);
        return ToolConfirmations.checkedPreview(ticket, response);
    }

    JsonNode decide(WorkspacePrincipal principal, String id, String runId, String confirmationId, JsonNode body)
            throws Exception {
        if (!ToolConfirmations.DECISION.valid(body))
            throw new ConfigurationStore.Failure(400, "INVALID_TOOL_DECISION");
        var link = sessions.sessionSnapshot(principal, id, false).link();
        var selected = routing.forSession(link);
        sessions.officialId(link);
        boolean approve = "approve".equals(body.path("decision").asText());
        String key = "decision:" + confirmationId;
        String hash = ConfigurationStore.hash("tool:" + runId + ":" + confirmationId + ":" + approve);
        var prior = previous(principal, id, key, hash, "TOOL_DECISION_RESULT_UNKNOWN");
        if (prior != null) return prior;
        var nativeTools = links.nativeTools();
        if (selected != official && nativeTools != null && nativeTools.hasApproval(confirmationId)) {
            var pending = nativeTools.current(principal, id, runId, confirmationId);
            var acknowledged = dispatchOnce(principal, id, key, hash, "TOOL_DECISION_RESULT_UNKNOWN", pending::receipt);
            pending.decision().complete(approve);
            return acknowledged;
        }
        var ticket = ToolConfirmations.current(link, links.runtimeEvents(principal, id, "0"), runId, confirmationId);
        return dispatchOnce(principal, id, key, hash, "TOOL_DECISION_RESULT_UNKNOWN", () -> {
            boolean script = ToolConfirmations.script(ticket.path("toolName").asText());
            if (script) {
                if (!selected.scoped() || links.analysis() == null) throw Jdbc.fail(403, "PYTHON_NOT_AUTHORIZED");
                if (approve) db.tx(c -> {
                    var approved = ConfigurationStore.JSON.createObjectNode();
                    approved.set("inputSha256", ticket.get("inputSha256"));
                    approved.set("expiresAt", ticket.get("expiresAt"));
                    if (Jdbc.update(c, """
                            UPDATE studio_agent_delivery_view SET receipt_json=?
                             WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                               AND request_key=? AND request_sha256=? AND delivery_status='dispatching'
                            """, Jdbc.document(c, Jdbc.json(approved)), principal.tenantId(),
                            principal.workspaceId(), principal.userId(), id, key, hash) != 1)
                        throw Jdbc.fail(409, "TOOL_DECISION_RESULT_UNKNOWN");
                    return null;
                });
            }
            var receipt = ToolConfirmations.receipt(selected.runtimeRequest(principal, "POST",
                    "/api/sessions/" + link.path("officialRuntimeSessionId").asText() + "/events",
                    ToolConfirmations.request(ticket, approve)), ticket, approve);
            if (script && approve) {
                ((ObjectNode) receipt).set("inputSha256", ticket.get("inputSha256"));
                ((ObjectNode) receipt).set("expiresAt", ticket.get("expiresAt"));
            }
            return receipt;
        });
    }

    private ArrayNode validateTurnFiles(
            boolean managed, boolean nativeDebug, boolean pythonDebug, ArrayNode files, PythonAnalysis.Turn python) {
        if (managed && !nativeDebug) {
            if (python != null) throw Jdbc.fail(403, "PYTHON_NOT_AUTHORIZED");
            if (files != null && !files.isEmpty()) throw Jdbc.fail(422, "AGENTSCOPE_NATIVE_FILES_UNSUPPORTED");
            files = null;
        }
        if (python != null && !nativeDebug && !pythonDebug && !python.published())
            throw Jdbc.fail(403, "PYTHON_DEBUG_SESSION_REQUIRED");
        if (files != null && (!links.scopedSessions() || links.sessionFiles() == null))
            throw Jdbc.fail(409, "SESSION_FILES_DISABLED");
        return files;
    }

    private JsonNode previous(WorkspacePrincipal principal, String id, String key, String hash, String unknown)
            throws Exception {
        try (var connection = db.connection();
                var st = connection.prepareStatement(
                        "SELECT request_sha256,delivery_status,receipt_json FROM studio_agent_delivery_view"
                                + " WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND request_key=?")) {
            ExecutionSessions.bind(st, principal);
            st.setString(4, id);
            st.setString(5, key);
            try (var row = st.executeQuery()) {
                if (!row.next()) return null;
                if (!hash.equals(row.getString("request_sha256")))
                    throw new ConfigurationStore.Failure(409, "IDEMPOTENCY_CONFLICT");
                if ("acknowledged".equals(row.getString("delivery_status")))
                    return ConfigurationStore.JSON.readTree(
                            RelationalValues.read(connection, row.getObject("receipt_json")));
                throw new ConfigurationStore.Failure(409, unknown);
            }
        }
    }

    private static void requireMessage(String text) {
        if (text == null || text.isBlank() || text.length() > 32768 || text.contains(KnowledgeTurns.PREFIX)
                || text.contains(NativeToolTurns.PREFIX))
            throw new ConfigurationStore.Failure(400, "INVALID_MESSAGE");
    }

    private static String turnHash(String text, ArrayNode files, PythonAnalysis.Turn python) throws Exception {
        String payloadHash = files == null ? ConfigurationStore.hash(text)
                : ConfigurationStore.hash("session-files/v1/"
                        + ConfigurationStore.JSON.writeValueAsString(List.of(text, files)));
        return python == null ? payloadHash : python.requestHash(payloadHash);
    }

    private void claimDelivery(WorkspacePrincipal principal, String id, String key, String hash) throws Exception {
        db.tx(con -> {
            DebugSessionHistory.lockVisible(con, principal, id);
            return insertClaim(con, principal, id, key, hash);
        });
    }

    private static int insertClaim(
            Connection con, WorkspacePrincipal principal, String id, String key, String hash)
            throws Exception {
        return Jdbc.update(con, """
                INSERT INTO studio_agent_delivery_view
                  (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                 VALUES (?,?,?,?,?,?,'dispatching',NULL)
                """, principal.tenantId(), principal.workspaceId(), principal.userId(), id, key, hash);
    }

    /** Claim before I/O, release the connection during I/O, and never repeat an uncertain delivery. */
    private JsonNode dispatchOnce(
            WorkspacePrincipal principal,
            String id,
            String key,
            String hash,
            String unknown,
            java.util.concurrent.Callable<JsonNode> dispatch)
            throws Exception {
        try {
            claimDelivery(principal, id, key, hash);
        } catch (SQLException e) {
            if (!Set.of("23000", "23505").contains(e.getSQLState())) throw e;
            var prior = previous(principal, id, key, hash, unknown);
            if (prior == null) throw e;
            return prior;
        }
        try {
            var receipt = dispatch.call();
            String serialized = ConfigurationStore.JSON.writeValueAsString(receipt);
            db.tx(tx -> {
                if (Jdbc.update(
                                tx,
                                "UPDATE studio_agent_delivery_view SET"
                                    + " delivery_status='acknowledged',receipt_json=?"
                                    + " WHERE tenant_id=? AND workspace_id=? AND"
                                    + " user_id=? AND session_id=? AND request_key=?"
                                    + " AND delivery_status='dispatching'",
                                Jdbc.document(tx, serialized),
                                principal.tenantId(),
                                principal.workspaceId(),
                                principal.userId(),
                                id,
                                key)
                        != 1)
                    throw new ConfigurationStore.Failure(409, unknown);
                return null;
            });
            return receipt;
        } catch (Exception uncertain) {
            throw new ConfigurationStore.Failure(409, unknown);
        }
    }
}
