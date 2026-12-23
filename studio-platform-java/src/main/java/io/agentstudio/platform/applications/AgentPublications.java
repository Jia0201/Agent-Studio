package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RequestFields;
import io.agentstudio.platform.validation.RuntimePolicy;

import java.sql.Connection;
import java.time.Instant;
import java.util.*;

/** Sole writer for formal Agent publication pointers. Does not write official runs or sessions. */
public final class AgentPublications {
    @FunctionalInterface
    public interface Prepare {
        JsonNode load(WorkspacePrincipal principal, JsonNode saved) throws Exception;
    }

    final ConfigurationStore store;
    final Resources resources;
    final Jdbc db;
    final Prepare prepare;
    boolean webEnabled, mobileEnabled, externalEnabled;

    public void channels(boolean web, boolean mobile, boolean external) {
        webEnabled = web;
        mobileEnabled = mobile;
        externalEnabled = external;
    }

    public AgentPublications(ConfigurationStore store, Resources resources, Prepare prepare) {
        this.store = store;
        this.resources = resources;
        this.db = resources.db;
        this.prepare = prepare;
    }

    static ObjectNode object() {
        return ConfigurationStore.JSON.createObjectNode();
    }

    static long revision(JsonNode body, String field, boolean zero) {
        if (!body.path(field).isIntegralNumber() || body.path(field).asLong() < (zero ? 0 : 1))
            throw fail(400, "INVALID_" + field.toUpperCase(Locale.ROOT));
        return body.path(field).asLong();
    }

    public Map<String, Object> pointer(Connection c, Accounts.Actor a, String agent, boolean lock)
            throws Exception {
        return one(
                c,
                "SELECT"
                    + " id,tenant_id,space_id,user_id,agent_id,revision,release_id,previous_release_id,updated_at"
                    + " FROM studio_agent_deployment_view WHERE tenant_id=? AND space_id=? AND"
                    + " user_id=? AND agent_id=?"
                        + (lock ? " FOR UPDATE" : ""),
                a.tenantId(),
                a.spaceId(),
                a.userId(),
                agent);
    }

    public Map<String, Object> release(Connection c, Accounts.Actor a, String id) throws Exception {
        var r =
                one(
                        c,
                        "SELECT"
                            + " id,tenant_id,space_id,user_id,agent_id,version_number,configuration_revision,configuration_hash,application_version_id,load_receipt_json,created_at"
                            + " FROM studio_agent_release_view WHERE id=? AND tenant_id=? AND"
                            + " space_id=? AND user_id=?",
                        id,
                        a.tenantId(),
                        a.spaceId(),
                        a.userId());
        if (r == null) throw fail(404, "AGENT_RELEASE_NOT_FOUND");
        return r;
    }

    JsonNode replay(Connection c, Accounts.Actor a, String key, String digest) throws Exception {
        var r =
                one(
                        c,
                        "SELECT request_hash,response_json FROM studio_agent_publish_request_view WHERE"
                                + " tenant_id=? AND space_id=? AND user_id=? AND request_key=?",
                        a.tenantId(),
                        a.spaceId(),
                        a.userId(),
                        key);
        if (r == null) return null;
        if (!text(r, "request_hash").equals(digest)) throw fail(409, "IDEMPOTENCY_CONFLICT");
        return ConfigurationStore.JSON.readTree(text(r, "response_json"));
    }

    void record(Connection c, Accounts.Actor a, String key, String digest, JsonNode response)
            throws Exception {
        update(
                c,
                "INSERT INTO studio_agent_publish_request_view"
                    + " (tenant_id,space_id,user_id,request_key,request_hash,response_json,created_at)"
                    + " VALUES (?,?,?,?,?,?,?)",
                a.tenantId(),
                a.spaceId(),
                a.userId(),
                key,
                digest,
                io.agentstudio.platform.persistence.Jdbc.document(c,json(response)),
                System.currentTimeMillis());
    }

    void lockAgent(Connection c, Accounts.Actor a, String agent) throws Exception {
        resources.writeContext(c, a);
        if (one(
                        c,
                        "SELECT current_revision FROM studio_agent_app WHERE tenant_id=? AND"
                                + " space_id=? AND agent_id=? AND created_by=? FOR UPDATE",
                        a.tenantId(),
                        a.spaceId(),
                        agent,
                        a.userId())
                == null) throw fail(404, "AGENT_NOT_FOUND");
    }

    static void matchPointer(Map<String, Object> pointer, long expected) {
        if ((pointer == null ? 0 : number(pointer, "revision")) != expected)
            throw fail(409, "PUBLICATION_POINTER_CONFLICT");
    }

    JsonNode registered(Accounts.Actor a, JsonNode saved) throws Exception {
        if (prepare == null) throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
        var definition = saved.path("definition");
        JsonNode result;
        try {
            RuntimePolicy.validate(definition);
            result = prepare.load(a.principal(), saved);
        } catch (ConfigurationStore.Failure e) {
            throw fail(e.status, "PUBLICATION_LOAD_FAILED_" + e.getMessage());
        } catch (Exception e) {
            throw fail(502, "PUBLICATION_LOAD_FAILED");
        }
        if (result == null
                || !result.isObject()
                || !result.path("loadStatus").asText().equals("registered")
                // Only legacy AgentScope registrations may omit the engine.
                || ((result.has("engine") || !RuntimePolicy.agentScope(definition) || RuntimePolicy.gatewayRoles(definition))
                        && !ExecutionLinks.matchesEngine(definition, result.path("engine").asText()))
                || result.path("officialAgentId").asText().isBlank()
                || result.path("officialDefinitionVersion").asText().isBlank()
                || !result.path("agentId").asText().equals(saved.path("id").asText())
                || result.path("configurationRevision").asLong() != saved.path("revision").asLong()
                || !result.path("contentSha256")
                        .asText()
                        .equals(saved.path("contentSha256").asText()))
            throw fail(502, "PUBLICATION_LOAD_RECEIPT_INVALID");
        return result;
    }

    /** Re-publishing or rolling back must not silently replace the engine of a frozen release. */
    private static void verifyRelease(Map<String, Object> release, JsonNode saved, JsonNode receipt)
            throws Exception {
        if (!text(release, "configuration_hash").equals(saved.path("contentSha256").asText()))
            throw fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        if (RuntimePolicy.agentScope(saved.path("definition")) && !RuntimePolicy.gatewayRoles(saved.path("definition"))) return;
        var pin = ConfigurationStore.JSON.readTree(text(release, "load_receipt_json"));
        if (pin == null || !pin.path("engine").equals(receipt.path("engine"))
                || !pin.path("officialAgentId").equals(receipt.path("officialAgentId"))
                || !pin.path("officialDefinitionVersion").equals(receipt.path("officialDefinitionVersion")))
            throw fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
    }

    public JsonNode publish(Accounts.Actor a, String agent, JsonNode body, String requestKey)
            throws Exception {
        fields(body, "expectedRevision", "expectedDeploymentRevision");
        long expected = revision(body, "expectedRevision", false),
                expectedPointer = revision(body, "expectedDeploymentRevision", true);
        RequestFields.requestKey(requestKey);
        String digest = ConfigurationStore.hash("publish:" + agent + ":" + json(body));
        var replay = db.read(c -> replay(c, a, requestKey, digest));
        if (replay != null) return replay;
        var saved = store.get(a.principal(), agent, expected);
        var current = store.get(a.principal(), agent, null);
        if (current.path("revision").asLong() != expected) throw fail(409, "REVISION_CONFLICT");
        db.read(
                c -> {
                    matchPointer(pointer(c, a, agent, false), expectedPointer);
                    return null;
                });
        var receipt = registered(a, saved);
        return db.tx(
                c -> {
                    lockAgent(c, a, agent);
                    var previous = replay(c, a, requestKey, digest);
                    if (previous != null) return previous;
                    var row =
                            one(
                                    c,
                                    "SELECT current_revision FROM studio_agent_app_view WHERE tenant_id=?"
                                            + " AND workspace_id=? AND agent_id=?",
                                    a.tenantId(),
                                    a.spaceId(),
                                    agent);
                    if (number(row, "current_revision") != expected)
                        throw fail(409, "REVISION_CONFLICT");
                    var pointer = pointer(c, a, agent, true);
                    matchPointer(pointer, expectedPointer);
                    var publication =
                            one(
                                    c,
                                    "SELECT"
                                        + " id,tenant_id,space_id,user_id,agent_id,version_number,configuration_revision,configuration_hash,application_version_id,load_receipt_json,created_at"
                                        + " FROM studio_agent_release_view WHERE tenant_id=? AND"
                                        + " space_id=? AND user_id=? AND agent_id=? AND"
                                        + " configuration_revision=?",
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId(),
                                    agent,
                                    expected);
                    if (publication == null) {
                        var count =
                                one(
                                        c,
                                        "SELECT MAX(version_number) AS latest FROM"
                                            + " studio_agent_release_view WHERE tenant_id=? AND"
                                            + " space_id=? AND agent_id=?",
                                        a.tenantId(),
                                        a.spaceId(),
                                        agent);
                        long version =
                                count.get("latest") == null
                                        ? 1
                                        : ((Number) count.get("latest")).longValue() + 1;
                        String release = id(),
                                applicationVersion =
                                        saved.at("/definition/presentation/versionId").asText();
                        if (applicationVersion.isBlank()) applicationVersion = release;
                        update(
                                c,
                                "INSERT INTO studio_agent_release_view"
                                    + " (id,tenant_id,space_id,user_id,agent_id,version_number,configuration_revision,configuration_hash,application_version_id,load_receipt_json,created_at)"
                                    + " VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                                release,
                                a.tenantId(),
                                a.spaceId(),
                                a.userId(),
                                agent,
                                version,
                                expected,
                                saved.path("contentSha256").asText(),
                                applicationVersion,
                                io.agentstudio.platform.persistence.Jdbc.document(c,json(receipt)),
                                System.currentTimeMillis());
                        publication = release(c, a, release);
                    } else {
                        verifyRelease(publication, saved, receipt);
                    }
                    var result = switchPointer(c, a, agent, pointer, publication, "publish");
                    record(c, a, requestKey, digest, result);
                    audit(c, a, "agent.published", agent);
                    return result;
                });
    }

    public JsonNode rollback(Accounts.Actor a, String deployment, JsonNode body, String requestKey)
            throws Exception {
        fields(body, "releaseId", "expectedRevision");
        long expected = revision(body, "expectedRevision", false);
        String target = RequestFields.uuid(required(body, "releaseId", 64));
        RequestFields.requestKey(requestKey);
        String digest = ConfigurationStore.hash("rollback:" + deployment + ":" + json(body));
        var replay = db.read(c -> replay(c, a, requestKey, digest));
        if (replay != null) return replay;
        var selected =
                db.read(
                        c -> {
                            var pointer =
                                    one(
                                            c,
                                            "SELECT"
                                                + " id,tenant_id,space_id,user_id,agent_id,revision,release_id,previous_release_id,updated_at"
                                                + " FROM studio_agent_deployment_view WHERE id=? AND"
                                                + " tenant_id=? AND space_id=? AND user_id=?",
                                            deployment,
                                            a.tenantId(),
                                            a.spaceId(),
                                            a.userId());
                            if (pointer == null) throw fail(404, "AGENT_DEPLOYMENT_NOT_FOUND");
                            matchPointer(pointer, expected);
                            var release = release(c, a, target);
                            if (!text(release, "agent_id").equals(text(pointer, "agent_id")))
                                throw fail(404, "AGENT_RELEASE_NOT_FOUND");
                            return release;
                        });
        String agent = text(selected, "agent_id");
        var saved = store.get(a.principal(), agent, number(selected, "configuration_revision"));
        var receipt = registered(a, saved);
        return db.tx(
                c -> {
                    lockAgent(c, a, agent);
                    var previous = replay(c, a, requestKey, digest);
                    if (previous != null) return previous;
                    var pointer = pointer(c, a, agent, true);
                    if (pointer == null || !text(pointer, "id").equals(deployment))
                        throw fail(404, "AGENT_DEPLOYMENT_NOT_FOUND");
                    matchPointer(pointer, expected);
                    var release = release(c, a, target);
                    verifyRelease(release, saved, receipt);
                    var result = switchPointer(c, a, agent, pointer, release, "rollback");
                    record(c, a, requestKey, digest, result);
                    audit(c, a, "agent.rolled_back", agent);
                    return result;
                });
    }

    ObjectNode switchPointer(
            Connection c,
            Accounts.Actor a,
            String agent,
            Map<String, Object> pointer,
            Map<String, Object> release,
            String action)
            throws Exception {
        String target = text(release, "id"),
                deployment = pointer == null ? id() : text(pointer, "id");
        long now = System.currentTimeMillis();
        if (pointer == null)
            update(
                    c,
                    "INSERT INTO studio_agent_deployment_view"
                        + " (id,tenant_id,space_id,user_id,agent_id,revision,release_id,previous_release_id,updated_at)"
                        + " VALUES (?,?,?,?,?,?,?,NULL,?)",
                    deployment,
                    a.tenantId(),
                    a.spaceId(),
                    a.userId(),
                    agent,
                    1,
                    target,
                    now);
        else if (!text(pointer, "release_id").equals(target))
            update(
                    c,
                    "UPDATE studio_agent_deployment_view SET"
                        + " revision=revision+1,previous_release_id=release_id,release_id=?,updated_at=?"
                        + " WHERE id=?",
                    target,
                    now,
                    deployment);
        if (pointer == null || !target.equals(text(pointer, "release_id"))) {
            update(
                    c,
                    "INSERT INTO studio_agent_deploy_log"
                        + " (tenant_id,space_id,user_id,agent_id,deployment_id,revision,previous_release_id,release_id,action_code,occurred_at)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?)",
                    a.tenantId(),
                    a.spaceId(),
                    a.userId(),
                    agent,
                    deployment,
                    pointer == null ? 1 : number(pointer, "revision") + 1,
                    pointer == null ? null : text(pointer, "release_id"),
                    target,
                    action,
                    now);
        }
        var result = object();
        result.set("release", releaseView(release));
        result.set("deployment", pointerView(pointer(c, a, agent, false), release));
        result.set("channels", channels());
        return result;
    }

    JsonNode channels() {
        return object().put("web", webEnabled)
                .put("mobile", mobileEnabled)
                .put("external", externalEnabled);
    }

    public static ObjectNode releaseView(Map<String, Object> r) {
        return object().put("id", text(r, "id"))
                .put("applicationId", text(r, "agent_id"))
                .put("applicationVersionId", text(r, "application_version_id"))
                .put("version", number(r, "version_number"))
                .put("configurationRevision", number(r, "configuration_revision"))
                .put("contentSha256", text(r, "configuration_hash"))
                .put("createdAt", Instant.ofEpochMilli(number(r, "created_at")).toString())
                .put("loadStatus", "registered");
    }

    public static ObjectNode pointerView(Map<String, Object> pointer, Map<String, Object> release) {
        var view =
                object().put("id", text(pointer, "id"))
                        .put("revision", number(pointer, "revision"))
                        .put("releaseId", text(pointer, "release_id"))
                        .put("publishedVersion", number(release, "version_number"))
                        .put("configurationRevision", number(release, "configuration_revision"));
        if (pointer.get("previous_release_id") == null) view.putNull("previousReleaseId");
        else view.put("previousReleaseId", text(pointer, "previous_release_id"));
        return view;
    }

    Object releases(Accounts.Actor a, String agent) throws Exception {
        store.get(a.principal(), agent, null);
        return db.read(
                c -> {
                    var result = object();
                    var items = result.putArray("items");
                    for (var row :
                            rows(
                                    c,
                                    "SELECT"
                                        + " id,tenant_id,space_id,user_id,agent_id,version_number,configuration_revision,configuration_hash,application_version_id,load_receipt_json,created_at"
                                        + " FROM studio_agent_release_view WHERE tenant_id=? AND"
                                        + " space_id=? AND user_id=? AND agent_id=? ORDER BY"
                                        + " version_number DESC",
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId(),
                                    agent)) items.add(releaseView(row));
                    var pointer = pointer(c, a, agent, false);
                    if (pointer == null) result.putNull("deployment");
                    else
                        result.set(
                                "deployment",
                                pointerView(pointer, release(c, a, text(pointer, "release_id"))));
                    result.set("channels", channels());
                    // The address belongs to the application. PublishedExecution checks the release at dispatch.
                    if (externalEnabled)
                        result.put("streamPath", "/agent/chat_stream/" + a.spaceId() + "/" + agent);
                    return result;
                });
    }

    Object versions(Accounts.Actor a, String agent) throws Exception {
        store.get(a.principal(), agent, null);
        return db.read(
                c -> {
                    var result = object();
                    var items = result.putArray("items");
                    for (var r :
                            rows(
                                    c,
                                    "SELECT"
                                        + " p.id,p.tenant_id,p.space_id,p.user_id,p.agent_id,p.version_number,p.configuration_revision,p.configuration_hash,p.application_version_id,p.load_receipt_json,p.created_at,r.definition_json"
                                        + " FROM studio_agent_release_view p JOIN"
                                        + " studio_agent_config_view r ON r.tenant_id=p.tenant_id"
                                        + " AND r.workspace_id=p.space_id AND r.agent_id=p.agent_id"
                                        + " AND r.revision=p.configuration_revision WHERE"
                                        + " p.tenant_id=? AND p.space_id=? AND p.user_id=? AND"
                                        + " p.agent_id=? ORDER BY p.version_number DESC",
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId(),
                                    agent)) {
                        var item = releaseView(r);
                        item.put("releaseId", text(r, "id"))
                                .put("id", text(r, "application_version_id"));
                        item.set(
                                "definition",
                                ConfigurationStore.JSON.readTree(text(r, "definition_json")));
                        items.add(item);
                    }
                    return result;
                });
    }

    /** Batch one query for an application page; no per-application pool acquisition. */
    public void decorateAll(Accounts.Actor a, List<ObjectNode> summaries) throws Exception {
        if (summaries.isEmpty()) return;
        var byId = new HashMap<String, ObjectNode>();
        for (var summary : summaries) byId.put(summary.path("id").asText(), summary);
        var args = new ArrayList<Object>(List.of(a.tenantId(), a.spaceId(), a.userId()));
        args.addAll(byId.keySet());
        String placeholders = String.join(",", Collections.nCopies(byId.size(), "?"));
        var records =
                db.read(
                        c ->
                                rows(
                                        c,
                                        "SELECT p.agent_id,MAX(p.version_number) AS"
                                            + " latest_version,d.id AS deployment_id,d.revision AS"
                                            + " pointer_revision,d.release_id,d.previous_release_id,currentp.version_number"
                                            + " AS published_version,currentp.configuration_revision"
                                            + " FROM studio_agent_release_view p LEFT JOIN"
                                            + " studio_agent_deployment_view d ON"
                                            + " d.tenant_id=p.tenant_id AND d.space_id=p.space_id"
                                            + " AND d.user_id=p.user_id AND d.agent_id=p.agent_id"
                                            + " LEFT JOIN studio_agent_release_view currentp ON"
                                            + " currentp.id=d.release_id WHERE p.tenant_id=? AND"
                                            + " p.space_id=? AND p.user_id=? AND p.agent_id IN ("
                                                + placeholders
                                                + ") GROUP BY"
                                                + " p.agent_id,d.id,d.revision,d.release_id,d.previous_release_id,currentp.version_number,currentp.configuration_revision",
                                        args.toArray()));
        for (var row : records) applySummary(byId.get(text(row, "agent_id")), row);
    }

    static void applySummary(ObjectNode summary, Map<String, Object> r) {
        if (r.get("latest_version") == null) return;
        summary.put("latestVersion", number(r, "latest_version"));
        if (r.get("published_version") != null) {
            summary.put("publishedVersion", number(r, "published_version"))
                    .put("deploymentId", text(r, "deployment_id"))
                    .put(
                            "status",
                            summary.path("currentDraftRevision").asLong()
                                            == number(r, "configuration_revision")
                                    ? "published"
                                    : "pending_publish");
            var pointer =
                    summary.putObject("publication")
                            .put("id", text(r, "deployment_id"))
                            .put("revision", number(r, "pointer_revision"))
                            .put("releaseId", text(r, "release_id"))
                            .put("configurationRevision", number(r, "configuration_revision"));
            if (r.get("previous_release_id") != null)
                pointer.put("previousReleaseId", text(r, "previous_release_id"));
            else pointer.putNull("previousReleaseId");
        }
    }
}
