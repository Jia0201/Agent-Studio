package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.DelegatedResources;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.*;

/**
 * Editable drafts are separate from immutable agent-resource revisions; no runtime executes here.
 */
public final class SkillWorkspaceApi {
    static final String KIND = "skill-workspace";
    static final io.agentstudio.contracts.ContractValidator DOCUMENT =
            new io.agentstudio.contracts.ContractValidator("skill-workspace-document.schema.json");
    final Resources resources;
    final SkillPackagesApi.Blobs blobs;
    final SkillWorkspaceChecks checks;
    private final SkillScripts scripts;
    private final SkillSandboxRun sandbox;

    public SkillWorkspaceApi(
            Resources resources, SkillPackagesApi.Blobs blobs, SkillWorkspaceChecks checks) {
        this(resources, blobs, checks, null);
    }

    public SkillWorkspaceApi(Resources resources, SkillPackagesApi.Blobs blobs,
            SkillWorkspaceChecks checks, SkillScripts scripts) {
        this(resources, blobs, checks, scripts, null);
    }

    public SkillWorkspaceApi(Resources resources, SkillPackagesApi.Blobs blobs,
            SkillWorkspaceChecks checks, SkillScripts scripts, InternalSkillAccess access) {
        this.resources = resources;
        this.blobs = blobs;
        this.checks = checks;
        this.scripts = scripts;
        sandbox = scripts == null || access == null ? null : access.drafts(this, scripts);
    }

    static String draftId(String id) {
        return UUID.nameUUIDFromBytes(("skill-workspace:" + id).getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    void access(Connection c, Accounts.Actor a) throws Exception {
        var current = one(c, Accounts.CONTEXT + " AND u.id=? AND s.id=?", a.userId(), a.spaceId());
        if (current == null || !text(current, "tenant_id").equals(a.tenantId()))
            throw fail(403, "WORKSPACE_FORBIDDEN");
    }

    static ObjectNode document(JsonNode input) throws Exception {
        if (!DOCUMENT.valid(input)) throw fail(400, "INVALID_SKILL_DOCUMENT");
        fields(
                input,
                "name",
                "description",
                "skillType",
                "entrypoint",
                "pythonTarget",
                "policyVersionId",
                "files",
                "expectedRevision",
                "basePublishedRevision");
        var doc =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("name", required(input, "name", 120))
                        .put("description", input.path("description").asText(""));
        if (!input.path("skillType").isTextual()
                || !Set.of("instruction", "script").contains(input.path("skillType").asText()))
            throw fail(400, "INVALID_SKILL_TYPE");
        doc.put("skillType", input.path("skillType").asText());
        if (doc.path("description").asText().length() > 500)
            throw fail(400, "INVALID_SKILL_DESCRIPTION");
        for (String key : List.of("entrypoint", "pythonTarget", "policyVersionId"))
            if (input.hasNonNull(key)) {
                if (!input.path(key).isTextual() || input.path(key).asText().length() > 240)
                    throw fail(400, "INVALID_SKILL_CONFIGURATION");
                doc.set(key, input.get(key));
            }
        if (doc.has("entrypoint") && !doc.path("entrypoint").asText().isEmpty())
            SkillPackagesApi.path(doc.path("entrypoint").asText());
        doc.set("files", SkillWorkspaceFiles.normalize(input.path("files")));
        return doc;
    }

    static String digest(JsonNode doc) throws Exception {
        return Passwords.digest(json(doc));
    }

    JsonNode stored(Connection c, Accounts.Actor a, String id, boolean lock) throws Exception {
        try {
            return resources.get(c, a, KIND, draftId(id), null, lock);
        } catch (ConfigurationStore.Failure e) {
            if (e.status != 404) throw e;
            return null;
        }
    }

    JsonNode published(Connection c, Accounts.Actor a, String id, Long revision, boolean lock)
            throws Exception {
        var p = resources.get(c, a, "agent-resource", id, revision, lock);
        if (!p.path("type").asText().equals("skill")) throw fail(404, "SKILL_NOT_FOUND");
        return p;
    }

    JsonNode publishedDocument(Accounts.Actor a, JsonNode pub) throws Exception {
        var m = pub.path("manifest");
        var doc =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("name", pub.path("name").asText())
                        .put("description", m.path("description").asText())
                        .put(
                                "skillType",
                                m.path("executionMode").asText().equals("sandbox")
                                        ? "script"
                                        : "instruction");
        for (String k : List.of("entrypoint", "pythonTarget", "policyVersionId"))
            if (m.has(k)) doc.set(k, m.get(k));
        if (m.has("workspaceArchiveHash"))
            doc.set("files", SkillArchives.WORKSPACE.read(resources.db, blobs, a.principal(), pub));
        else if (doc.path("skillType").asText().equals("script")) {
            var legacy =
                    new SkillPackagesApi(resources, blobs, List.of())
                            .get(a, pub.path("versionId").asText());
            doc.set("files", SkillWorkspaceFiles.normalize(legacy.path("files")));
        } else {
            var entries = doc.putArray("files");
            entries.add(
                    SkillWorkspaceFiles.file(
                            "SKILL.md",
                            m.path("instructions").asText().getBytes(StandardCharsets.UTF_8)));
        }
        return doc;
    }

    JsonNode detail(Accounts.Actor a, String id) throws Exception {
        return detail(a, id, false);
    }

    private JsonNode detail(Accounts.Actor a, String id, boolean publishing) throws Exception {
        RequestFields.uuid(id);
        var existing =
                resources.db.read(
                        c -> {
                            access(c, a);
                            var draft = stored(c, a, id, false);
                            if (draft != null) return draft;
                            return published(c, a, id, null, false);
                        });
        ObjectNode out;
        if (existing.path("skillId").asText().equals(id)) {
            out = (ObjectNode) existing.deepCopy();
            out.set(
                    "files",
                    SkillArchives.WORKSPACE.read(resources.db, blobs, a.principal(), existing));
            if (!publishing) out.remove("storageFormat");
            var doc = extract(out);
            if (!digest(doc).equals(out.path("contentDigest").asText()))
                throw fail(409, "SKILL_DRAFT_HASH_MISMATCH");
            out.put("draftRevision", existing.path("revision").asText());
            out.put(
                    "status",
                    out.path("publishedRevision").asLong() == 0
                            ? "draft"
                            : out.path("lastPublishedDigest").equals(out.path("contentDigest"))
                                    ? "published"
                                    : "modified");
        } else {
            out = (ObjectNode) publishedDocument(a, existing);
            String contentDigest = digest(out);
            out.put("draftRevision", "0")
                    .put("publishedRevision", existing.path("revision").asText())
                    .put("basePublishedRevision", existing.path("revision").asText())
                    .put("contentDigest", contentDigest)
                    .put("status", "published");
        }
        if (out.has("publishedRevision"))
            out.put("publishedRevision", out.path("publishedRevision").asText());
        if (out.has("basePublishedRevision"))
            out.put("basePublishedRevision", out.path("basePublishedRevision").asText());
        out.put("id", id);
        if ("script".equals(out.path("skillType").textValue()))
            out.put("packageHash", SkillPackagesApi.packageHash(out.path("files")));
        out.remove(
                List.of(
                        "archiveHash",
                        "skillId",
                        "versionId",
                        "contentHash",
                        "revision",
                        "createdByUserId"));
        out.set("limits", ConfigurationStore.JSON.valueToTree(SkillWorkspaceFiles.LIMITS));
        out.put("canEdit", true);
        out.set("capabilities", checks.capabilities(sandbox != null));
        return out;
    }

    static ObjectNode extract(JsonNode state) {
        var doc = ConfigurationStore.JSON.createObjectNode();
        for (String k :
                List.of(
                        "name",
                        "description",
                        "skillType",
                        "entrypoint",
                        "pythonTarget",
                        "policyVersionId",
                        "files")) if (state.has(k)) doc.set(k, state.get(k));
        return doc;
    }

    private Map<String, Object> receipt(Connection c, Accounts.Actor a, String scope, String key)
            throws Exception {
        return one(c, "SELECT digest,response_json FROM studio_biz_request_view WHERE"
                + " actor_id=? AND scope_id=? AND request_key=?", a.userId(), scope, key);
    }

    private JsonNode replay(Connection c, Accounts.Actor a, String scope, String key, String hash)
            throws Exception {
        var row = receipt(c, a, scope, key);
        if (row == null) return null;
        if (!text(row, "digest").equals(hash)) throw fail(409, "IDEMPOTENCY_CONFLICT");
        return ConfigurationStore.JSON.readTree(text(row, "response_json"));
    }

    private String scope(Accounts.Actor a, String action) {
        return Passwords.digest(a.tenantId() + ":" + a.spaceId() + ":skill-workspace:" + action);
    }

    /** Polling a lost acknowledgment must never create a draft or repeat a publication. */
    JsonNode requestResult(Accounts.Actor a, String key, Map<String, String> query) throws Exception {
        RequestFields.requestKey(key);
        String action = query.getOrDefault("action", "");
        boolean create = action.equals("create"), publish = action.equals("publish");
        if ((!create && !publish && !action.equals("save"))
                || !query.keySet().equals(create ? Set.of("action") : Set.of("action", "id")))
            throw fail(400, "INVALID_QUERY");
        String id = create ? null : RequestFields.uuid(query.get("id"));
        String scope = scope(a, create ? "save:new" : action + ":" + id);
        return resources.db.read(c -> {
            access(c, a);
            var row = receipt(c, a, scope, key);
            if (row == null) throw fail(404, "SKILL_RECEIPT_MISSING");
            var saved = ConfigurationStore.JSON.readTree(text(row, "response_json"));
            String skill = RequestFields.uuid(required(saved, "id", 64));
            if (id != null && !skill.equals(id)) throw fail(404, "SKILL_RECEIPT_MISSING");
            var draft = resources.get(c, a, KIND, draftId(skill),
                    RequestFields.revision(saved.path("draftRevision").asText()), false);
            if (!skill.equals(draft.path("skillId").textValue())
                    || !saved.path("contentDigest").equals(draft.path("contentDigest")))
                throw fail(404, "SKILL_RECEIPT_MISSING");
            if (publish) {
                var version = published(c, a, skill, RequestFields.revision(saved.path("version").asText()), false);
                if (!version.path("versionId").equals(saved.path("versionId")))
                    throw fail(404, "SKILL_RECEIPT_MISSING");
            }
            var out = ConfigurationStore.JSON.createObjectNode();
            for (String field : List.of("id", "draftRevision", "contentDigest", "status"))
                out.set(field, saved.get(field));
            if (publish) {
                for (String field : List.of("versionId", "version", "executionMode"))
                    out.set(field, saved.get(field));
            } else out.set("publishedRevision", saved.get("publishedRevision"));
            return out;
        });
    }

    JsonNode save(Accounts.Actor a, String requestedId, JsonNode input, String key)
            throws Exception {
        return saveRequest(
                a,
                requestedId,
                input,
                key,
                scope(a, "save:" + Objects.toString(requestedId, "new")),
                Passwords.digest(json(input)));
    }

    JsonNode saveRequest(
            Accounts.Actor a,
            String requestedId,
            JsonNode input,
            String key,
            String scope,
            String hash)
            throws Exception {
        RequestFields.requestKey(key);
        var doc = document(input);
        var old =
                resources.db.read(
                        c -> {
                            access(c, a);
                            return replay(c, a, scope, key, hash);
                        });
        if (old != null) return old;
        String id =
                requestedId == null
                        ? UUID.nameUUIDFromBytes(
                                        (a.tenantId()
                                                        + ":"
                                                        + a.spaceId()
                                                        + ":"
                                                        + a.userId()
                                                        + ":"
                                                        + key)
                                                .getBytes(StandardCharsets.UTF_8))
                                .toString()
                        : RequestFields.uuid(requestedId);
        long expected = 0, baseExpected = 0;
        String baseDigest = "";
        if (requestedId != null) {
            if (!input.path("expectedRevision").isTextual()
                    || !input.path("expectedRevision").asText().matches("0|[1-9][0-9]{0,17}"))
                throw fail(400, "EXPECTED_REVISION_REQUIRED");
            expected = input.path("expectedRevision").asLong();
            var currentView = detail(a, id);
            if (expected == 0) {
                if (!input.path("basePublishedRevision").isTextual()
                        || !input.path("basePublishedRevision")
                                .asText()
                                .matches("[1-9][0-9]{0,17}"))
                    throw fail(400, "BASE_PUBLISHED_REVISION_REQUIRED");
                baseExpected = input.path("basePublishedRevision").asLong();
                if (currentView.path("publishedRevision").asLong() != baseExpected)
                    throw fail(409, "SKILL_PUBLISHED_VERSION_CHANGED");
                baseDigest = currentView.path("contentDigest").asText();
            }
        }
        String archive =
                SkillArchives.WORKSPACE.write(
                        blobs, a.principal(), (ArrayNode) doc.path("files"));
        long expectedRevision = expected, expectedBase = baseExpected;
        String initialPublishedDigest = baseDigest;
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    access(c, a);
                    var prior = replay(c, a, scope, key, hash);
                    if (prior != null) return prior;
                    var current = stored(c, a, id, true);
                    long actual = current == null ? 0 : current.path("revision").asLong();
                    if (actual != expectedRevision) throw fail(409, "SKILL_DRAFT_VERSION_CONFLICT");
                    long base = 0, publishedRevision = 0;
                    String last = "";
                    if (current != null) {
                        base = current.path("basePublishedRevision").asLong();
                        publishedRevision = current.path("publishedRevision").asLong();
                        last = current.path("lastPublishedDigest").asText();
                    } else if (requestedId != null) {
                        var pub = published(c, a, id, null, true);
                        base = pub.path("revision").asLong();
                        if (base != expectedBase)
                            throw fail(409, "SKILL_PUBLISHED_VERSION_CHANGED");
                        publishedRevision = base;
                        last = initialPublishedDigest;
                    }
                    var body = doc.deepCopy();
                    body.set("files", SkillWorkspaceFiles.index(doc.path("files")));
                    body.put("storageFormat", SkillArchives.RAW);
                    body.put("skillId", id)
                            .put("archiveHash", archive)
                            .put("contentDigest", digest(doc))
                            .put("basePublishedRevision", base)
                            .put("publishedRevision", publishedRevision)
                            .put("lastPublishedDigest", last);
                    JsonNode saved;
                    if (current == null) saved = insert(c, a, KIND, draftId(id), body);
                    else saved = resources.save(c, a, KIND, draftId(id), body, actual);
                    var response =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("id", id)
                                    .put("draftRevision", saved.path("revision").asText())
                                    .put("contentDigest", digest(doc))
                                    .put("publishedRevision", Long.toString(publishedRevision))
                                    .put(
                                            "status",
                                            publishedRevision == 0
                                                    ? "draft"
                                                    : last.equals(digest(doc))
                                                            ? "published"
                                                            : "modified");
                    update(
                            c,
                            "INSERT INTO studio_biz_request_view"
                                    + " (actor_id,scope_id,request_key,digest,response_json) VALUES"
                                    + " (?,?,?,?,?)",
                            a.userId(),
                            scope,
                            key,
                            hash,
                            io.agentstudio.platform.persistence.Jdbc.document(c, json(response)));
                    return response;
                });
    }

    JsonNode insert(Connection c, Accounts.Actor a, String kind, String id, JsonNode body)
            throws Exception {
        long now = System.currentTimeMillis();
        String encoded = json(body);
        update(
                c,
                "INSERT INTO studio_res_item_view"
                    + " (id,tenant_id,space_id,owner_id,kind,revision,deleted,created_at) VALUES"
                    + " (?,?,?,?,?,1,FALSE,?)",
                id,
                a.tenantId(),
                a.spaceId(),
                a.userId(),
                kind,
                now);
        resources.writeVersion(c, a.userId(), kind, Jdbc.id(), id, 1, encoded, now);
        audit(c, a, kind + ".saved", id);
        return resources.get(c, a, kind, id, null, false);
    }

    JsonNode validate(Accounts.Actor a, String id, JsonNode input) throws Exception {
        fields(input, "contentDigest");
        var state = detail(a, id);
        expectDigest(state, input);
        return validateSnapshot(a, state);
    }

    /** Static checks are available even when no script node or draft grant is configured. */
    JsonNode validatePreview(Accounts.Actor a, JsonNode input) throws Exception {
        fields(input, "document");
        resources.db.read(c -> {
            access(c, a);
            return null;
        });
        var candidate = input.path("document");
        if (candidate.has("expectedRevision") || candidate.has("basePublishedRevision"))
            throw fail(400, "INVALID_SKILL_DOCUMENT");
        var doc = document(candidate);
        return checks.validate(doc, digest(doc)).put("packageHash", SkillPackagesApi.packageHash(doc.path("files")));
    }

    private JsonNode validateSnapshot(Accounts.Actor a, JsonNode state) throws Exception {
        var result = checks.validate(extract(state), state.path("contentDigest").asText());
        if (state.path("skillType").asText().equals("script")) {
            if (scripts != null) {
                try {
                    scripts.publication(a.principal(), state, SkillPackagesApi.packageHash(state.path("files")));
                    return result;
                } catch (ConfigurationStore.Failure denied) {
                    if (!"SKILL_SCRIPT_NOT_APPROVED".equals(denied.getMessage())) throw denied;
                }
            }
            SkillWorkspaceChecks.issue(
                    (ArrayNode) result.path("issues"),
                    state.path("entrypoint").asText(),
                    1,
                    1,
                    scripts == null ? "SANDBOX_RUNTIME_NOT_AVAILABLE" : "SKILL_SCRIPT_NOT_APPROVED",
                    "error",
                    scripts == null ? "脚本执行尚未开放；可以保存草稿，不能发布为可执行版本"
                            : "请在运行设置中选择当前空间可用的沙箱，确认 Python 入口后重新校验。");
            result.put("valid", false);
        }
        return result;
    }

    static void expectDigest(JsonNode current, JsonNode input) {
        if (!input.path("contentDigest").asText().matches("[a-f0-9]{64}")
                || !input.path("contentDigest").equals(current.path("contentDigest")))
            throw fail(409, "SKILL_CONTENT_CHANGED");
    }

    JsonNode format(Accounts.Actor a, String id, JsonNode input) throws Exception {
        fields(input, "contentDigest", "path");
        var state = detail(a, id);
        expectDigest(state, input);
        return checks.format(
                extract(state), state.path("contentDigest").asText(), required(input, "path", 240));
    }

    JsonNode publish(Accounts.Actor a, String id, JsonNode input, String key) throws Exception {
        fields(input, "expectedRevision", "contentDigest");
        RequestFields.requestKey(key);
        String scope = scope(a, "publish:" + id), hash = Passwords.digest(json(input));
        var replay =
                resources.db.read(
                        c -> {
                            access(c, a);
                            return replay(c, a, scope, key, hash);
                        });
        if (replay != null) return replay;
        var state = detail(a, id, true);
        if (state.path("draftRevision").asLong() == 0) throw fail(409, "SKILL_DRAFT_REQUIRED");
        if (!input.path("expectedRevision").isTextual()
                || !input.path("expectedRevision").asText().matches("[1-9][0-9]{0,17}")
                || input.path("expectedRevision").asLong() != state.path("draftRevision").asLong())
            throw fail(409, "SKILL_DRAFT_VERSION_CONFLICT");
        expectDigest(state, input);
        // Revalidate the exact bytes already fetched. The write transaction rechecks revision and
        // digest.
        var validation = validateSnapshot(a, state);
        if (!validation.path("valid").asBoolean()) throw fail(422, "SKILL_VALIDATION_FAILED");
        boolean script = state.path("skillType").asText().equals("script");
        String mode = script ? "sandbox" : "instruction_only";
        // Reuse the package archive and index so script bytes never become definition files.
        String packageHash = script
                ? SkillArchives.PACKAGE.write(blobs, a.principal(), (ArrayNode) state.path("files"))
                : null;
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    access(c, a);
                    var prior = replay(c, a, scope, key, hash);
                    if (prior != null) return prior;
                    var draft = stored(c, a, id, true);
                    if (draft == null
                            || draft.path("revision").asLong()
                                    != state.path("draftRevision").asLong()
                            || !draft.path("contentDigest").equals(state.path("contentDigest")))
                        throw fail(409, "SKILL_CONTENT_CHANGED");
                    long base = draft.path("basePublishedRevision").asLong();
                    JsonNode current = null;
                    try {
                        current = published(c, a, id, null, true);
                    } catch (ConfigurationStore.Failure missing) {
                        if (missing.status != 404) throw missing;
                    }
                    if ((current == null ? 0 : current.path("revision").asLong()) != base)
                        throw fail(409, "SKILL_PUBLISHED_VERSION_CHANGED");
                    String instructions = "";
                    for (var file : state.path("files"))
                        if (file.path("path").asText().equals("SKILL.md"))
                            instructions =
                                    SkillWorkspaceFiles.text(SkillWorkspaceFiles.bytes(file));
                    String name = state.path("name").asText();
                    var manifest =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put(
                                            "name",
                                            name.matches(script ? "[A-Za-z][A-Za-z0-9_-]{0,63}"
                                                    : "[A-Za-z][A-Za-z0-9_-]{0,79}")
                                                    ? name
                                                    : "skill_" + id.replace("-", ""))
                                    .put("description", state.path("description").asText())
                                    .put("instructions", instructions)
                                    .put("executionMode", mode)
                                    .put("scriptsDeclared", script)
                                    .put(
                                            "workspaceContentDigest",
                                            state.path("contentDigest").asText());
                    if (script) {
                        manifest.put("packageHash", packageHash)
                                .put("policyDigest", scripts.publication(a.principal(), state, packageHash));
                        for (var field : List.of("policyVersionId", "entrypoint", "pythonTarget"))
                            manifest.set(field, state.get(field));
                    } else {
                        manifest.put("workspaceArchiveHash", draft.path("archiveHash").asText());
                    }
                    manifest.put("storageFormat", SkillArchives.RAW);
                    manifest.set("files", draft.path("files"));
                    var body =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("type", "skill")
                                    .put("name", name)
                                    .put("executionMode", mode)
                                    .put("scriptsDeclared", script)
                                    .put("readOnly", false);
                    body.set("manifest", manifest);
                    var released =
                            current == null
                                    ? insert(c, a, "agent-resource", id, body)
                                    : resources.save(c, a, "agent-resource", id, body, base);
                    var updated = (ObjectNode) draft.deepCopy();
                    Resources.strip(updated);
                    updated.put("storageFormat", SkillArchives.RAW);
                    updated.put("basePublishedRevision", released.path("revision").asLong())
                            .put("publishedRevision", released.path("revision").asLong())
                            .put("lastPublishedDigest", state.path("contentDigest").asText());
                    var saved =
                            resources.save(
                                    c,
                                    a,
                                    KIND,
                                    draftId(id),
                                    updated,
                                    draft.path("revision").asLong());
                    var response =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("id", id)
                                    .put("versionId", released.path("versionId").asText())
                                    .put("version", released.path("revision").asText())
                                    .put("draftRevision", saved.path("revision").asText())
                                    .put("contentDigest", state.path("contentDigest").asText())
                                    .put("status", "published")
                                    .put("executionMode", mode);
                    update(
                            c,
                            "INSERT INTO studio_biz_request_view"
                                    + " (actor_id,scope_id,request_key,digest,response_json) VALUES"
                                    + " (?,?,?,?,?)",
                            a.userId(),
                            scope,
                            key,
                            hash,
                            io.agentstudio.platform.persistence.Jdbc.document(c, json(response)));
                    return response;
                });
    }

    JsonNode history(Accounts.Actor a, String id, Long revision) throws Exception {
        RequestFields.uuid(id);
        var data =
                resources.db.read(
                        c -> {
                            access(c, a);
                            try {
                                return published(c, a, id, revision, false);
                            } catch (ConfigurationStore.Failure missing) {
                                if (missing.status != 404
                                        || revision != null
                                        || stored(c, a, id, false) == null) throw missing;
                                return null;
                            }
                        });
        if (data == null)
            return ConfigurationStore.JSON
                    .createObjectNode()
                    .set("items", ConfigurationStore.JSON.createArrayNode());
        if (revision == null) {
            var result =
                    ConfigurationStore.JSON.valueToTree(
                            resources.versions(a, "agent-resource", id));
            for (var item : result.path("items")) {
                var o = (ObjectNode) item;
                o.put("revision", o.path("revision").asText())
                        .put("version", o.path("version").asText());
            }
            return result;
        }
        var out = (ObjectNode) publishedDocument(a, data);
        String contentDigest = digest(out);
        out.put("id", id)
                .put("version", Long.toString(revision))
                .put("versionId", data.path("versionId").asText())
                .put("readOnly", true)
                .put("contentDigest", contentDigest);
        return out;
    }

    JsonNode export(Accounts.Actor a, String id, Long revision) throws Exception {
        var state = revision == null ? detail(a, id) : history(a, id, revision);
        var doc = extract(state);
        doc.remove("policyVersionId");
        doc.put("format", "agent-studio-skill/1");
        return doc;
    }

    JsonNode importPreview(Accounts.Actor a, String id, JsonNode input) throws Exception {
        fields(input, "format", "contentBase64");
        var state = detail(a, id);
        var files =
                SkillWorkspaceFiles.parse(
                        required(input, "format", 8), required(input, "contentBase64", 4300000));
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put(
                                "previewDigest",
                                Passwords.digest(
                                        state.path("contentDigest").asText() + ":" + json(files)))
                        .put("contentDigest", state.path("contentDigest").asText());
        out.set("files", SkillWorkspaceFiles.index(files));
        var conflicts = out.putArray("conflicts");
        var names = new HashSet<String>();
        state.path("files").forEach(f -> names.add(f.path("path").asText()));
        for (var f : files)
            if (names.contains(f.path("path").asText())) conflicts.add(f.path("path").asText());
        out.set("limits", ConfigurationStore.JSON.valueToTree(SkillWorkspaceFiles.LIMITS));
        var candidate = extract(state);
        candidate.set("files", files);
        out.set("validation", checks.validate(candidate, digest(candidate)));
        return out;
    }

    JsonNode importApply(Accounts.Actor a, String id, JsonNode input, String key) throws Exception {
        fields(
                input,
                "format",
                "contentBase64",
                "previewDigest",
                "expectedRevision",
                "basePublishedRevision",
                "decisions");
        RequestFields.requestKey(key);
        String scope = scope(a, "import:" + id), hash = Passwords.digest(json(input));
        var old =
                resources.db.read(
                        c -> {
                            access(c, a);
                            return replay(c, a, scope, key, hash);
                        });
        if (old != null) return old;
        var state = detail(a, id);
        if (input.path("expectedRevision").asLong(-1) != state.path("draftRevision").asLong())
            throw fail(409, "SKILL_DRAFT_VERSION_CONFLICT");
        var files =
                SkillWorkspaceFiles.parse(
                        required(input, "format", 8), required(input, "contentBase64", 4300000));
        if (!Passwords.digest(state.path("contentDigest").asText() + ":" + json(files))
                .equals(input.path("previewDigest").asText()))
            throw fail(409, "SKILL_IMPORT_PREVIEW_CHANGED");
        var doc = extract(state);
        doc.set(
                "files",
                SkillWorkspaceFiles.merge(state.path("files"), files, input.path("decisions")));
        doc.set("expectedRevision", input.path("expectedRevision"));
        if (input.has("basePublishedRevision"))
            doc.set("basePublishedRevision", input.get("basePublishedRevision"));
        return saveRequest(a, id, doc, key, scope, hash);
    }

    JsonNode upload(Accounts.Actor a, String id, JsonNode input, String key) throws Exception {
        fields(
                input,
                "path",
                "contentBase64",
                "expectedRevision",
                "basePublishedRevision",
                "action",
                "targetPath");
        RequestFields.requestKey(key);
        String scope = scope(a, "upload:" + id), hash = Passwords.digest(json(input));
        var old =
                resources.db.read(
                        c -> {
                            access(c, a);
                            return replay(c, a, scope, key, hash);
                        });
        if (old != null) return old;
        var state = detail(a, id);
        var file = ConfigurationStore.JSON.createObjectNode();
        for (String k : List.of("path", "contentBase64")) file.set(k, input.path(k));
        var incoming =
                SkillWorkspaceFiles.normalize(ConfigurationStore.JSON.createArrayNode().add(file));
        var choices = ConfigurationStore.JSON.createArrayNode();
        if (input.has("action")) {
            var d = choices.addObject().put("path", input.path("path").asText());
            d.set("action", input.get("action"));
            if (input.has("targetPath")) d.set("targetPath", input.get("targetPath"));
        }
        var doc = extract(state);
        doc.set("files", SkillWorkspaceFiles.merge(state.path("files"), incoming, choices));
        doc.set("expectedRevision", input.path("expectedRevision"));
        if (input.has("basePublishedRevision"))
            doc.set("basePublishedRevision", input.get("basePublishedRevision"));
        return saveRequest(a, id, doc, key, scope, hash);
    }

    static final String ELIGIBLE =
            "(r.kind='skill-workspace' OR (r.kind='agent-resource' AND sk.version_id IS NOT NULL"
                + " AND NOT EXISTS (SELECT 1 FROM studio_res_item_view d JOIN studio_res_version_view dv"
                + " ON dv.resource_id=d.id AND dv.revision=d.revision"
                + " JOIN studio_skill_detail draft ON draft.version_id=dv.id"
                + " WHERE d.kind='skill-workspace' AND d.tenant_id=r.tenant_id AND d.space_id=r.space_id"
                + " AND d.owner_id=r.owner_id AND d.deleted=FALSE AND draft.skill_id=r.id)))";

    JsonNode list(Accounts.Actor a, int page, int pageSize, String search, String type)
            throws Exception {
        return list(WorkspaceScope.member(a), page, pageSize, search, type);
    }

    JsonNode list(WorkspaceScope scope, int page, int pageSize, String search, String type)
            throws Exception {
        if (page < 1
                || page > 100000
                || !Set.of(12, 24, 48).contains(pageSize)
                || search.length() > 120
                || !Set.of("all", "instruction", "script").contains(type))
            throw fail(400, "INVALID_SKILL_LIST_QUERY");
        String pattern =
                "%"
                        + search.toLowerCase(Locale.ROOT)
                                .replace("!", "!!")
                                .replace("%", "!%")
                                .replace("_", "!_")
                        + "%";
        String filter = ELIGIBLE + " AND LOWER(sk.skill_name) LIKE ? ESCAPE '!'";
        if (!type.equals("all")) filter += " AND sk.skill_type=?";
        var args = new ArrayList<Object>(List.of(pattern));
        if (!type.equals("all")) args.add(type);
        String predicate = filter;
        return resources.db.read(
                c -> {
                    var result =
                            WorkspaceDirectory.read(
                                    c, scope, WorkspaceDirectory.Directory.SKILLS, predicate, args,
                                    "r.created_at DESC", page, pageSize);
                    return directoryPage(result, page, pageSize);
                });
    }

    JsonNode directoryPage(WorkspaceDirectory.Page result, int page, int pageSize)
            throws Exception {
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("page", page)
                        .put("pageSize", pageSize)
                        .put("total", result.total());
        var items = out.putArray("items");
        for (var row : result.items()) {
            boolean draft = text(row, "kind").equals(KIND);
            long published = draft
                    ? (row.get("skill_revision") == null ? 0 : number(row, "skill_revision"))
                    : number(row, "revision");
            items.addObject()
                    .put("id", text(row, draft ? "skill_id" : "id"))
                    .put("name", text(row, "skill_name"))
                    .put("description", text(row, "summary_text"))
                    .put("skillType", text(row, "skill_type"))
                    .put("status", text(row, "skill_status"))
                    .put("draftRevision", Long.toString(draft ? number(row, "revision") : 0))
                    .put("publishedRevision", Long.toString(published))
                    .put("scope", "personal")
                    .put("canEdit", true);
        }
        out.set("limits", ConfigurationStore.JSON.valueToTree(SkillWorkspaceFiles.LIMITS));
        out.set("capabilities", checks.capabilities(sandbox != null));
        return out;
    }

    public HttpApi.Result directory(HttpExchange x, WorkspaceScope scope) throws Exception {
        var query = HttpApi.query(x.getRequestURI().getRawQuery());
        x.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (!Set.of("page", "pageSize", "search", "type").containsAll(query.keySet()))
            throw fail(400, "INVALID_QUERY");
        try {
            return HttpApi.ok(
                    list(
                            scope,
                            Integer.parseInt(query.getOrDefault("page", "1")),
                            Integer.parseInt(query.getOrDefault("pageSize", "12")),
                            query.getOrDefault("search", ""),
                            query.getOrDefault("type", "all")));
        } catch (NumberFormatException e) {
            throw fail(400, "INVALID_SKILL_LIST_QUERY");
        }
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor a) throws Exception {
        String[] p = x.getRequestURI().getPath().split("/");
        if (p.length < 3 || !p[1].equals("api") || !p[2].equals("skill-workspaces")) return null;
        String method = x.getRequestMethod(),
                key = x.getRequestHeaders().getFirst("Idempotency-Key");
        var query = HttpApi.query(x.getRequestURI().getRawQuery());
        x.getResponseHeaders().set("Cache-Control", "private, no-store");

        if (p.length == 3 && method.equals("GET")) return directory(x, WorkspaceScope.member(a));
        if (p.length == 5 && p[3].equals("requests") && method.equals("GET"))
            return HttpApi.ok(requestResult(a, p[4], query));
        if (p.length == 5
                && p[4].equals("versions")
                && method.equals("GET")
                && query.equals(Map.of("view", "summary")))
            return HttpApi.ok(
                    DelegatedResources.SKILL.summary(resources.db, a, RequestFields.uuid(p[3])));
        if (!query.isEmpty()) throw fail(400, "INVALID_QUERY");
        if (p.length == 3 && method.equals("POST"))
            return new HttpApi.Result(201, save(a, null, HttpApi.body(x, 4300000), key));
        if (p.length < 4) throw fail(405, "METHOD_NOT_ALLOWED");
        if (p[3].equals("sandbox-preview")) {
            if (p.length == 5 && p[4].equals("validate") && method.equals("POST"))
                return HttpApi.ok(validatePreview(a, HttpApi.body(x, 4300000)));
            if (sandbox == null) throw fail(503, "SANDBOX_RUNTIME_NOT_AVAILABLE");
            if (p.length == 5 && method.equals("GET"))
                return HttpApi.ok(sandbox.preview.result(a, p[4]));
            if (p.length == 4 && method.equals("POST")) {
                if (x.getRequestHeaders().getOrDefault("Idempotency-Key", List.of()).size() != 1)
                    throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
                return HttpApi.ok(sandbox.preview.run(a, key, HttpApi.body(x, 4500000)));
            }
            throw fail(405, "METHOD_NOT_ALLOWED");
        }
        String id = RequestFields.uuid(p[3]);
        if (p.length == 4) {
            if (method.equals("GET")) return HttpApi.ok(detail(a, id));
            if (method.equals("PUT")) return HttpApi.ok(save(a, id, HttpApi.body(x, 4300000), key));
        }
        if (p.length == 5 && p[4].equals("export") && method.equals("GET"))
            return HttpApi.ok(export(a, id, null));
        if (p.length == 7
                && p[4].equals("versions")
                && p[6].equals("export")
                && method.equals("GET")) {
            if (!p[5].matches("[1-9][0-9]{0,17}")) throw fail(400, "INVALID_REVISION");
            return HttpApi.ok(export(a, id, Long.parseLong(p[5])));
        }
        if (p.length == 5 && p[4].equals("versions") && method.equals("GET"))
            return HttpApi.ok(history(a, id, null));
        if (p.length == 6 && p[4].equals("versions") && method.equals("GET")) {
            if (!p[5].matches("[1-9][0-9]{0,17}")) throw fail(400, "INVALID_REVISION");
            return HttpApi.ok(history(a, id, Long.parseLong(p[5])));
        }
        if (p.length >= 5 && p[4].equals("sandbox-run")) {
            if (sandbox == null) throw fail(503, "SANDBOX_RUNTIME_NOT_AVAILABLE");
            if (p.length == 6 && method.equals("GET"))
                return HttpApi.ok(sandbox.result(a, id, p[5]));
            if (p.length == 5 && method.equals("POST")) {
                if (x.getRequestHeaders().getOrDefault("Idempotency-Key", List.of()).size() != 1)
                    throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
                return HttpApi.ok(sandbox.run(a, id, key, HttpApi.body(x, 131072)));
            }
            throw fail(405, "METHOD_NOT_ALLOWED");
        }
        if (p.length == 5 && method.equals("POST")) {
            var body = HttpApi.body(x, 4500000);
            return switch (p[4]) {
                case "validate" -> HttpApi.ok(validate(a, id, body));
                case "format" -> HttpApi.ok(format(a, id, body));
                case "publish" -> HttpApi.ok(publish(a, id, body, key));
                case "import-preview" -> HttpApi.ok(importPreview(a, id, body));
                case "import-apply" -> HttpApi.ok(importApply(a, id, body, key));
                case "files" -> HttpApi.ok(upload(a, id, body, key));
                default -> throw fail(404, "SKILL_WORKSPACE_ROUTE_NOT_FOUND");
            };
        }
        throw fail(405, "METHOD_NOT_ALLOWED");
    }
}
