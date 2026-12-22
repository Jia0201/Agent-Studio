package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RequestFields;

import java.net.URI;
import java.sql.Connection;
import java.util.*;

/**
 * Experience configuration/publication authority; never creates consumers or writes execution
 * state.
 */
public final class ExperienceApplications {
    static final String KIND = "experience";
    final Resources resources;
    final ConfigurationStore configurations;
    final MobileHomes homes;
    final String publicBaseUrl;
    final java.util.function.BooleanSupplier previewReady, publicReady, customerReady;
    final ContractValidator draftContract = new ContractValidator("experience-draft.schema.json"),
            publishContract = new ContractValidator("experience-publish.schema.json"),
            unpublishContract = new ContractValidator("experience-unpublish.schema.json");

    record Snapshot(
            Accounts.Actor owner, String experienceId, String publicId, JsonNode publication) {}

    ExperienceApplications(
            Resources resources, ConfigurationStore configurations, String publicBaseUrl) {
        this(resources, configurations, publicBaseUrl, () -> false, () -> false, () -> false);
    }

    public ExperienceApplications(
            Resources resources,
            ConfigurationStore configurations,
            String publicBaseUrl,
            java.util.function.BooleanSupplier previewReady,
            java.util.function.BooleanSupplier publicReady,
            java.util.function.BooleanSupplier customerReady) {
        this.resources = resources;
        this.configurations = configurations;
        this.homes = new MobileHomes(resources);
        this.publicBaseUrl =
                publicBaseUrl == null || publicBaseUrl.isBlank() ? null : base(publicBaseUrl);
        this.previewReady = previewReady;
        this.publicReady = publicReady;
        this.customerReady = customerReady;
    }

    static ObjectNode object() {
        return ConfigurationStore.JSON.createObjectNode();
    }

    static String base(String value) {
        try {
            URI uri = URI.create(value);
            if (uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null
                    || !uri.normalize().equals(uri)
                    || !safeScheme(uri)
                    || uri.getPort() > 65535
                    || uri.getPort() == 0) throw new IllegalArgumentException();
            return uri.toASCIIString().replaceAll("/+$", "");
        } catch (Exception invalid) {
            throw fail(400, "INVALID_EXPERIENCE_PUBLIC_BASE");
        }
    }

    static boolean safeScheme(URI uri) {
        return "https".equals(uri.getScheme())
                || "http".equals(uri.getScheme())
                        && Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(uri.getHost());
    }

    static String origin(String value) {
        try {
            URI uri = URI.create(value);
            if (!value.equals(value.trim())
                    || uri.getHost() == null
                    || uri.getHost().contains("*")
                    || uri.getUserInfo() != null
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null
                    || uri.getRawPath() != null && !uri.getRawPath().isEmpty()
                    || !safeScheme(uri)
                    || uri.getPort() > 65535
                    || uri.getPort() == 0) throw new IllegalArgumentException();
            return value;
        } catch (Exception invalid) {
            throw fail(400, "INVALID_EMBED_ORIGIN");
        }
    }

    JsonNode owned(Accounts.Actor actor, String id) throws Exception {
        RequestFields.uuid(id);
        return resources.db.read(
                c -> {
                    WorkspaceScope.access(c, actor);
                    return resources.get(c, actor, KIND, id, null, false);
                });
    }

    ObjectNode draft(JsonNode input) {
        if (!draftContract.valid(input)) throw fail(400, "INVALID_EXPERIENCE_DRAFT");
        return object().put("name", required(input, "name", 80))
                .put("homeId", input.path("homeId").asText())
                .put("applicationId", input.path("applicationId").asText());
    }

    void references(Connection c, Accounts.Actor actor, JsonNode draft) throws Exception {
        String application = draft.path("applicationId").asText();
        var home =
                resources.get(
                        c, actor, MobileHomes.KIND, draft.path("homeId").asText(), null, false);
        binding(home.path("document"), application);
        if (one(
                        c,
                        "SELECT agent_id FROM studio_agent_app_view WHERE tenant_id=? AND workspace_id=?"
                                + " AND agent_id=? AND created_by=?",
                        actor.tenantId(),
                        actor.spaceId(),
                        application,
                        actor.userId())
                == null) throw fail(404, "AGENT_NOT_FOUND");
    }

    static void binding(JsonNode document, String application) {
        if (document.hasNonNull("applicationId")
                && !document.path("applicationId").asText().equals(application))
            throw fail(409, "HOME_APPLICATION_MISMATCH");
    }

    ObjectNode body(JsonNode resource) {
        var out = (ObjectNode) resource.deepCopy();
        Resources.strip(out);
        return out;
    }

    static ObjectNode summary(JsonNode resource) {
        var draft = resource.path("draft");
        var publication = resource.path("publication");
        boolean published = publication.isObject(), enabled = resource.path("enabled").asBoolean();
        var out =
                object().put("id", resource.path("id").asText())
                        .put("name", draft.path("name").asText())
                        .put("status", enabled ? "published" : published ? "offline" : "draft")
                        .put("updatedAt", resource.path("updatedAt").asText())
                        .put("homeId", draft.path("homeId").asText())
                        .put("applicationId", draft.path("applicationId").asText())
                        .put(
                                "hasUnpublishedChanges",
                                !published
                                        || !Passwords.digest(draft.toString())
                                                .equals(publication.path("draftHash").asText()));
        if (published) out.set("publishedVersion", publication.path("version"));
        else out.putNull("publishedVersion");
        return out;
    }

    JsonNode record(JsonNode resource) {
        var out = object();
        out.set("experience", summary(resource));
        var draft = (ObjectNode) resource.path("draft").deepCopy();
        draft.put("revision", resource.path("revision").asText());
        out.set("draft", draft);
        if (resource.path("publication") instanceof ObjectNode publication) {
            var view = publication.deepCopy();
            view.remove("engine");
            out.set("publication", view);
        }
        return out;
    }

    JsonNode detail(Accounts.Actor actor, String id) throws Exception {
        return record(owned(actor, id));
    }

    JsonNode list(Accounts.Actor actor, String search, int page, int pageSize) throws Exception {
        if (search == null) search = "";
        if (search.length() > 120 || page < 1 || page > 100000 || pageSize < 1 || pageSize > 100)
            throw fail(400, "INVALID_EXPERIENCE_PAGE");
        String query = search;
        return resources.db.read(
                c -> {
                    WorkspaceScope.access(c, actor);
                    String filter =
                            " FROM studio_res_item_view r JOIN studio_res_version_view v ON"
                                    + " v.resource_id=r.id AND v.revision=r.revision WHERE"
                                    + " r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND"
                                    + " r.kind='experience' AND r.deleted=FALSE AND"
                                    + " JSON_VALUE(v.body_json,'$.draft.name') LIKE ? ESCAPE '!'";
                    String pattern =
                            "%"
                                    + query.replace("!", "!!").replace("%", "!%").replace("_", "!_")
                                    + "%";
                    var args =
                            new ArrayList<Object>(
                                    List.of(
                                            actor.tenantId(),
                                            actor.spaceId(),
                                            actor.userId(),
                                            pattern));
                    var count = one(c, "SELECT COUNT(*) AS total" + filter, args.toArray());

                    var response =
                            object().put("total", number(count, "total"))
                                    .put("page", page)
                                    .put("pageSize", pageSize);
                    var items = response.putArray("items");
                    for (var row :
                            io.agentstudio.platform.persistence.PlatformOrm.page(
                                    c,
                                    "SELECT r.id,r.revision,v.body_json,v.created_at"
                                            + filter
                                            + " ORDER BY v.created_at DESC,r.id",
                                    args,
                                    (long) (page - 1) * pageSize,
                                    pageSize)) {
                        var resource =
                                (ObjectNode)
                                        ConfigurationStore.JSON.readTree(text(row, "body_json"));
                        resource.put("id", text(row, "id"))
                                .put("revision", number(row, "revision"))
                                .put(
                                        "updatedAt",
                                        java.time.Instant.ofEpochMilli(number(row, "created_at"))
                                                .toString());
                        items.add(summary(resource));
                    }
                    response.putObject("capabilities")
                            .put("create", true)
                            .put("preview", previewReady.getAsBoolean())
                            .put(
                                    "publish",
                                    publicBaseUrl != null
                                            && (publicReady.getAsBoolean()
                                                    || customerReady.getAsBoolean()))
                            .put(
                                    "publicVisitor",
                                    publicBaseUrl != null && publicReady.getAsBoolean())
                            .put(
                                    "customerIdentity",
                                    publicBaseUrl != null && customerReady.getAsBoolean())
                            .put("floating", false);
                    return response;
                });
    }

    JsonNode create(Accounts.Actor actor, JsonNode input, String key) throws Exception {
        var draft = draft(input);
        return homes.mutations.once(
                actor,
                "experience-create",
                key,
                draft,
                c -> {
                    references(c, actor, draft);
                    var body =
                            object().put("name", draft.path("name").asText())
                                    .put("enabled", false)
                                    .put("publicationCounter", 0);
                    body.set("draft", draft);
                    body.putNull("publication");
                    return record(resources.save(c, actor, KIND, null, body, null));
                });
    }

    JsonNode saveDraft(
            Accounts.Actor actor, String id, long expectedRevision, JsonNode input, String key)
            throws Exception {
        RequestFields.uuid(id);
        if (expectedRevision < 1) throw fail(400, "EXPECTED_REVISION_REQUIRED");
        var draft = draft(input);
        return homes.mutations.once(
                actor,
                "experience-save:" + id,
                key,
                node(Map.of("draft", draft, "expectedRevision", expectedRevision)),
                c -> {
                    var current = resources.get(c, actor, KIND, id, null, true);
                    references(c, actor, draft);
                    var body = body(current);
                    body.put("name", draft.path("name").asText());
                    body.set("draft", draft);
                    return record(resources.save(c, actor, KIND, id, body, expectedRevision));
                });
    }

    ObjectNode freeze(Connection c, Accounts.Actor actor, JsonNode draft) throws Exception {
        references(c, actor, draft);
        String homeId = draft.path("homeId").asText(),
                application = draft.path("applicationId").asText();
        var pointer = homes.pointer(c, actor, homeId);
        if (pointer == null) throw fail(409, "HOME_NOT_PUBLISHED");
        var home =
                resources.get(
                        c,
                        actor,
                        MobileHomes.KIND,
                        homeId,
                        pointer.path("revisionPinned").asLong(),
                        false);
        if (!home.path("versionId").equals(pointer.path("versionIdPinned")))
            throw fail(409, "HOME_PUBLICATION_MISMATCH");
        binding(home.path("document"), application);
        var release =
                one(
                        c,
                        "SELECT"
                            + " p.id,p.tenant_id,p.space_id,p.user_id,p.agent_id,p.version_number,p.configuration_revision,p.configuration_hash,p.application_version_id,p.load_receipt_json,p.created_at,d.id"
                            + " AS deployment_id,r.definition_json,r.content_sha256 FROM"
                            + " studio_agent_deployment_view d JOIN studio_agent_release_view p ON"
                            + " p.id=d.release_id AND p.agent_id=d.agent_id AND"
                            + " p.tenant_id=d.tenant_id AND p.space_id=d.space_id AND"
                            + " p.user_id=d.user_id JOIN studio_agent_config_view r ON"
                            + " r.agent_id=p.agent_id AND r.tenant_id=p.tenant_id AND"
                            + " r.workspace_id=p.space_id AND r.revision=p.configuration_revision"
                            + " AND r.created_by=p.user_id WHERE d.tenant_id=? AND d.space_id=? AND"
                            + " d.user_id=? AND d.agent_id=?",
                        actor.tenantId(),
                        actor.spaceId(),
                        actor.userId(),
                        application);
        if (release == null) throw fail(409, "AGENT_NOT_PUBLISHED");
        String hash = text(release, "configuration_hash");
        if (!hash.equals(text(release, "content_sha256"))
                || !hash.equals(Passwords.digest(text(release, "definition_json"))))
            throw fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        var result =
                object().put("homeId", homeId)
                        .put("homeVersionId", home.path("versionId").asText())
                        .put("applicationId", application)
                        .put("applicationVersionId", text(release, "application_version_id"))
                        .put(
                                "configurationRevision",
                                Long.toString(number(release, "configuration_revision")))
                        .put("configurationSha256", hash)
                        .put("releaseId", text(release, "id"))
                        .put("draftHash", Passwords.digest(draft.toString()));
        String engine = PublishedExecution.releaseEngine(release);
        if (engine != null) result.put("engine", engine);
        var presentation =
                result.putObject("presentation")
                        .put("homeId", homeId)
                        .put("versionId", home.path("versionId").asText())
                        .put("revision", home.path("revision").asText())
                        .put("applicationId", application)
                        .put("deploymentId", text(release, "deployment_id"));
        presentation.set("document", home.path("document").deepCopy());
        presentation.putArray("cards");
        return result;
    }

    JsonNode publish(Accounts.Actor actor, String id, JsonNode input, String key) throws Exception {
        RequestFields.uuid(id);
        if (!publishContract.valid(input)) throw fail(400, "INVALID_EXPERIENCE_PUBLICATION");
        for (var item : input.path("embedOrigins")) origin(item.asText());
        RequestFields.expectedRevision(input);
        if (publicBaseUrl == null) throw fail(503, "EXPERIENCE_PUBLIC_BASE_UNCONFIGURED");
        if (!(input.path("accessMode").asText().equals("public") ? publicReady : customerReady)
                .getAsBoolean()) throw fail(503, "EXPERIENCE_ACCESS_NOT_READY");
        return homes.mutations.once(
                actor,
                "experience-publish:" + id,
                key,
                input,
                c -> {
                    var current = resources.get(c, actor, KIND, id, null, true);
                    long revision = RequestFields.expectedRevision(input);
                    if (current.path("revision").asLong() != revision)
                        throw fail(409, "RESOURCE_VERSION_CONFLICT");
                    var publication = freeze(c, actor, current.path("draft"));
                    long version = current.path("publicationCounter").asLong() + 1;
                    publication
                            .put("version", Long.toString(version))
                            .put("publicId", id)
                            .put("accessMode", input.path("accessMode").asText())
                            .put("url", publicBaseUrl + "/e/" + id)
                            .put("publishedAt", java.time.Instant.now().toString());
                    publication.set("embedOrigins", input.path("embedOrigins").deepCopy());
                    var body = body(current);
                    body.put("enabled", true).put("publicationCounter", version);
                    body.set("publication", publication);
                    return record(resources.save(c, actor, KIND, id, body, revision));
                });
    }

    JsonNode unpublish(Accounts.Actor actor, String id, JsonNode input, String key)
            throws Exception {
        RequestFields.uuid(id);
        if (!unpublishContract.valid(input)) throw fail(400, "INVALID_EXPERIENCE_UNPUBLISH");
        RequestFields.expectedRevision(input);
        return homes.mutations.once(
                actor,
                "experience-unpublish:" + id,
                key,
                input,
                c -> {
                    var current = resources.get(c, actor, KIND, id, null, true);
                    var body = body(current);
                    body.put("enabled", false);
                    return record(
                            resources.save(
                                    c,
                                    actor,
                                    KIND,
                                    id,
                                    body,
                                    RequestFields.expectedRevision(input)));
                });
    }

    Snapshot published(String publicId) throws Exception {
        RequestFields.uuid(publicId);
        return resources.db.read(
                c -> {
                    var row =
                            one(
                                    c,
                                    "SELECT"
                                        + " r.id,r.tenant_id,r.space_id,r.owner_id,r.kind,r.revision,r.deleted,r.created_at,v.body_json,v.content_hash"
                                        + " FROM studio_res_item_view r JOIN"
                                        + " studio_res_version_view v ON v.resource_id=r.id AND"
                                        + " v.revision=r.revision WHERE r.id=? AND"
                                        + " r.kind='experience' AND r.deleted=FALSE",
                                    publicId);
                    if (row == null) throw fail(404, "EXPERIENCE_NOT_FOUND");
                    if (!Passwords.digest(text(row, "body_json")).equals(text(row, "content_hash")))
                        throw fail(409, "EXPERIENCE_PUBLICATION_HASH_MISMATCH");
                    var context =
                            one(
                                    c,
                                    Accounts.CONTEXT + " AND u.id=? AND s.id=?",
                                    text(row, "owner_id"),
                                    text(row, "space_id"));
                    if (context == null
                            || !text(context, "tenant_id").equals(text(row, "tenant_id")))
                        throw fail(403, "EXPERIENCE_OWNER_UNAVAILABLE");
                    var body = ConfigurationStore.JSON.readTree(text(row, "body_json"));
                    if (!body.path("enabled").asBoolean() || !body.path("publication").isObject())
                        throw fail(404, "EXPERIENCE_UNPUBLISHED");
                    return new Snapshot(
                            Accounts.actor(context, ""),
                            publicId,
                            publicId,
                            body.path("publication").deepCopy());
                });
    }

    Snapshot preview(Accounts.Actor actor, String id) throws Exception {
        RequestFields.uuid(id);
        if (!previewReady.getAsBoolean()) throw fail(503, "EXPERIENCE_PREVIEW_NOT_READY");
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, actor);
                    WorkspaceScope.access(c, actor);
                    var current = resources.get(c, actor, KIND, id, null, false);
                    var snapshot = freeze(c, actor, current.path("draft"));
                    snapshot.put("version", "0")
                            .put("draftRevision", current.path("revision").asText())
                            .put("accessMode", "preview");
                    snapshot.putArray("embedOrigins");
                    return new Snapshot(actor, id, id, snapshot);
                });
    }
}
