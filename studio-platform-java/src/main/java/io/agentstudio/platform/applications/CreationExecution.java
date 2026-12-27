package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.validation.RuntimePolicy;

import java.util.*;

/** Both creation entry points project into the same editable definition and versioned members. */
final class CreationExecution {
    static final List<String> MEMBER_BINDINGS = List.of("skillVersionIds", "mcpConnectionIds");
    private static final ContractValidator DRAFT =
            new ContractValidator("agent-builder.v1.schema.json", "execution");
    private static final ContractValidator POLICY =
            new ContractValidator("agent-definition.v1.schema.json", "execution");
    private static final Map<String, String> RESOURCES =
            Map.of(
                    "skill",
                    "skillVersionIds",
                    "mcp",
                    "mcpConnectionIds",
                    "memory",
                    "memoryResourceIds");

    private CreationExecution() {}

    static ObjectNode defaults() {
        var value =
                JSON.createObjectNode()
                        .put("mode", "react")
                        .put("collaboration", "single")
                        .put("leader", "")
                        .put("maxIterations", "")
                        .put("timeoutSeconds", "")
                        .put("maxTokens", "")
                        .put("replan", true)
                        .put("showProgress", true)
                        .put("steps", 20)
                        .put("replans", 3)
                        .put("discussion", true)
                        .put("review", true)
                        .put("shareProgress", true)
                        .put("reassign", true)
                        .put("parallelism", 4)
                        .put("rounds", 3);
        value.putArray("members");
        return value;
    }

    static ObjectNode complete(JsonNode input) {
        if (!DRAFT.valid(input)) throw fail(400, "INVALID_EXECUTION_SETTINGS");
        // The prompt adapter replaces member deployment IDs with aliases on its own copy.
        ObjectNode value = defaults().setAll((ObjectNode) input.deepCopy());
        value.remove("modelRoles");
        return value;
    }

    // Older editors and partial proposals may omit per-member bindings. Only the same stable
    // member can keep them. An explicit empty list always unbinds the resources.
    static void retainMemberBindings(JsonNode edited, JsonNode previous) {
        if (edited.path("members").isEmpty() || previous.path("members").isEmpty()) return;
        var byId = new HashMap<String, JsonNode>();
        for (var prior : previous.path("members")) byId.put(prior.path("id").asText(), prior);
        for (var member : edited.path("members")) {
            var prior = byId.get(member.path("id").asText());
            if (prior == null) continue;
            for (String field : MEMBER_BINDINGS) {
                if (!member.has(field) && prior.has(field))
                    ((ObjectNode) member).set(field, prior.get(field).deepCopy());
            }
        }
    }

    /** Existing builder drafts use top-level resource arrays. Never merge conflicting grants. */
    static void normalizeBuilder(ObjectNode draft) {
        var value = draft.has("execution") ? complete(draft.get("execution")) : defaults();
        validateCollaboration(value);
        var resources = value.remove("resources");
        if (resources != null) {
            RESOURCES.forEach(
                    (type, field) -> {
                        if (resources.has(type)) {
                            if (!draft.path(field).isEmpty()
                                    && !draft.get(field).equals(resources.get(type)))
                                throw fail(400, "CONFLICTING_RESOURCE_BINDINGS");
                            draft.set(field, resources.get(type));
                        }
                    });
        }
        draft.set("execution", value);
    }

    // Drafts can be synced while a user is still entering member names and responsibilities.
    private static Set<String> validateCollaboration(ObjectNode value) {
        String collaboration = value.path("collaboration").asText();
        if (collaboration.equals("single") && !value.path("members").isEmpty())
            throw fail(400, "STRATEGY_MEMBERS_MISMATCH");
        if (!collaboration.equals("teams") && !value.path("leader").asText().isEmpty())
            throw fail(400, "INVALID_TEAM_LEADER");
        // A draft can have blank names, but a binding must always have a unique owner.
        Set<String> ids = new HashSet<>();
        for (var member : value.path("members"))
            if (!ids.add(member.get("id").asText())) throw fail(400, "INVALID_MEMBER_KEY");
        return ids;
    }

    static void validateTeam(ObjectNode value) {
        var ids = validateCollaboration(value);
        var members = value.path("members");
        String leader = value.path("leader").asText();
        if (value.path("collaboration").asText().equals("teams") && members.isEmpty())
            throw fail(400, "STRATEGY_MEMBERS_MISMATCH");
        Set<String> names = new HashSet<>();
        for (var member : members) {
            if (!names.add(required(member, "name", 80))) throw fail(400, "DUPLICATE_MEMBER_NAME");
        }
        if (!leader.isEmpty() && !ids.contains(leader)) throw fail(400, "INVALID_TEAM_LEADER");
    }

    static void attach(ObjectNode definition, ObjectNode main, JsonNode input) {
        attach(definition, main, input, false);
    }

    static void attach(ObjectNode definition, ObjectNode main, JsonNode input, boolean gateway) {
        var value = complete(input);
        validateTeam(value);
        var resources = value.remove("resources");
        if (resources != null)
            RESOURCES.forEach(
                    (type, field) -> {
                        if (resources.has(type)) main.set(field, resources.get(type));
                    });
        var team = value.remove("members");
        definition.set("execution", value);
        if (team.isEmpty()) return;
        var all = definition.withArray("members");
        String leader = value.get("leader").asText();
        ObjectNode entry = main;
        for (var spec : team) {
            String id = spec.get("id").asText();
            String role = spec.get("role").asText().strip();
            // The roster exposes the short role entered here, never a member's private system prompt.
            if (role.length() > 80) role = role.substring(0, Character.isHighSurrogate(role.charAt(79)) ? 79 : 80);
            var member =
                    JSON.createObjectNode()
                            .put("key", "member_" + id)
                            .put("name", required(spec, "name", 80))
                            .put("role", gateway && !role.isEmpty() ? role : "worker")
                            .put("systemPrompt", spec.get("role").asText());
            if (!spec.get("deploymentId").asText().isEmpty())
                member.set("deploymentId", spec.get("deploymentId"));
            else if (gateway || RuntimePolicy.gatewayRoles(definition))
                member.putNull("deploymentId"); // resolved from the owner's preference on save
            else member.set("deploymentId", main.get("deploymentId"));
            for (String field : MEMBER_BINDINGS)
                member.set(field, spec.has(field) ? spec.get(field) : JSON.createArrayNode());
            if (id.equals(leader)) {
                main.put("role", "worker");
                entry = member.put("role", "coordinator");
                all.insert(0, member);
            } else all.add(member);
        }
        var targets = entry.putArray("allowTargets");
        for (var member : all) if (member != entry) targets.add(member.get("key"));
    }

    // Builder reconstructs the creation template on each save. Only new members can take
    // template defaults. Existing targets require the same owner, policy and prior grant.
    static void retainDelegations(JsonNode definition, JsonNode previous) {
        var entry = definition.at("/members/0");
        var proposed = entry.path("allowTargets");
        if (proposed.isEmpty()) return;
        var prior = previous.at("/members/0");
        if (prior.isMissingNode()) throw fail(409, "REVISION_CONFLICT");
        var existing = new HashSet<String>();
        for (var member : previous.path("members")) existing.add(member.path("key").asText());
        var granted = new HashSet<String>();
        if (entry.get("key").equals(prior.get("key"))
                && definition.at("/execution/collaboration")
                        .equals(previous.at("/execution/collaboration"))) {
            for (var target : prior.path("allowTargets")) granted.add(target.asText());
        }
        var targets = ((ObjectNode) entry).putArray("allowTargets");
        for (var target : proposed)
            if (!existing.contains(target.asText()) || granted.contains(target.asText()))
                targets.add(target);
    }

    // Copy deployment choices into editable documents, never provider/credential revision pins.
    static ObjectNode editablePolicy(JsonNode policy) {
        ObjectNode copy = policy.deepCopy();
        copy.remove(List.of("modelRoles", "nativeExecution"));
        return copy;
    }

    static void applySavedModels(JsonNode frozen, JsonNode legacy, JsonNode draft) {
        if (!RuntimePolicy.gatewayRoles(frozen)) return;
        var policy = editablePolicy(frozen.get("execution"));
        ((ObjectNode) legacy).set("execution", policy);
        ((ObjectNode) draft.path("execution")).remove("modelRoles");
        var ids = new HashMap<String, String>();
        for (var member : frozen.path("members"))
            ids.put(member.get("key").asText(), member.at("/model/id").asText());
        for (var member : legacy.path("members"))
            ((ObjectNode) member).put("deploymentId", ids.get(member.get("key").asText()));
        ((ObjectNode) draft).put("deploymentId", ids.get("main"));
        for (var member : draft.at("/execution/members"))
            ((ObjectNode) member).put("deploymentId", ids.get("member_" + member.get("id").asText()));
    }

    static void project(ObjectNode output, JsonNode legacy) {
        var policy = legacy.get("execution");
        if (!POLICY.valid(policy)) throw fail(400, "INVALID_EXECUTION_SETTINGS");
        var collaboration = policy.get("collaboration").asText();
        boolean single = legacy.get("kind").asText().equals("single");
        if (single != collaboration.equals("single")
                || (collaboration.equals("teams")
                        && !legacy.get("templateKey").asText().equals("supervisor")))
            throw fail(400, "INVALID_TEAM_MODE");
        int turns = policy.get("maxIterations").asInt(8);
        int seconds = policy.get("timeoutSeconds").asInt(120);
        var entry = legacy.at("/members/0");
        var leader = policy.get("leader").asText();
        if (!leader.isEmpty() && !entry.get("key").asText().equals("member_" + leader))
            throw fail(400, "INVALID_TEAM_LEADER");
        var prior = entry.path("executionPolicy");
        if (!prior.isMissingNode()
                && (prior.path("maxTurns").asInt() != turns
                        || prior.path("timeoutSeconds").asInt() != seconds))
            throw fail(400, "STRATEGY_LIMITS_MISMATCH");
        output.set("execution", policy);
        var limits =
                output.putObject("limits")
                        .put("maxIterations", turns)
                        .put("timeoutMs", seconds * 1000);
        if (policy.get("maxTokens").isNumber()) limits.set("maxTokens", policy.get("maxTokens"));
    }
}
