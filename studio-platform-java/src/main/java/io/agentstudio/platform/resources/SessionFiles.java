package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.commons.util.ContentDigests;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.text.Normalizer;
import java.util.*;

/** Private, immutable files for a single isolated turn. Channel grants precede this boundary. */
public final class SessionFiles {
    private static final String PATH = "/api/agent-session-files";
    private static final String INPUTS = "inputs";
    private static final Set<String> TEXT = Set.of(
            "txt", "md", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml", "log");
    private static final Set<String> BINARY = Set.of(
            "pdf", "png", "jpg", "jpeg", "gif", "webp", "docx", "xlsx", "pptx", "zip", "bin");

    private final Resources resources;
    private final SkillPackagesApi.Blobs blobs;
    private final boolean scriptFiles;
    private final SessionMode mode;
    private volatile boolean managed;

    public SessionFiles(Resources resources, SkillPackagesApi.Blobs blobs, boolean scriptFiles) {
        this(resources, blobs, scriptFiles, SessionMode.EXECUTION);
    }

    public SessionFiles(Resources resources, SkillPackagesApi.Blobs blobs, boolean scriptFiles, SessionMode mode) {
        if (!mode.scoped()) throw new IllegalArgumentException("Session files require a scoped gateway");
        this.mode = mode;
        this.resources = Objects.requireNonNull(resources);
        this.blobs = Objects.requireNonNull(blobs);
        this.scriptFiles = scriptFiles;
    }

    public boolean scriptFiles() {
        return scriptFiles;
    }

    public void enableManaged() {
        if (mode != SessionMode.EXECUTION) throw new IllegalStateException("Native files require execution mode");
        managed = true;
    }

    static boolean textFile(String name) {
        return TEXT.contains(extension(name));
    }

    private static String folded(String name) {
        return name.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    }

    private static ArrayNode attachments(ArrayNode files, boolean scripts) {
        var batch = normalized(files, true);
        if (!scripts) {
            for (var file : batch) {
                String name = file.path("name").textValue();
                if (!textFile(name) && !SessionFileAccess.visual(name))
                    throw fail(400, "SESSION_FILE_REQUIRES_SCRIPT");
            }
        }
        return batch;
    }

    private static String uuid(String value) {
        if (value == null || !value.equals(RequestFields.uuid(value))) throw fail(400, "INVALID_IDENTIFIER");
        return value;
    }

    private static boolean space(int value) {
        return Character.isWhitespace(value) || Character.isSpaceChar(value);
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        if (name.isEmpty() || name.length() > 256 || name.codePointCount(0, name.length()) > 128
                || name.getBytes(StandardCharsets.UTF_8).length > 240
                || !StandardCharsets.UTF_8.newEncoder().canEncode(name)
                || !Normalizer.isNormalized(name, Normalizer.Form.NFC)
                || space(name.codePointAt(0)) || space(name.codePointBefore(name.length()))
                || dot < 1 || name.startsWith(".") || name.endsWith(".")
                || name.matches("(?s).*[\\\\/:\\p{Cc}\u061C\u200E\u200F\u202A-\u202E\u2066-\u2069].*"))
            throw fail(400, "INVALID_SESSION_FILE_NAME");
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (!TEXT.contains(ext) && !BINARY.contains(ext)) throw fail(400, "INVALID_SESSION_FILE_TYPE");
        return ext;
    }

    /** Only the platform computes the attachment hashes and decoded lengths. */
    public static ArrayNode validate(JsonNode attachments) {
        if (attachments == null || attachments.isMissingNode()) return JSON.createArrayNode();
        return normalized(attachments, false);
    }

    private static ArrayNode normalized(JsonNode files, boolean withHashes) {
        if (files == null || !files.isArray() || files.size() > 8) throw fail(400, "INVALID_SESSION_FILES");
        var result = JSON.createArrayNode();
        var names = new HashSet<String>();
        int total = 0;
        for (var file : files) {
            if (withHashes) fields(file, "name", "size", "sha256", "contentBase64");
            else fields(file, "name", "contentBase64");
            String name = file.path("name").textValue();
            if (name == null || !names.add(folded(name)))
                throw fail(400, "INVALID_SESSION_FILE_NAME");
            String type = extension(name);
            byte[] bytes = SkillWorkspaceFiles.bytes(file);
            total += bytes.length;
            if (total > SkillWorkspaceFiles.MAX_TOTAL) throw fail(413, "SESSION_FILES_TOO_LARGE");
            if (TEXT.contains(type)) SkillWorkspaceFiles.text(bytes);
            String digest = ContentDigests.sha256(bytes);
            if (withHashes && (!file.path("size").isIntegralNumber() || !file.path("size").canConvertToInt()
                    || file.path("size").intValue() != bytes.length || !digest.equals(file.path("sha256").textValue())))
                throw fail(400, "SESSION_FILE_MISMATCH");
            result.addObject().put("name", name).put("size", bytes.length).put("sha256", digest)
                    .put("contentBase64", file.path("contentBase64").textValue());
        }
        return result;
    }

    private record Turn(String actor, String scope) {
        String object(JsonNode file) {
            return "agent-session-files/" + scope + "/" + uuid(file.path("id").textValue()) + ".bin";
        }

        String aad(JsonNode file) {
            return object(file) + "/" + file.path("size").asInt() + "/" + file.path("sha256").asText()
                    + "/" + file.path("name").asText();
        }
    }

    // A channel's virtual subject may have no IAM account. Never resolve it to the publisher.
    private Turn turn(Connection c, WorkspacePrincipal owner, String session, String run,
            boolean byPlatformId, boolean lock) throws Exception {
        return turn(c, owner, session, run, byPlatformId, lock, null, false);
    }

    private Turn turn(Connection c, WorkspacePrincipal owner, String session, String run,
            boolean byPlatformId, boolean lock, ManagedTurn.Key nativeKey, boolean staging) throws Exception {
        if (byPlatformId) RequestFields.experienceSession(session);
        else {
            uuid(run);
            if (nativeKey != null && !ManagedTurn.runtime(session)
                    || !mode.scopedId(session) && !(managed && (nativeKey != null || staging)
                            && ManagedTurn.runtime(session))) throw fail(403, "FILE_SESSION_FORBIDDEN");
            if (staging && !mode.scopedId(session)) {
                var origin = ManagedTurn.fileSession(c, mode, owner, session, lock);
                return fileTurn(owner, origin.id(), session, run);
            }
        }
        var links = rows(c, """
                SELECT session_id,official_session_id,official_runtime_session_id
                  FROM studio_agent_session_view
                 WHERE tenant_id=? AND workspace_id=? AND user_id=? AND
                """ + (byPlatformId ? "session_id=?" : "official_runtime_session_id=?")
                + " LIMIT 2" + (lock ? " FOR UPDATE" : ""),
                owner.tenantId(), owner.workspaceId(), owner.userId(), session);
        if (links.isEmpty()) {
            if (!byPlatformId && !mode.scopedId(session)) throw fail(403, "FILE_SESSION_FORBIDDEN");
            return builderTurn(c, owner, session, run, byPlatformId, lock);
        }
        if (links.size() != 1) throw fail(404, "SESSION_FILE_NOT_FOUND");
        var row = links.get(0);
        String runtime = text(row, "official_runtime_session_id");
        if (!mode.matches(text(row, "official_session_id"), runtime)) {
            if (!managed) throw fail(403, "FILE_SESSION_FORBIDDEN");
            var origin = ManagedTurn.session(c, mode, owner, runtime, lock);
            if (!origin.id().equals(text(row, "session_id"))) throw fail(403, "FILE_SESSION_FORBIDDEN");
            if (byPlatformId) run = ManagedTurn.download(c, owner, origin, run);
            else if (!staging && (nativeKey == null
                    || !ManagedTurn.active(c, owner, origin, nativeKey, run, lock).fileAccess()))
                throw fail(403, "FILE_SESSION_FORBIDDEN");
        } else uuid(run);
        return fileTurn(owner, text(row, "session_id"), runtime, run);
    }

    private static Turn fileTurn(WorkspacePrincipal owner, String sessionId, String runtime, String run) {
        String scope = Passwords.digest(String.join("/", "agent-session-files", owner.tenantId(),
                owner.workspaceId(), owner.userId(), RequestFields.experienceSession(sessionId), runtime, run));
        return new Turn(owner.userId(), scope);
    }

    private static Turn builderIndex(WorkspacePrincipal owner, String run) {
        return new Turn(owner.userId(), Passwords.digest(String.join("/", "builder-files", owner.tenantId(),
                owner.workspaceId(), owner.userId(), uuid(run))));
    }

    // The Skill assistant owns a generation claim, not a home builder session. Bind exactly one
    // gateway run to that claim. The same key is used as the download path's session component.
    private static Turn skillClaim(Connection c, WorkspacePrincipal owner, String key,
            boolean download, boolean lock) throws Exception {
        var member = one(c, Accounts.CONTEXT + " AND u.id=? AND s.id=?",
                owner.userId(), owner.workspaceId());
        if (!owner.tenantId().equals(text(member, "tenant_id")))
            throw fail(403, "FILE_SESSION_FORBIDDEN");
        String scope = Passwords.digest("skill-builder/" + owner.tenantId() + "/" + owner.workspaceId());
        var claim = one(c, """
                SELECT digest,response_json FROM studio_biz_request_view
                 WHERE actor_id=? AND scope_id=? AND request_key=?
                """ + (lock ? " FOR UPDATE" : ""), owner.userId(), scope, uuid(key));
        if (claim == null || !(download ? "succeeded" : "pending").equals(
                JSON.readTree(text(claim, "response_json")).path("status").textValue()))
            throw fail(404, "SESSION_FILE_NOT_FOUND");
        return new Turn(owner.userId(), Passwords.digest(String.join("/", "skill-builder-files",
                scope, owner.userId(), key, text(claim, "digest"))));
    }

    public ArrayNode beginSkillBuilder(WorkspacePrincipal owner, String officialSession,
            String requestKey, String runId) throws Exception {
        if (!mode.scopedId(officialSession)) throw fail(403, "FILE_SESSION_FORBIDDEN");
        var index = builderIndex(owner, runId);
        return resources.db.tx(c -> {
            var target = skillClaim(c, owner, requestKey, false, true);
            if (one(c, "SELECT session_id FROM studio_agent_session_view"
                    + " WHERE tenant_id=? AND workspace_id=? AND user_id=?"
                    + " AND (session_id=? OR official_runtime_session_id=?)",
                    owner.tenantId(), owner.workspaceId(), owner.userId(), requestKey, officialSession) != null)
                throw fail(403, "FILE_SESSION_FORBIDDEN");
            var link = JSON.createObjectNode().put("kind", "skill").put("session", requestKey)
                    .put("runtime", officialSession).put("run", runId);
            String digest = Passwords.digest(json(link));
            if (record(c, target, "binding", digest) == null) insert(c, target, "binding", digest, ready(link));
            if (record(c, index, "builder", digest) == null) insert(c, index, "builder", digest, ready(link));
            // Materials remain in the user's reviewed text context. Do not grant access to the
            // backing Skill archive, raw attachments or outputs from previous commands.
            var empty = JSON.createArrayNode();
            String inputsDigest = Passwords.digest(json(empty));
            if (record(c, target, INPUTS, inputsDigest) == null)
                insert(c, target, INPUTS, inputsDigest, ready(empty));
            return empty;
        });
    }

    // File grants belong to one pending operation and run even when the chat is retained.
    public ArrayNode beginBuilder(WorkspacePrincipal owner, String officialSession, String builderSessionId,
            String runId, ArrayNode files) throws Exception {
        uuid(builderSessionId);
        if (!mode.scopedId(officialSession))
            throw fail(403, "FILE_SESSION_FORBIDDEN");
        var batch = attachments(files, false);
        var index = builderIndex(owner, runId);
        resources.db.tx(c -> {
            var lease = one(c, """
                    SELECT s.pending_key FROM studio_builder_session_view s
                      JOIN studio_builder_operation_view o ON o.tenant_id=s.tenant_id AND o.space_id=s.space_id
                       AND o.user_id=s.user_id AND o.session_id=s.session_id AND o.request_key=s.pending_key
                     WHERE s.tenant_id=? AND s.space_id=? AND s.user_id=? AND s.session_id=?
                       AND o.state_code='processing' FOR UPDATE
                    """, owner.tenantId(), owner.workspaceId(), owner.userId(), builderSessionId);
            if (lease == null || one(c, "SELECT session_id FROM studio_agent_session_view"
                    + " WHERE tenant_id=? AND workspace_id=? AND user_id=?"
                    + " AND (session_id=? OR official_runtime_session_id=?)",
                    owner.tenantId(), owner.workspaceId(), owner.userId(), builderSessionId, officialSession) != null)
                throw fail(403, "FILE_SESSION_FORBIDDEN");
            var link = JSON.createObjectNode().put("session", builderSessionId).put("runtime", officialSession)
                    .put("operation", text(lease, "pending_key"));
            String digest = Passwords.digest(json(link));
            if (record(c, index, "builder", digest) == null) insert(c, index, "builder", digest, ready(link));
            return null;
        });
        return store(owner, officialSession, runId, INPUTS, batch);
    }

    private Turn builderTurn(Connection c, WorkspacePrincipal owner, String session, String run,
            boolean byPlatformId, boolean lock) throws Exception {
        var index = builderIndex(owner, run);
        var link = record(c, index, "builder", null);
        if (!mode.scopedId(link.path("runtime").textValue())
                || !session.equals(link.path(byPlatformId ? "session" : "runtime").asText()))
            throw fail(404, "SESSION_FILE_NOT_FOUND");
        if ("skill".equals(link.path("kind").textValue())) {
            var target = skillClaim(c, owner, link.path("session").textValue(), byPlatformId, lock);
            if (!run.equals(link.path("run").textValue()) || !link.equals(record(c, target, "binding", null)))
                throw fail(404, "SESSION_FILE_NOT_FOUND");
            return target;
        }
        var lease = one(c, """
                SELECT s.pending_key,o.state_code FROM studio_builder_session_view s
                  JOIN studio_builder_operation_view o ON o.tenant_id=s.tenant_id AND o.space_id=s.space_id
                   AND o.user_id=s.user_id AND o.session_id=s.session_id
                 WHERE s.tenant_id=? AND s.space_id=? AND s.user_id=? AND s.session_id=? AND o.request_key=?
                """ + (lock ? " FOR UPDATE" : ""), owner.tenantId(), owner.workspaceId(), owner.userId(),
                link.path("session").textValue(), link.path("operation").textValue());
        boolean active = "processing".equals(text(lease, "state_code"))
                && text(lease, "pending_key").equals(link.path("operation").textValue());
        if (!active && !(byPlatformId && "succeeded".equals(text(lease, "state_code"))))
            throw fail(404, "SESSION_FILE_NOT_FOUND");
        return new Turn(owner.userId(), Passwords.digest(index.scope() + "/" + link.path("session").textValue()
                + "/" + link.path("runtime").textValue()));
    }

    /** Only advertise metadata from completed writes by this exact private turn. */
    public ArrayNode skillOutputs(WorkspacePrincipal owner, String session, String run, JsonNode advertised) {
        if (!advertised.isArray() || advertised.size() > 8) throw fail(409, "SESSION_FILE_MISMATCH");
        try {
            return resources.db.read(c -> {
                var turn = turn(c, owner, session, run, false, false);
                var result = JSON.createArrayNode();
                var ids = new HashSet<String>();
                for (var item : advertised) {
                    String id = uuid(item.path("id").textValue());
                    var actual = record(c, turn, id, null);
                    if (!ids.add(id) || !actual.equals(item) || !textFile(actual.path("name").textValue()))
                        throw fail(409, "SESSION_FILE_MISMATCH");
                    result.add(actual);
                }
                return result;
            });
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            throw fail(409, "SESSION_FILE_MISMATCH");
        }
    }

    private static JsonNode record(Connection c, Turn turn, String key, String digest) throws Exception {
        var row = one(c, "SELECT digest,response_json FROM studio_biz_request_view"
                + " WHERE actor_id=? AND scope_id=? AND request_key=?", turn.actor(), turn.scope(), key);
        if (row == null) {
            if (digest != null) return null;
            throw fail(404, "SESSION_FILE_NOT_FOUND");
        }
        if (digest != null && !digest.equals(text(row, "digest"))) throw fail(409, "IDEMPOTENCY_CONFLICT");
        var saved = JSON.readTree(text(row, "response_json"));
        if (!saved.path("ready").asBoolean()) throw fail(409, "SESSION_FILE_WRITE_UNKNOWN");
        return saved.path("value");
    }

    private static void insert(Connection c, Turn turn, String key, String digest, JsonNode value)
            throws Exception {
        update(c, "INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)"
                + " VALUES (?,?,?,?,?)", turn.actor(), turn.scope(), key, digest, document(c, json(value)));
    }

    private static JsonNode ready(JsonNode value) {
        return JSON.createObjectNode().put("ready", true).set("value", value);
    }

    public ArrayNode begin(WorkspacePrincipal owner, String officialSession, String runId, ArrayNode files)
            throws Exception {
        return store(owner, officialSession, runId, INPUTS, attachments(files, scriptFiles));
    }

    public void restrictOutputs(WorkspacePrincipal owner, String session, String run) throws Exception {
        resources.db.tx(c -> {
            var turn = turn(c, owner, session, run, false, true);
            String digest = Passwords.digest("read-only");
            if (record(c, turn, "read-only", digest) == null)
                insert(c, turn, "read-only", digest, ready(JSON.getNodeFactory().booleanNode(true)));
            return null;
        });
    }

    public ArrayNode save(WorkspacePrincipal owner, String officialSession, String runId,
            String operationId, JsonNode artifacts) throws Exception {
        return save(owner, officialSession, runId, operationId, artifacts, null);
    }

    ArrayNode save(WorkspacePrincipal owner, String officialSession, String runId,
            String operationId, JsonNode artifacts, ManagedTurn.Key nativeKey) throws Exception {
        return store(owner, officialSession, runId, "outputs:" + uuid(operationId),
                normalized(artifacts, true), nativeKey);
    }

    private record Reservation(Turn turn, ArrayNode metadata, boolean complete) {}

    /** The session row is locked. Pending writes count too, even if the node lost its response. */
    private static void outputBudget(Connection c, Turn turn, ArrayNode files) throws Exception {
        var names = new HashSet<String>();
        long size = 0;
        for (var file : files) {
            names.add(folded(file.path("name").textValue()));
            size += file.path("size").longValue();
        }
        for (var row : rows(c, "SELECT response_json FROM studio_biz_request_view"
                + " WHERE actor_id=? AND scope_id=? AND request_key LIKE 'outputs:%' FOR UPDATE",
                turn.actor(), turn.scope())) {
            for (var file : JSON.readTree(text(row, "response_json")).path("value")) {
                if (!names.add(folded(file.path("name").textValue())))
                    throw fail(409, "SESSION_FILE_NAME_CONFLICT");
                size += file.path("size").longValue();
                if (names.size() > 8 || size > SkillWorkspaceFiles.MAX_TOTAL)
                    throw fail(413, "SESSION_FILES_TOO_LARGE");
            }
        }
    }

    private ArrayNode store(WorkspacePrincipal owner, String session, String run, String key, ArrayNode files)
            throws Exception {
        return store(owner, session, run, key, files, null);
    }

    private ArrayNode store(WorkspacePrincipal owner, String session, String run, String key, ArrayNode files,
            ManagedTurn.Key nativeKey) throws Exception {
        var index = JSON.createArrayNode();
        for (var file : files) {
            ObjectNode item = file.deepCopy();
            item.remove("contentBase64");
            index.add(item);
        }
        String digest = Passwords.digest(json(index));
        var reservation = resources.db.tx(c -> {
            var turn = turn(c, owner, session, run, false, true, nativeKey, INPUTS.equals(key));
            if (!key.equals(INPUTS)) {
                record(c, turn, INPUTS, null);
                if (!files.isEmpty() && record(c, turn, "read-only", Passwords.digest("read-only")) != null)
                    throw fail(403, "SESSION_FILE_WRITE_FORBIDDEN");
            }
            var prior = record(c, turn, key, digest);
            if (prior != null) return new Reservation(turn, (ArrayNode) prior, true);
            if (!key.equals(INPUTS) && !files.isEmpty()) outputBudget(c, turn, files);
            for (var file : index) ((ObjectNode) file).put("id", id());
            var pending = JSON.createObjectNode().put("ready", false).set("value", index);
            insert(c, turn, key, digest, files.isEmpty() ? ready(index) : pending);
            return new Reservation(turn, index, files.isEmpty());
        });
        var metadata = reservation.metadata();
        if (reservation.complete()) return metadata;
        // No connection is held during remote I/O. A failed or interrupted batch is never replayed.
        var turn = reservation.turn();
        try {
            for (int i = 0; i < metadata.size(); i++) {
                var file = metadata.get(i);
                String content = files.get(i).path("contentBase64").textValue();
                var encrypted = resources.encrypt(content, turn.aad(file)).getBytes(StandardCharsets.US_ASCII);
                String object = turn.object(file);
                blobs.put(object, encrypted);
                if (!Arrays.equals(encrypted, blobs.get(object))) throw fail(409, "SESSION_FILE_MISMATCH");
            }
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw fail(503, "SESSION_FILE_WRITE_UNKNOWN");
        }
        return resources.db.tx(c -> {
            if (!turn.equals(turn(c, owner, session, run, false, true, nativeKey, INPUTS.equals(key))))
                throw fail(403, "FILE_SESSION_FORBIDDEN");
            for (var file : metadata) insert(c, turn, file.path("id").asText(), file.path("sha256").asText(), ready(file));
            if (update(c, "UPDATE studio_biz_request_view SET response_json=?"
                    + " WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=?",
                    document(c, json(ready(metadata))), turn.actor(), turn.scope(), key, digest) != 1)
                throw fail(409, "SESSION_FILE_WRITE_UNKNOWN");
            return metadata;
        });
    }

    private String content(Turn turn, JsonNode file) {
        try {
            byte[] bytes = blobs.get(turn.object(file));
            String encoded = resources.decrypt(new String(bytes, StandardCharsets.US_ASCII), turn.aad(file));
            byte[] decoded = Base64.getDecoder().decode(encoded);
            if (decoded.length != file.path("size").intValue()
                    || !ContentDigests.sha256(decoded).equals(file.path("sha256").textValue()))
                throw fail(409, "SESSION_FILE_MISMATCH");
            return encoded;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw fail(503, "SESSION_FILE_UNAVAILABLE");
        }
    }

    public ArrayNode inputs(WorkspacePrincipal owner, String officialSession, String runId) throws Exception {
        return inputs(owner, officialSession, runId, null);
    }

    ArrayNode inputs(WorkspacePrincipal owner, String officialSession, String runId, ManagedTurn.Key nativeKey)
            throws Exception {
        var reservation = resources.db.read(c -> {
            var turn = turn(c, owner, officialSession, runId, false, false, nativeKey, false);
            return new Reservation(turn, (ArrayNode) record(c, turn, INPUTS, null), true);
        });
        for (var file : reservation.metadata())
            ((ObjectNode) file).put("contentBase64", content(reservation.turn(), file));
        return reservation.metadata();
    }

    private record Entry(Turn turn, JsonNode file) {}

    private Entry entry(WorkspacePrincipal owner, String sessionId, String runId, String fileId)
            throws Exception {
        return resources.db.read(c -> {
            var turn = turn(c, owner, sessionId, runId, true, false);
            var file = record(c, turn, uuid(fileId), null);
            if (!fileId.equals(file.path("id").textValue())) throw fail(404, "SESSION_FILE_NOT_FOUND");
            return new Entry(turn, file);
        });
    }

    public JsonNode metadata(WorkspacePrincipal owner, String sessionId, String runId, String fileId)
            throws Exception {
        return entry(owner, sessionId, runId, fileId).file();
    }

    public byte[] download(WorkspacePrincipal owner, String sessionId, String runId, String fileId)
            throws Exception {
        var entry = entry(owner, sessionId, runId, fileId);
        return Base64.getDecoder().decode(content(entry.turn(), entry.file()));
    }

    public static HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor, SessionFiles files)
            throws Exception {
        String path = exchange.getRequestURI().getPath();
        if (!path.equals(PATH) && !path.startsWith(PATH + "/")) return null;
        var headers = exchange.getResponseHeaders();
        headers.set("Cache-Control", "private, no-store");
        if (!exchange.getRequestMethod().equals("GET")) throw fail(405, "METHOD_NOT_ALLOWED");
        if (exchange.getRequestURI().getRawQuery() != null || !path.equals(exchange.getRequestURI().getRawPath()))
            throw fail(400, "INVALID_SESSION_FILE_PATH");
        if (path.equals(PATH))
            return HttpApi.ok(Map.of("enabled", files != null, "scriptFiles", files != null && files.scriptFiles,
                    "managed", files != null && files.managed));
        String[] parts = path.substring(PATH.length() + 1).split("/", -1);
        if (parts.length != 3) throw fail(404, "SESSION_FILE_NOT_FOUND");
        return download(exchange, files, actor.principal(), parts[0], parts[1], parts[2]);
    }

    public static HttpApi.Result capabilities(SessionFiles files) {
        return HttpApi.ok(Map.of("enabled", files != null, "scriptFiles", files != null && files.scriptFiles));
    }

    /** Call only after the channel has authenticated this owner and checked its grant to the session. */
    public static HttpApi.Result download(HttpExchange exchange, SessionFiles files, WorkspacePrincipal owner,
            String sessionId, String runId, String fileId) throws Exception {
        if (files == null) throw fail(404, "SESSION_FILE_NOT_FOUND");
        if (!exchange.getRequestMethod().equals("GET")) throw fail(405, "METHOD_NOT_ALLOWED");
        var uri = exchange.getRequestURI();
        if (uri.getRawQuery() != null || !uri.getRawPath().equals(uri.getPath()))
            throw fail(400, "INVALID_SESSION_FILE_PATH");
        var entry = files.entry(owner, sessionId, runId, fileId);
        var bytes = Base64.getDecoder().decode(files.content(entry.turn(), entry.file()));
        var headers = exchange.getResponseHeaders();
        headers.set("Cache-Control", "private, no-store");
        headers.set("Content-Disposition", "attachment; filename*=UTF-8''"
                + URLEncoder.encode(entry.file().path("name").asText(), StandardCharsets.UTF_8).replace("+", "%20"));
        headers.set("X-Content-Type-Options", "nosniff");
        return HttpApi.ok(new HttpApi.Binary(bytes, "application/octet-stream"));
    }
}
