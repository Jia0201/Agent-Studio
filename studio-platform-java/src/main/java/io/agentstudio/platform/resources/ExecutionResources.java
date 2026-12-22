package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.validation.RuntimePolicy;

import java.util.*;

/** Versioned platform resources, resolved only for their authenticated owner. No execution loop. */
public final class ExecutionResources {
    private final Resources resources;
    private final SkillScripts scripts;

    public ExecutionResources(Resources resources) {
        this(resources, null);
    }

    public ExecutionResources(Resources resources, SkillScripts scripts) {
        this.resources = resources;
        this.scripts = scripts;
    }

    public SessionMode sessionMode() {
        return resources.sessionMode;
    }

    private Accounts.Actor actor(WorkspacePrincipal p) throws Exception {
        return resources.db.read(
                c -> {
                    var row =
                            one(
                                    c,
                                    Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?",
                                    p.userId(),
                                    p.workspaceId(),
                                    p.tenantId());
                    if (row == null) throw fail(403, "WORKSPACE_FORBIDDEN");
                    return Accounts.actor(row, "");
                });
    }

    public JsonNode resource(WorkspacePrincipal p, String kind, JsonNode pin) throws Exception {
        var a = actor(p);
        long revision;
        try {
            revision = Long.parseLong(pin.path("revision").asText());
            if (revision < 1) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            throw fail(400, "INVALID_RESOURCE_REVISION");
        }
        return resources.db.read(
                c -> resources.get(c, a, kind, pin.path("id").asText(), revision, false));
    }

    public JsonNode currentResource(WorkspacePrincipal p, String kind, String id) throws Exception {
        var a = actor(p);
        return resources.db.read(c -> resources.get(c, a, kind, id, null, false));
    }

    public List<JsonNode> listResources(WorkspacePrincipal p, String kind) throws Exception {
        var a = actor(p);
        return resources.list(a, kind);
    }

    public JsonNode attachedCard(WorkspacePrincipal principal, String id) throws Exception {
        return A2uiCardDirectory.forAgent(resources, actor(principal), id);
    }

    public JsonNode optionalResource(WorkspacePrincipal p, String kind, String id) throws Exception {
        try {
            return currentResource(p, kind, id);
        } catch (ConfigurationStore.Failure e) {
            if (e.status == 404) return null;
            throw e;
        }
    }

    public List<JsonNode> list(WorkspacePrincipal p, String kind) throws Exception {
        return resources.list(actor(p), kind);
    }

    public JsonNode freezeDefinition(WorkspacePrincipal p, JsonNode input) throws Exception {
        ObjectNode frozen = input.deepCopy();
        Accounts.Actor a = null;
        var icons = new ArrayList<JsonNode>();
        if (frozen.path("presentation").has("icon")) icons.add(frozen.at("/presentation/icon"));
        for (var member : frozen.at("/presentation/members"))
            if (member.has("icon")) icons.add(member.path("icon"));
        for (var icon : icons) {
            if (icon.path("kind").asText().equals("upload") && a == null) a = actor(p);
            AgentIconsApi.validate(resources, a, icon);
        }
        for (var member : frozen.path("members")) {
            for (var pin : member.path("skills")) {
                var skill = resource(p, "agent-resource", pin);
                if (!"skill".equals(skill.path("type").textValue()))
                    throw fail(422, "SKILL_EXECUTION_MODE_NOT_AUTHORIZED");
                if ("sandbox".equals(skill.at("/manifest/executionMode").textValue())) {
                    SkillScripts.require(scripts, frozen, member).policy(p, skill);
                }
            }
            var memoryIds =
                    frozen.path("presentation")
                            .path("members")
                            .path(member.path("key").asText())
                            .path("memoryResourceIds");
            if (member.has("memoryBindings") || !memoryIds.isEmpty())
                ((ObjectNode) member)
                        .set(
                                "memoryBindings",
                                FixedMemoryDefinition.bindings(this, p, frozen, member));
            var model = member.path("model");
            if (!model.isObject() || !model.path("id").asText().matches("[a-fA-F0-9-]{36}"))
                continue;
            if (a == null) a = actor(p);
            final Accounts.Actor owner = a;
            var dependency =
                    resources.db.read(
                            c -> {
                                var deployment =
                                        resources.get(
                                                c,
                                                owner,
                                                "deployment",
                                                model.path("id").asText(),
                                                Long.valueOf(model.path("revision").asText()),
                                                false);
                                ObjectNode result = ConfigurationStore.JSON.createObjectNode();
                                for (String kind : List.of("provider", "credential")) {
                                    String id = deployment.path(kind + "Id").asText();
                                    JsonNode supplied = model.path("dependencies").path(kind);
                                    if (!supplied.isMissingNode()
                                            && !id.equals(supplied.path("id").asText()))
                                        throw fail(403, "MODEL_DEPENDENCY_MISMATCH");
                                    var resource =
                                            resources.get(
                                                    c,
                                                    owner,
                                                    kind,
                                                    id,
                                                    supplied.isMissingNode()
                                                            ? null
                                                            : Long.valueOf(
                                                                    supplied.path("revision")
                                                                            .asText()),
                                                    false);
                                    if (kind.equals("provider") && !RuntimePolicy.agentScope(frozen)) {
                                        var route = AgentModelEndpoint.resolve(
                                                resources, resource, deployment.path("config"));
                                        RuntimePolicy.validateProtocol(frozen, route.protocol(), sessionMode());
                                    }
                                    result.putObject(kind)
                                            .put("id", id)
                                            .put("revision", resource.path("revision").asText());
                                }
                                return result;
                            });
            ((ObjectNode) model).set("dependencies", dependency);
        }
        return frozen;
    }

    public ObjectNode model(WorkspacePrincipal p, JsonNode pin) throws Exception {
        var a = actor(p);
        return resources.db.read(
                c -> {
                    var deployment =
                            resources.get(
                                    c,
                                    a,
                                    "deployment",
                                    pin.path("id").asText(),
                                    Long.valueOf(pin.path("revision").asText()),
                                    false);
                    String providerId = deployment.path("providerId").asText(),
                            credentialId = deployment.path("credentialId").asText();
                    var currentProvider = resources.get(c, a, "provider", providerId, null, false);
                    var currentCredential =
                            resources.get(c, a, "credential", credentialId, null, false);
                    available(currentProvider, currentCredential);
                    var dependencies = pin.path("dependencies");
                    if (dependencies.isObject()
                            && (!dependencies.at("/provider/id").asText().equals(providerId)
                                    || !dependencies
                                            .at("/credential/id")
                                            .asText()
                                            .equals(credentialId)))
                        throw fail(403, "MODEL_DEPENDENCY_MISMATCH");
                    var provider =
                            dependencies.isObject()
                                    ? resources.get(
                                            c,
                                            a,
                                            "provider",
                                            providerId,
                                            Long.valueOf(
                                                    dependencies.at("/provider/revision").asText()),
                                            false)
                                    : currentProvider;
                    var credential =
                            dependencies.isObject()
                                    ? resources.get(
                                            c,
                                            a,
                                            "credential",
                                            credentialId,
                                            Long.valueOf(
                                                    dependencies
                                                            .at("/credential/revision")
                                                            .asText()),
                                            false)
                                    : currentCredential;
                    available(provider, credential);
                    if (!credential.path("providerId").equals(provider.path("id")))
                        throw fail(403, "CREDENTIAL_PROVIDER_MISMATCH");
                    var config = deployment.path("config");
                    var route = AgentModelEndpoint.resolve(resources, provider, config);
                    var out =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("baseUrl", route.url())
                                    .put("modelName", config.path("model").asText())
                                    .put("credentialRef", "platform-version");
                    if (route.protocol() != null) out.put("protocol", route.protocol());
                    out.putObject("source")
                            .put("tenantId", p.tenantId())
                            .put("workspaceId", p.workspaceId())
                            .put("userId", p.userId())
                            .put("deploymentId", deployment.path("id").asText())
                            .put("deploymentRevision", deployment.path("revision").asLong())
                            .put("providerId", provider.path("id").asText())
                            .put("providerRevision", provider.path("revision").asLong())
                            .put("credentialId", credential.path("id").asText())
                            .put("credentialRevision", credential.path("revision").asLong());
                    return out;
                });
    }

    public String credential(JsonNode pin) throws Exception {
        var source = pin.path("source");
        var p =
                new WorkspacePrincipal(
                        source.path("tenantId").asText(),
                        source.path("workspaceId").asText(),
                        source.path("userId").asText());
        var a = actor(p);
        return resources.db.read(c -> resolveCredential(c, a, pin, true));
    }

    /** Validate the immutable resource chain without issuing a credential or re-enabling old access. */
    public void verifyFrozenPin(java.sql.Connection c, WorkspacePrincipal owner, JsonNode pin)
            throws Exception {
        var actor = new Accounts.Actor(owner.userId(), owner.workspaceId(), owner.tenantId(),
                "", "", false, "", "", "", "");
        resolveCredential(c, actor, pin, false);
    }

    private String resolveCredential(java.sql.Connection c, Accounts.Actor a, JsonNode pin,
            boolean issuing) throws Exception {
        var source = pin.path("source");
        var deployment =
                resources.get(
                        c,
                        a,
                        "deployment",
                        source.path("deploymentId").asText(),
                        source.path("deploymentRevision").asLong(),
                        false);
        if (!deployment
                        .path("credentialId")
                        .asText()
                        .equals(source.path("credentialId").asText())
                || !deployment
                        .path("providerId")
                        .asText()
                        .equals(source.path("providerId").asText()))
            throw fail(403, "MODEL_PIN_SCOPE_MISMATCH");
        if (issuing) {
            var currentProvider =
                    resources.get(
                            c,
                            a,
                            "provider",
                            source.path("providerId").asText(),
                            null,
                            false);
            var currentCredential =
                    resources.get(
                            c,
                            a,
                            "credential",
                            source.path("credentialId").asText(),
                            null,
                            false);
            available(currentProvider, currentCredential);
        }
        var credential =
                resources.get(
                        c,
                        a,
                        "credential",
                        source.path("credentialId").asText(),
                        source.path("credentialRevision").asLong(),
                        false);
        var provider = resources.get(c, a, "provider", source.path("providerId").asText(),
                source.path("providerRevision").asLong(), false);
        if (issuing) available(provider, credential);
        var config = deployment.path("config");
        var route = AgentModelEndpoint.resolve(resources, provider, config);
        if (!route.matches(pin) || !config.path("model").equals(pin.path("modelName")))
            throw fail(403, "MODEL_PIN_SCOPE_MISMATCH");
        return resources.modelSecret(a, credential, source.path("providerId").asText());
    }

    private static void available(JsonNode provider, JsonNode credential) {
        if (provider.has("enabled") && !provider.path("enabled").asBoolean()
                || !credential.path("enabled").asBoolean()
                || credential.path("revoked").asBoolean())
            throw fail(403, "MODEL_CREDENTIAL_UNAVAILABLE");
    }
}
