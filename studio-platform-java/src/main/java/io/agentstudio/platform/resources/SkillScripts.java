package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.validation.RequestFields;

import java.util.*;

/** Fixed package approvals, isolated draft runs and generated Python have separate grants. */
public final class SkillScripts {
    public static final String FILE = "studio/skill-scripts.json";
    private record Approval(String policyId, String userId, String packageHash, String entrypoint) {}
    private record DraftGrant(String policyId, WorkspacePrincipal owner) {}

    private final Map<String, JsonNode> policies = new LinkedHashMap<>();
    private final Set<Approval> approvals = new HashSet<>();
    private final Set<DraftGrant> draftGrants = new HashSet<>();
    private final Map<WorkspacePrincipal, JsonNode> pythonPolicies = new HashMap<>();
    private final boolean local;
    final SessionMode mode;

    public static SkillScripts configured(PlatformConfiguration config) {
        if (!config.enabled("STUDIO_SKILL_SANDBOX_ENABLED")) return null;
        if (!config.origins().scopedSessions())
            throw new IllegalArgumentException("Skill scripts require a scoped gateway");
        boolean local = config.enabled("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER");
        if (local && (!Set.of("development", "test").contains(config.required("STUDIO_ENV"))
                || !Set.of("127.0.0.1", "localhost").contains(config.bindAddress())
                || !Set.of("127.0.0.1", "localhost").contains(config.origins().skillSandbox().getHost())))
            throw new IllegalArgumentException("Local script nodes require a loopback test deployment");
        try {
            return new SkillScripts(config.document("STUDIO_SKILL_SANDBOX_POLICY_FILE"), local,
                    config.origins().sessionMode());
        } catch (Exception invalid) {
            throw new IllegalArgumentException("Invalid STUDIO_SKILL_SANDBOX_POLICY_FILE");
        }
    }

    SkillScripts(JsonNode configuration) {
        this(configuration, false, SessionMode.EXECUTION);
    }

    boolean local() {
        return local;
    }

    SkillScripts(JsonNode configuration, boolean local, SessionMode mode) {
        if (!mode.scoped()) throw new IllegalArgumentException("Skill scripts require a scoped gateway");
        this.mode = mode;
        this.local = local;
        fields(configuration, "policies", "approvals", "pythonGrants", "draftGrants");
        if (!configuration.path("policies").isArray() || !configuration.path("approvals").isArray())
            throw fail(400, "INVALID_SANDBOX_CONFIGURATION");
        for (var policy : configuration.path("policies")) {
            SkillPackagesApi.validatePolicy(policy, local);
            for (String pointer : List.of("/tenantId", "/workspaceId", "/id", "/network/versionId")) {
                String id = policy.at(pointer).asText();
                if (!RequestFields.uuid(id).equals(id)) throw fail(400, "INVALID_SANDBOX_POLICY");
            }
            if (!"deny".equals(policy.at("/network/mode").textValue())
                    || !policy.path("image").asText().equals(policy.path("image").asText().strip())
                    || policies.putIfAbsent(policy.path("id").asText(), policy.deepCopy()) != null)
                throw fail(400, "INVALID_SANDBOX_POLICY");
        }
        // A draft grant applies only to the configured deny-network policy and its workspace.
        if (configuration.has("draftGrants") && !configuration.get("draftGrants").isArray())
            throw fail(400, "INVALID_DRAFT_GRANT");
        for (var grant : configuration.path("draftGrants")) {
            fields(grant, "policyVersionId", "userId");
            String policyId = grant.path("policyVersionId").textValue();
            var policy = policies.get(policyId);
            String user = grant.path("userId").textValue();
            if (policy == null || user == null || !RequestFields.uuid(user).equals(user))
                throw fail(400, "INVALID_DRAFT_GRANT");
            var owner = new WorkspacePrincipal(policy.get("tenantId").textValue(),
                    policy.get("workspaceId").textValue(), user);
            if (!draftGrants.add(new DraftGrant(policyId, owner)))
                throw fail(400, "INVALID_DRAFT_GRANT");
        }
        // A fixed package approval must never confer the ability to run generated code.
        if (configuration.has("pythonGrants") && !configuration.get("pythonGrants").isArray())
            throw fail(400, "INVALID_PYTHON_GRANT");
        for (var grant : configuration.path("pythonGrants")) {
            fields(grant, "policyVersionId", "userId");
            var policy = policies.get(grant.path("policyVersionId").textValue());
            String user = grant.path("userId").textValue();
            if (policy == null || user == null || !RequestFields.uuid(user).equals(user))
                throw fail(400, "INVALID_PYTHON_GRANT");
            var owner = new WorkspacePrincipal(policy.get("tenantId").textValue(),
                    policy.get("workspaceId").textValue(), user);
            if (pythonPolicies.putIfAbsent(owner, policy) != null)
                throw fail(400, "INVALID_PYTHON_GRANT");
        }
        for (var approval : configuration.path("approvals")) {
            fields(approval, "policyVersionId", "userId", "packageHash", "entrypoint");
            String policy = required(approval, "policyVersionId", 64);
            String user = required(approval, "userId", 64);
            String hash = required(approval, "packageHash", 64);
            String entry = required(approval, "entrypoint", 240);
            SkillPackagesApi.path(entry);
            if (!policies.containsKey(policy) || !RequestFields.uuid(user).equals(user)
                    || !hash.matches("[a-f0-9]{64}") || !entry.endsWith(".py")
                    || !approvals.add(new Approval(policy, user, hash, entry)))
                throw fail(400, "INVALID_SANDBOX_APPROVAL");
        }
    }

    List<JsonNode> policies() {
        return List.copyOf(policies.values());
    }

    JsonNode pythonPolicy(WorkspacePrincipal owner) {
        return pythonPolicies.get(owner);
    }

    boolean draftAllowed(WorkspacePrincipal owner, String policyId) {
        return draftGrants.contains(new DraftGrant(policyId, owner));
    }

    JsonNode draftPolicy(WorkspacePrincipal owner, String policyId) {
        if (!draftAllowed(owner, policyId))
            throw fail(403, "SKILL_DRAFT_EXECUTION_NOT_AUTHORIZED");
        return policies.get(policyId);
    }

    public static SkillScripts require(SkillScripts scripts, JsonNode definition) {
        if (scripts == null) throw fail(422, "SKILL_EXECUTION_MODE_NOT_AUTHORIZED");
        if (definition.path("members").size() != 1
                || !"single".equals(definition.at("/execution/collaboration").asText("single")))
            throw fail(422, "SKILL_SCRIPT_SINGLE_AGENT_REQUIRED");
        return scripts;
    }

    private JsonNode approved(WorkspacePrincipal owner, JsonNode source, String hash) {
        String id = source.path("policyVersionId").asText();
        var policy = policies.get(id);
        if (policy == null || !owner.tenantId().equals(policy.path("tenantId").textValue())
                || !owner.workspaceId().equals(policy.path("workspaceId").textValue())
                || !approvals.contains(
                        new Approval(id, owner.userId(), hash, source.path("entrypoint").asText())))
            return null;
        return policy;
    }

    static String digest(JsonNode policy) throws Exception {
        return Passwords.digest(json(JSON.convertValue(policy, Object.class)));
    }

    JsonNode approvedPolicy(WorkspacePrincipal owner, JsonNode source, String hash) {
        var policy = approved(owner, source, hash);
        if (policy == null) throw fail(403, "SKILL_SCRIPT_NOT_APPROVED");
        return policy;
    }

    String publication(WorkspacePrincipal owner, JsonNode source, String hash) throws Exception {
        return digest(approvedPolicy(owner, source, hash));
    }

    public boolean bindable(WorkspacePrincipal owner, JsonNode skill) throws Exception {
        var manifest = skill.path("manifest");
        var policy = approved(owner, manifest, manifest.path("packageHash").asText());
        return policy != null && digest(policy).equals(manifest.path("policyDigest").textValue())
                && "skill".equals(skill.path("type").textValue())
                && "sandbox".equals(manifest.path("executionMode").textValue())
                && manifest.path("scriptsDeclared").isBoolean()
                && manifest.path("scriptsDeclared").booleanValue()
                && manifest.path("name").asText().matches("[A-Za-z][A-Za-z0-9_-]{0,63}");
    }

    JsonNode policy(WorkspacePrincipal owner, JsonNode skill) throws Exception {
        if (!bindable(owner, skill)) throw fail(403, "SKILL_SCRIPT_NOT_APPROVED");
        var body = (ObjectNode) skill.deepCopy();
        Resources.strip(body);
        if (!Passwords.digest(json(body)).equals(skill.path("contentHash").textValue()))
            throw fail(409, "SKILL_RESOURCE_HASH_MISMATCH");
        return policies.get(skill.at("/manifest/policyVersionId").asText());
    }

    /** Only these five fields may cross into the runtime definition. */
    public ObjectNode binding(WorkspacePrincipal owner, JsonNode skill, String member) throws Exception {
        policy(owner, skill);
        var manifest = skill.path("manifest");
        String name = manifest.path("name").asText();
        String description = manifest.path("description").asText();
        return JSON.createObjectNode().put("memberKey", member).put("name", name)
                .put("resourceVersionId", skill.path("versionId").asText())
                .put("packageHash", manifest.path("packageHash").asText())
                .put("description", description.isBlank() ? name : description);
    }
}
