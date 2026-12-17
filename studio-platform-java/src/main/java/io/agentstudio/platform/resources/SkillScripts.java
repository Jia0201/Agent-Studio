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
import io.agentstudio.platform.validation.RuntimePolicy;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** A shared, offline environment confers no access to other users' resources or sessions. */
public final class SkillScripts {
    public static final String FILE = "studio/skill-scripts.json";
    private record Approval(String policyId, String userId, String packageHash, String entrypoint) {}
    private record DraftGrant(String policyId, WorkspacePrincipal owner) {}

    private final Map<String, JsonNode> policies = new LinkedHashMap<>();
    private final Set<Approval> approvals = new HashSet<>();
    private final Set<DraftGrant> draftGrants = new HashSet<>();
    private final Map<WorkspacePrincipal, JsonNode> pythonPolicies = new HashMap<>();
    private final JsonNode defaultSandbox;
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
        fields(configuration, "policies", "approvals", "pythonGrants", "draftGrants", "defaultSandboxPolicyId");
        if (!configuration.path("policies").isArray()
                || (configuration.has("approvals") && !configuration.get("approvals").isArray()))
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
        // Only a deployment-selected offline image may be shared. Never guess based on
        // policy order, or silently broaden an existing deployment's private policies.
        defaultSandbox = policies.get(configuration.path("defaultSandboxPolicyId").textValue());
        if (configuration.has("defaultSandboxPolicyId") && (defaultSandbox == null
                || defaultSandbox.at("/network/maxRequests").asInt() != 0))
            throw fail(400, "INVALID_SANDBOX_POLICY");
        // Old grants still apply to explicitly restricted, non-default environments.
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

    private static boolean matches(WorkspacePrincipal owner, JsonNode policy) {
        return policy != null && owner.tenantId().equals(policy.path("tenantId").textValue())
                && owner.workspaceId().equals(policy.path("workspaceId").textValue());
    }

    /** Materialize only the environment, never grants, credentials or package data.
     * Preserve existing ids and digests in the original workspace. */
    private JsonNode sandbox(WorkspacePrincipal owner) {
        if (defaultSandbox == null || matches(owner, defaultSandbox)) return defaultSandbox;
        String key = "studio/offline/v1/" + defaultSandbox.path("id").asText() + "/"
                + owner.tenantId() + "/" + owner.workspaceId();
        String id = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
        if (policies.containsKey(id)) throw fail(409, "INVALID_SANDBOX_POLICY");
        return ((ObjectNode) defaultSandbox.deepCopy()).put("id", id).put("name", "默认沙箱")
                .put("tenantId", owner.tenantId()).put("workspaceId", owner.workspaceId());
    }

    private JsonNode sharedPolicy(WorkspacePrincipal owner, String policyId) {
        var policy = sandbox(owner);
        return policy != null && policy.path("id").asText().equals(policyId) ? policy : null;
    }

    List<JsonNode> policies(WorkspacePrincipal owner) {
        var result = new ArrayList<JsonNode>();
        var shared = sandbox(owner);
        if (shared != null) result.add(shared);
        for (var policy : policies.values())
            if (policy != shared && matches(owner, policy)) result.add(policy);
        return List.copyOf(result);
    }

    JsonNode pythonPolicy(WorkspacePrincipal owner) {
        var explicit = pythonPolicies.get(owner);
        return explicit != null ? explicit : sandbox(owner);
    }

    boolean draftAllowed(WorkspacePrincipal owner, String policyId) {
        return sharedPolicy(owner, policyId) != null || draftGrants.contains(new DraftGrant(policyId, owner));
    }

    JsonNode draftPolicy(WorkspacePrincipal owner, String policyId) {
        var shared = sharedPolicy(owner, policyId);
        if (shared != null) return shared;
        if (!draftGrants.contains(new DraftGrant(policyId, owner)))
            throw fail(403, "SKILL_DRAFT_EXECUTION_NOT_AUTHORIZED");
        return policies.get(policyId);
    }

    public static SkillScripts require(SkillScripts scripts, JsonNode definition) {
        if (scripts == null) throw fail(422, "SKILL_EXECUTION_MODE_NOT_AUTHORIZED");
        if (!RuntimePolicy.singleExecution(definition, scripts.mode))
            throw fail(422, "SKILL_SCRIPT_SINGLE_AGENT_REQUIRED");
        return scripts;
    }

    /** Team tools live only on the entry agent. Other members never receive a sandbox grant. */
    public static SkillScripts require(SkillScripts scripts, JsonNode definition, JsonNode member) {
        if (scripts == null || definition.path("members").size() < 2)
            return require(scripts, definition);
        String entry = definition.path("entryMemberKey").asText("");
        if (scripts.mode != SessionMode.EXECUTION || !RuntimePolicy.agentScope(definition)
                || entry.isEmpty() || !entry.equals(member.path("key").textValue()))
            throw fail(422, "SKILL_SCRIPT_SINGLE_AGENT_REQUIRED");
        int matches = 0;
        for (var item : definition.path("members"))
            if (entry.equals(item.path("key").textValue())) matches++;
        if (matches != 1) throw fail(422, "SKILL_SCRIPT_SINGLE_AGENT_REQUIRED");
        return scripts;
    }

    private JsonNode approved(WorkspacePrincipal owner, JsonNode source, String hash) {
        String id = source.path("policyVersionId").asText();
        String entry = source.path("entrypoint").asText("");
        if (hash == null || !hash.matches("[a-f0-9]{64}") || !entry.endsWith(".py"))
            return null;
        SkillPackagesApi.path(entry);
        var shared = sharedPolicy(owner, id);
        if (shared != null) return shared;
        var policy = policies.get(id);
        return matches(owner, policy) && approvals.contains(new Approval(id, owner.userId(), hash, entry))
                ? policy : null;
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
        return approvedPolicy(owner, skill.path("manifest"), skill.at("/manifest/packageHash").asText());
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
