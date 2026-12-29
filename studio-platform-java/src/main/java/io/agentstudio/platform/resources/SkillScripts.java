package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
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
    private final Map<String, JsonNode> programs = new LinkedHashMap<>();
    private final String maxMode;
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
        fields(configuration, "policies", "approvals", "pythonGrants", "draftGrants", "defaultSandboxPolicyId",
                "languagePolicies", "maxScriptMode");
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
        maxMode = configuration.path("maxScriptMode").asText("auto");
        if (!List.of("disabled","confirm","auto","full").contains(maxMode) ||
                configuration.has("maxScriptMode") && !configuration.get("maxScriptMode").isTextual())
            throw fail(400, "INVALID_SANDBOX_CONFIGURATION");
        if (configuration.has("languagePolicies")) {
            var ids = configuration.get("languagePolicies");
            if (!ids.isObject()) throw fail(400, "INVALID_SANDBOX_CONFIGURATION");
            fields(ids, "python", "node", "java", "shell");
            for (var name : List.of("python","node","java","shell")) {
                if (!ids.has(name)) continue;
                var approved = policies.get(ids.get(name).textValue());
                if (approved == null || approved.at("/network/maxRequests").asInt(-1) != 0
                        || programs.containsValue(approved)) throw fail(400, "INVALID_SANDBOX_POLICY");
                programs.put(name, approved);
            }
        }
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
        return materialize(owner, defaultSandbox);
    }

    String limit(String mode) {
        var order = List.of("disabled", "confirm", "auto", "full");
        return order.indexOf(mode) > order.indexOf(maxMode) ? maxMode : mode;
    }

    JsonNode program(WorkspacePrincipal owner, String language) {
        return materialize(owner, programs.get(language));
    }

    private JsonNode materialize(WorkspacePrincipal owner, JsonNode defaultSandbox) {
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

    public List<JsonNode> policies(WorkspacePrincipal owner) {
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

    /** Archives created via the fixed-entry approval API retain their existing restrictions. */
    public static boolean fixedEntry(JsonNode manifest) {
        return manifest.has("packageHash") && !manifest.has("workspaceArchiveHash")
                && (!manifest.has("executionMode") && !manifest.has("scriptsDeclared")
                    || "sandbox".equals(manifest.path("executionMode").textValue())
                        && manifest.path("scriptsDeclared").booleanValue());
    }

    public boolean bindable(WorkspacePrincipal owner, JsonNode skill) throws Exception {
        var manifest = skill.path("manifest");
        var policy = approved(owner, manifest, manifest.path("packageHash").asText());
        return policy != null && digest(policy).equals(manifest.path("policyDigest").textValue())
                && "skill".equals(skill.path("type").textValue())
                && fixedEntry(manifest)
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

    // Only the environment already authorized by deployment or a fixed package approval
    // can be used. Neither a draft grant nor a generated Python grant is a publication grant.
    void freezeEnvironment(WorkspacePrincipal owner, ObjectNode manifest) throws Exception {
        if (manifest.path("files").size() <= 1) return;
        var shared = sandbox(owner);
        if (shared != null) {
            manifest.put("sandboxPolicyId", shared.path("id").asText());
            manifest.put("sandboxPolicyDigest", digest(shared));
            return;
        }
        String hash = SkillPackagesApi.packageHash(manifest.path("files"));
        var approvedPaths = JSON.createObjectNode();
        for (var approval : approvals.stream().sorted(Comparator.comparing(Approval::policyId)).toList()) {
            var policy = policies.get(approval.policyId());
            if (matches(owner, policy) && approval.userId().equals(owner.userId())
                    && approval.packageHash().equals(hash) && !approvedPaths.has(approval.entrypoint()))
                approvedPaths.putObject(approval.entrypoint()).put("id", approval.policyId())
                        .put("digest", digest(policy));
        }
        if (!approvedPaths.isEmpty()) manifest.set("approvedPaths", approvedPaths);
    }

    public static boolean readable(JsonNode manifest) {
        if (manifest.has("packageHash") || manifest.path("scriptsDeclared").asBoolean()) return false;
        return !manifest.has("executionMode")
                || "instruction_only".equals(manifest.path("executionMode").textValue());
    }

    private JsonNode environment(WorkspacePrincipal owner, JsonNode manifest, String path) throws Exception {
        var shared = sharedPolicy(owner, manifest.path("sandboxPolicyId").asText());
        if (shared != null && digest(shared).equals(manifest.path("sandboxPolicyDigest").textValue()))
            return shared;
        var fixed = manifest.path("approvedPaths").path(path);
        if (!fixed.isObject()) return null;
        String id = fixed.path("id").asText();
        var policy = policies.get(id);
        String hash = SkillPackagesApi.packageHash(manifest.path("files"));
        return matches(owner, policy) && digest(policy).equals(fixed.path("digest").textValue())
                && approvals.contains(new Approval(id, owner.userId(), hash, path)) ? policy : null;
    }

    private static boolean selectable(JsonNode skill) {
        var m = skill.path("manifest");
        return "skill".equals(skill.path("type").textValue()) && readable(m)
                && !m.has("executionMode") && m.has("workspaceArchiveHash")
                && (m.has("sandboxPolicyDigest") || m.has("approvedPaths"));
    }

    JsonNode selectedPolicy(WorkspacePrincipal owner, JsonNode skill, JsonNode args) throws Exception {
        if (!selectable(skill)) throw fail(403, "SKILL_SCRIPT_NOT_APPROVED");
        fields(args, "path", "input");
        String path = required(args, "path", 240);
        SkillPackagesApi.path(path);
        if (!path.equals(args.path("path").textValue()) || !path.endsWith(".py")
                || !args.path("input").isObject()) throw fail(400, "INVALID_SKILL_EXECUTION");
        var manifest = skill.path("manifest");
        var body = (ObjectNode) skill.deepCopy();
        Resources.strip(body);
        if (!Passwords.digest(json(body)).equals(skill.path("contentHash").textValue()))
            throw fail(409, "SKILL_RESOURCE_HASH_MISMATCH");
        for (var file : manifest.path("files")) {
            if (!path.equals(file.path("path").textValue())) continue;
            var policy = environment(owner, manifest, path);
            if (policy != null) return policy;
        }
        throw fail(403, "SKILL_SCRIPT_NOT_APPROVED");
    }

    /** A binding grants a request path only. The model has to explicitly select a file on each call. */
    public static ObjectNode tool(SkillScripts scripts, WorkspacePrincipal owner, JsonNode skill,
            JsonNode definition, JsonNode member) throws Exception {
        if (!definition.at("/sandbox/skills").asBoolean(true)) return null;
        String key = member.path("key").asText();
        var manifest = skill.path("manifest");
        if (fixedEntry(manifest))
            return require(scripts, definition, member).binding(owner, skill, key);
        if (scripts == null || !selectable(skill)) return null;
        if (definition.path("members").size() < 2
                ? !RuntimePolicy.singleExecution(definition, scripts.mode)
                : scripts.mode != SessionMode.EXECUTION || !RuntimePolicy.agentScope(definition)
                        || !key.equals(definition.path("entryMemberKey").asText())) return null;
        require(scripts, definition, member);
        boolean available = scripts.environment(owner, manifest, "") != null;
        var paths = manifest.path("approvedPaths").fieldNames();
        while (!available && paths.hasNext())
            available = scripts.environment(owner, manifest, paths.next()) != null;
        if (!available) return null;
        String id = skill.path("versionId").asText();
        return JSON.createObjectNode().put("memberKey", key)
                .put("name", "studio_skill_" + ConfigurationStore.hash(id).substring(0, 24))
                .put("resourceVersionId", id).put("packageHash", SkillPackagesApi.packageHash(manifest.path("files")))
                .put("selectPath", true)
                .put("description", "先阅读 skills/" + manifest.path("name").asText()
                        + "/SKILL.md 和文件清单。仅按需在禁网沙箱运行包内 Python 文件，传入相对路径 path 与对象 input。"
                        + manifest.path("description").asText());
    }

    /** Compatibility for an immutable, previously approved single-entry package. */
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
