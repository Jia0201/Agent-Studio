package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.parameters.ModelParameters;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.DefinitionPolicy;
import io.agentstudio.platform.persistence.UserModelDefaults;
import io.agentstudio.platform.resources.Resources.ResourceKey;
import io.agentstudio.platform.validation.RequestFields;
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

    Accounts.Actor actor(WorkspacePrincipal p) throws Exception {
        return resources.db.read(c -> actor(c, p));
    }

    private static Accounts.Actor actor(java.sql.Connection c, WorkspacePrincipal p) throws Exception {
        var row = one(c, Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?",
                p.userId(), p.workspaceId(), p.tenantId());
        if (row == null) throw fail(403, "WORKSPACE_FORBIDDEN");
        return Accounts.actor(row, "");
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

    /** Resolve the exact publication for each member. Only model-facing metadata may leave the platform. */
    public JsonNode customTools(WorkspacePrincipal p, JsonNode member) throws Exception {
        if (!sessionMode().scoped()) throw fail(422, "CUSTOM_TOOL_GATEWAY_REQUIRED");
        return resources.db.read(c -> {
            var actor = actor(c, p);
            var tools = ConfigurationStore.JSON.createArrayNode();
            var names = new HashSet<String>();
            for (var pin : member.path("customToolBindings")) {
                var tool = resources.get(c, actor, "agent-resource", pin.path("id").asText(),
                        RequestFields.revision(pin.path("revision").asText()), false);
                var manifest = tool.path("manifest");
                String name = manifest.path("functionName").asText("");
                if (!"tool".equals(tool.path("type").textValue()) || !ToolValidation.validFunctionName(name)
                        || !manifest.path("workspaceId").isTextual()
                        || !manifest.path("workspaceRevision").isTextual()
                        || !ToolValidation.KINDS.contains(manifest.path("kind").asText(""))
                        || manifest.path("description").asText("").isBlank()
                        || !"object".equals(manifest.at("/inputSchema/type").textValue()))
                    throw fail(422, "INVALID_CUSTOM_TOOL_BINDING");
                if (!names.add(name)) throw fail(422, "DUPLICATE_TOOL_NAME");
                tools.addObject().put("memberKey", member.path("key").asText())
                        .put("resourceVersionId", tool.path("versionId").asText())
                        .put("name", name).put("description", manifest.get("description").asText())
                        .set("parametersSchema", manifest.get("inputSchema"));
            }
            return tools;
        });
    }

    public JsonNode freezeDefinition(WorkspacePrincipal p, JsonNode input) throws Exception {
        if (input.has("completionPolicy") && sessionMode() != SessionMode.EXECUTION)
            throw fail(422, "COMPLETION_POLICY_REQUIRES_EXECUTION");
        ObjectNode frozen = input.deepCopy();
        RuntimePolicy.requireRoleGateway(frozen, sessionMode());
        // Preserve the gateway binding used for revision checks and session continuation
        // without retaining model choices from retired editors.
        if (sessionMode() == SessionMode.EXECUTION && frozen.get("execution") instanceof ObjectNode policy) {
            policy.remove("modelRoles");
            policy.put("nativeExecution", true);
        }
        if (RuntimePolicy.gatewayRoles(frozen)) freezeMembers(p, frozen);
        Accounts.Actor a = null;
        var icons = new ArrayList<JsonNode>();
        if (frozen.path("presentation").has("icon")) icons.add(frozen.at("/presentation/icon"));
        for (var member : frozen.at("/presentation/members"))
            if (member.has("icon")) icons.add(member.path("icon"));
        for (var icon : icons) {
            if (icon.path("kind").asText().equals("upload") && a == null) a = actor(p);
            AgentIconsApi.validate(resources, a, icon);
        }
        int memberIndex = 0;
        for (var member : frozen.path("members")) {
            int number = ++memberIndex;
            var bindings = member.path("customToolBindings").isEmpty() ? null : customTools(p, member);
            if (member.path("key").equals(frozen.path("entryMemberKey"))
                    && !frozen.at("/completionPolicy/receipts").isEmpty()) {
                var tools = new HashSet<String>();
                if (bindings != null) bindings.forEach(tool -> tools.add(tool.path("name").asText()));
                for (var pin : member.path("mcpBindings")) {
                    var mcp = resource(p, "agent-resource", pin);
                    if (!"mcp".equals(mcp.path("type").asText())) throw fail(422, "MCP_RESOURCE_TYPE_MISMATCH");
                    mcp.at("/manifest/allowedTools").forEach(name -> tools.add(name.asText()));
                }
                for (var receipt : frozen.at("/completionPolicy/receipts"))
                    if (!tools.contains(receipt.path("tool").asText())) throw fail(422, "INVALID_COMPLETION_POLICY");
            }
            for (var pin : member.path("skills")) {
                var skill = resource(p, "agent-resource", pin);
                if (!"skill".equals(skill.path("type").textValue()))
                    throw fail(422, "SKILL_EXECUTION_MODE_NOT_AUTHORIZED");
                if (SkillScripts.fixedEntry(skill.path("manifest"))) {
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
            // Gateway applications bind the execution models in one resource snapshot above.
            if (RuntimePolicy.gatewayRoles(frozen)) continue;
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
                                DefinitionPolicy.validatePiWindow(frozen, deployment.path("config"));
                                ModelParameters.validateFrozenMember(member, deployment, number);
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

    /** Resolve the personal default once, and only for members without an execution model. */
    private void freezeMembers(WorkspacePrincipal p, ObjectNode definition) throws Exception {
        RuntimePolicy.validate(definition);
        boolean useDefault = false;
        for (var member : definition.path("members")) useDefault |= !member.hasNonNull("model");
        String fallback = useDefault ? new UserModelDefaults(resources.db).get(p) : null;
        if (useDefault && fallback == null) throw fail(422, "MODEL_DEFAULT_UNAVAILABLE");
        var owner = actor(p);
        var deployments = new LinkedHashSet<ResourceKey>();
        for (var member : definition.path("members"))
            deployments.add(new ResourceKey("deployment", member.at("/model/id").asText(fallback)));

        var loaded = resources.db.read(c -> {
            var models = resources.currentOwned(c, owner, deployments);
            var dependencies = new LinkedHashSet<ResourceKey>();
            for (var model : models.values()) {
                dependencies.add(new ResourceKey("provider", model.path("providerId").asText()));
                dependencies.add(new ResourceKey("credential", model.path("credentialId").asText()));
            }
            models.putAll(resources.currentOwned(c, owner, dependencies));
            return models;
        });
        // Read in batches but validate every binding in its original order.
        int index = 0;
        for (var member : definition.path("members")) {
            index++;
            String id = member.at("/model/id").asText(fallback);
            var model = currentModel(definition, id, loaded);
            var deployment = loaded.get(new ResourceKey("deployment", id));
            if (!member.hasNonNull("model")) {
                ModelParameters.validateInputLimit(member, deployment.path("config"), index);
                var ui = definition.at("/presentation/members").path(member.path("key").asText());
                var overrides = ui.path("parameterSettings");
                if (overrides.isMissingNode() && !member.path("parameters").isEmpty()) {
                    overrides = ModelParameters.customSettings(member.path("parameters"));
                    if (ui instanceof ObjectNode metadata) metadata.set("parameterSettings", overrides);
                }
                if (!overrides.isMissingNode()) resources.validate("parameter-settings", overrides);
                if (overrides.has("system")) throw fail(400, "MEMBER_SYSTEM_PROMPT_ONLY");
                ((ObjectNode) member).set("parameters", ModelParameters.forMember(deployment, overrides, index));
            } else {
                if (!member.at("/model/revision").equals(model.path("revision")))
                    throw fail(409, "MODEL_DEPLOYMENT_REVISION_CHANGED");
                ModelParameters.validateFrozenMember(member, deployment, index);
            }
            ((ObjectNode) member).set("model", model);
        }
    }

    private static JsonNode modelResource(Map<ResourceKey, JsonNode> loaded, String kind, String id) {
        var row = loaded.get(new ResourceKey(kind, id));
        if (row == null) throw fail(404, "RESOURCE_NOT_FOUND");
        return row;
    }

    private ObjectNode currentModel(JsonNode definition, String id, Map<ResourceKey, JsonNode> loaded) {
        var deployment = modelResource(loaded, "deployment", id);
        if (!deployment.path("enabled").asBoolean(true)) throw fail(422, "MODEL_DEPLOYMENT_UNAVAILABLE");
        var provider = modelResource(loaded, "provider", deployment.path("providerId").asText());
        var credential = modelResource(loaded, "credential", deployment.path("credentialId").asText());
        available(provider, credential);
        if (!credential.path("providerId").equals(provider.path("id")))
            throw fail(403, "CREDENTIAL_PROVIDER_MISMATCH");
        var route = AgentModelEndpoint.resolve(resources, provider, deployment.path("config"));
        RuntimePolicy.validateProtocol(definition, route.protocol(), sessionMode());
        DefinitionPolicy.validatePiWindow(definition, deployment.path("config"));
        var model = pin(deployment);
        var dependencies = model.putObject("dependencies");
        dependencies.set("provider", pin(provider));
        dependencies.set("credential", pin(credential));
        return model;
    }

    private static ObjectNode pin(JsonNode resource) {
        return ConfigurationStore.JSON.createObjectNode().put("id", resource.path("id").asText())
                .put("revision", resource.path("revision").asText());
    }

    /** A cached definition does not guarantee that its platform connections still exist.
     * Check only scoped resource identities here. The credential broker still checks the
     * pinned revisions and current permissions when it issues a credential. */
    public void requireModelConnections(WorkspacePrincipal owner, JsonNode definition) throws Exception {
        var keys = new LinkedHashSet<ResourceKey>();
        for (var member : definition.path("members")) collectConnection(keys, member.path("model"));
        if (keys.isEmpty()) return;
        var args = new ArrayList<Object>(List.of(owner.tenantId(), owner.workspaceId(), owner.userId()));
        for (var key : keys) Collections.addAll(args, key.kind(), key.id());
        var sql = "SELECT COUNT(*) AS found FROM studio_res_item_view"
                + " WHERE tenant_id=? AND space_id=? AND owner_id=? AND deleted=FALSE"
                + " AND (kind,id) IN (" + String.join(",", Collections.nCopies(keys.size(), "(?,?)")) + ")";
        if (resources.db.read(c -> number(one(c, sql, args.toArray()), "found")) != keys.size())
            throw fail(422, "MODEL_DEPLOYMENT_UNAVAILABLE");
    }

    private static void collectConnection(Set<ResourceKey> keys, JsonNode model) {
        // Legacy environment models are not entries in the platform resource directory.
        if (!model.has("dependencies")) return;
        keys.add(new ResourceKey("deployment", model.path("id").asText()));
        for (var kind : List.of("provider", "credential"))
            keys.add(new ResourceKey(kind, model.path("dependencies").path(kind).path("id").asText()));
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
                    var provider = currentProvider;
                    var credential = currentCredential;
                    if (dependencies.isObject()) {
                        if (!dependencies.at("/provider/id").asText().equals(providerId)
                                || !dependencies.at("/credential/id").asText().equals(credentialId))
                            throw fail(403, "MODEL_DEPENDENCY_MISMATCH");
                        // The scoped availability reads already loaded any unchanged immutable pins.
                        long providerRevision = Long.parseLong(dependencies.at("/provider/revision").asText());
                        if (providerRevision != currentProvider.get("revision").longValue())
                            provider = resources.get(c, a, "provider", providerId, providerRevision, false);
                        long credentialRevision = Long.parseLong(dependencies.at("/credential/revision").asText());
                        if (credentialRevision != currentCredential.get("revision").longValue())
                            credential = resources.get(c, a, "credential", credentialId, credentialRevision, false);
                    }
                    return resolveModel(p, deployment, provider, credential);
                });
    }

    private ObjectNode resolveModel(WorkspacePrincipal p, JsonNode deployment, JsonNode provider, JsonNode credential) {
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
        if (config.has("contextWindow")) out.set("contextWindow", config.get("contextWindow"));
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
    }

    /** A single authorized directory read supplies both the immutable references and the compiler input.
     * No credential value, JDBC connection or resource catalogue is retained by the request. */
    public static final class BuilderModel {
        private final WorkspacePrincipal owner;
        private final ObjectNode reference;
        private final ObjectNode resolved;

        private BuilderModel(WorkspacePrincipal owner, ObjectNode reference, ObjectNode resolved) {
            this.owner = owner;
            this.reference = reference;
            this.resolved = resolved;
        }

        public boolean usesResponses() {
            return "openai-responses".equals(resolved.path("protocol").asText());
        }

        public ObjectNode reference(WorkspacePrincipal principal) {
            if (!owner.equals(principal)) throw fail(403, "MODEL_PIN_SCOPE_MISMATCH");
            return reference.deepCopy();
        }

        public ObjectNode resolve(WorkspacePrincipal principal, JsonNode pin) {
            if (!owner.equals(principal) || !reference.equals(pin)) throw fail(403, "MODEL_PIN_SCOPE_MISMATCH");
            return resolved.deepCopy();
        }
    }

    public BuilderModel builderModel(Accounts.Actor actor, String deploymentId) throws Exception {
        var directory = resources.privateLists(WorkspaceScope.member(actor), "provider", "credential", "deployment");
        var deployment = selected(directory, "deployment", deploymentId);
        var provider = selected(directory, "provider", deployment.path("providerId").asText());
        var credential = selected(directory, "credential", deployment.path("credentialId").asText());
        if (!deployment.path("enabled").asBoolean(true) || !provider.path("enabled").asBoolean(true)
                || !credential.path("enabled").asBoolean() || credential.path("revoked").asBoolean()
                || !provider.path("id").equals(credential.path("providerId"))
                || !AgentModelEndpoint.supportsChat(provider, deployment.path("config")))
            throw fail(409, "BUILDER_MODEL_UNAVAILABLE");
        var reference = pin(deployment);
        var dependencies = reference.putObject("dependencies");
        dependencies.set("provider", pin(provider));
        dependencies.set("credential", pin(credential));
        var owner = actor.principal();
        return new BuilderModel(owner, reference, resolveModel(owner, deployment, provider, credential));
    }

    private static JsonNode selected(Map<String, List<JsonNode>> directory, String kind, String id) {
        for (var item : directory.get(kind)) if (item.path("id").asText().equals(id)) return item;
        throw fail(409, "BUILDER_MODEL_UNAVAILABLE");
    }

    /** Runtime credential broker. Only accepts the server-issued model fingerprint. */
    public String credentialByFingerprint(String fingerprint) throws Exception {
        return ModelCredentialLookup.resolve(resources, fingerprint);
    }

    public String credential(JsonNode pin) throws Exception {
        var source = pin.path("source");
        var p =
                new WorkspacePrincipal(
                        source.path("tenantId").asText(),
                        source.path("workspaceId").asText(),
                        source.path("userId").asText());
        return resources.db.read(c -> resolveCredential(c, actor(c, p), pin, true));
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
        var versions = resources.modelVersions(c, a, source, issuing);
        var deployment = modelResource(versions.fixed(), "deployment", source.path("deploymentId").asText());
        String providerId = source.path("providerId").asText();
        String credentialId = source.path("credentialId").asText();
        if (!deployment.path("credentialId").asText().equals(credentialId)
                || !deployment.path("providerId").asText().equals(providerId))
            throw fail(403, "MODEL_PIN_SCOPE_MISMATCH");
        if (issuing) {
            available(modelResource(versions.current(), "provider", providerId),
                    modelResource(versions.current(), "credential", credentialId));
        }
        var credential = modelResource(versions.fixed(), "credential", credentialId);
        var provider = modelResource(versions.fixed(), "provider", providerId);
        if (issuing) available(provider, credential);
        var config = deployment.path("config");
        var route = AgentModelEndpoint.resolve(resources, provider, config);
        if (!route.matches(pin) || !config.path("model").equals(pin.path("modelName")))
            throw fail(403, "MODEL_PIN_SCOPE_MISMATCH");
        return resources.modelSecret(a, credential, providerId);
    }

    private static void available(JsonNode provider, JsonNode credential) {
        if (provider.has("enabled") && !provider.path("enabled").asBoolean()
                || !credential.path("enabled").asBoolean()
                || credential.path("revoked").asBoolean())
            throw fail(403, "MODEL_CREDENTIAL_UNAVAILABLE");
    }
}
