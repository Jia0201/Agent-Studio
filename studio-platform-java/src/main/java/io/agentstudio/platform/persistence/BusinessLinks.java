package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import java.sql.Connection;
import java.util.List;
import java.util.Set;

/** Projections share the version writer's transaction. They never determine actual execution. */
public final class BusinessLinks {
    private BusinessLinks() {}

    public static void agent(
            Connection c,
            String tenant,
            String space,
            String agent,
            long revision,
            JsonNode definition)
            throws Exception {
        var limits = definition.path("limits");
        if (update(
                        c,
                        "UPDATE studio_agent_config SET"
                            + " agent_name=?,entry_member_key=?,template_key=?,max_iterations=?,timeout_ms=?,max_tokens=?"
                            + " WHERE tenant_id=? AND space_id=? AND agent_id=? AND revision=?",
                        required(definition, "name", 128),
                        required(definition, "entryMemberKey", 64),
                        definition.at("/presentation/templateKey").asText(null),
                        limits.path("maxIterations").asInt(),
                        limits.path("timeoutMs").asInt(),
                        limits.path("maxTokens").asText(null),
                        tenant,
                        space,
                        agent,
                        revision)
                != 1) throw fail(409, "AGENT_VERSION_MISSING");
        AgentStrategy.write(c, tenant, space, agent, revision, definition);
        Set<String> members = new java.util.HashSet<>();
        for (var member : definition.path("members")) {
            String key = required(member, "key", 64);
            if (!members.add(key)) throw fail(409, "DUPLICATE_MEMBER");
            update(
                    c,
                    "INSERT INTO studio_agent_member"
                        + " (tenant_id,space_id,agent_id,revision,member_key,member_name,member_role,system_prompt,is_entry)"
                        + " VALUES (?,?,?,?,?,?,?,?,?)",
                    tenant,
                    space,
                    agent,
                    revision,
                    key,
                    member.path("name").asText(),
                    definition
                            .path("presentation")
                            .path("members")
                            .path(key)
                            .path("role")
                            .asText(null),
                    member.path("systemPrompt").asText(),
                    key.equals(definition.path("entryMemberKey").asText()));
            var params = member.path("parameters").fields();
            while (params.hasNext()) {
                var entry = params.next();
                update(
                        c,
                        "INSERT INTO studio_agent_parameter"
                            + " (tenant_id,space_id,agent_id,revision,member_key,parameter_key,setting_mode,value_node_id)"
                            + " VALUES (?,?,?,?,?,?,?,?)",
                        tenant,
                        space,
                        agent,
                        revision,
                        key,
                        entry.getKey(),
                        "custom",
                        document(c, json(entry.getValue())));
            }
        }
        if (!members.contains(definition.path("entryMemberKey").asText()))
            throw fail(409, "ENTRY_MEMBER_MISSING");
        try (var pins =
                c.prepareStatement(
                        "INSERT INTO studio_agent_binding"
                            + " (tenant_id,space_id,agent_id,revision,member_key,binding_type,resource_id,resource_revision,ordinal_no,id)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?)")) {
            for (var member : definition.path("members")) {
                String key = member.path("key").asText();
                for (var target : member.path("allowTargets")) {
                    if (!members.contains(target.asText()) || key.equals(target.asText()))
                        throw fail(409, "INVALID_DELEGATION_TARGET");
                    update(
                            c,
                            "INSERT INTO studio_agent_delegation"
                                + " (tenant_id,space_id,agent_id,revision,member_key,target_key)"
                                + " VALUES (?,?,?,?,?,?)",
                            tenant,
                            space,
                            agent,
                            revision,
                            key,
                            target.asText());
                }
                pins.setString(1, tenant);
                pins.setString(2, space);
                pins.setString(3, agent);
                pins.setLong(4, revision);
                pins.setString(5, key);
                var model = member.path("model");
                if (model.isObject()) {
                    pin(pins, "model", model, 0);
                    for (String type : List.of("provider", "credential")) {
                        var dep = model.path("dependencies").path(type);
                        if (dep.isObject()) pin(pins, type, dep, 0);
                    }
                }
                for (String type : List.of("skills", "mcpBindings", "memoryBindings", "knowledgeBindings")) {
                    int i = 0;
                    for (var item : member.path(type)) pin(pins, type, item, i++);
                }
            }
            pins.executeBatch();
        }
    }

    private static void pin(java.sql.PreparedStatement pins, String type, JsonNode item, int index)
            throws Exception {
        pins.setString(6, type);
        pins.setString(7, required(item, "id", 64));
        pins.setString(8, required(item, "revision", 20));
        pins.setInt(9, index);
        pins.setLong(10, StudioIds.next());
        pins.addBatch();
    }

    public static void resource(
            Connection c,
            String tenant,
            String space,
            String actor,
            String version,
            String resource,
            long revision,
            String kind,
            JsonNode body,
            boolean baseline)
            throws Exception {
        update(
                c,
                "INSERT INTO studio_res_change"
                    + " (tenant_id,space_id,actor_id,resource_id,version_id,revision,action_code)"
                    + " VALUES (?,?,?,?,?,?,?)",
                tenant,
                space,
                actor,
                resource,
                version,
                revision,
                baseline ? "baseline" : "save");
        ResourceDetails.write(c, version, kind, body);
        if (baseline) ResourceDetails.verify(c, version, kind, body);
        List<String> references =
                switch (kind) {
                    case "deployment" -> List.of("providerId", "credentialId");
                    case "knowledge-document" -> List.of("baseId");
                    case "credential" -> List.of("providerId");
                    case "experience" ->
                            List.of(
                                    "draft/homeId",
                                    "draft/applicationId",
                                    "publication/homeId",
                                    "publication/applicationId",
                                    "publication/homeVersionId",
                                    "publication/releaseId");
                    case "experience-session" ->
                            List.of("experienceId", "sessionId", "publication/releaseId");
                    case "experience-consumer-access",
                            "experience-consumer-ticket",
                            "experience-consumer-identity",
                            "experience-integration-key" ->
                            List.of("experienceId");
                    case "mcp-workspace" -> List.of("publication/resourceId");
                    case "skill-workspace" -> List.of("skillId");
                    case "mobile-home" -> List.of("document/applicationId");
                    case "mcp-workspace-publication",
                            "mcp-workspace-operation",
                            "mcp-workspace-example",
                            "mcp-workspace-candidate" ->
                            List.of("workspaceId", "operationId", "publication/resourceId");
                    default -> List.of();
                };
        for (String field : references) {
            var ref = body.at("/" + field);
            if (ref.isTextual() && !ref.asText().isBlank()) {
                String pin =
                        switch (field) {
                            case "skillId" -> body.path("publishedRevision").asText("");
                            case "publication/resourceId" ->
                                    body.at("/publication/resourceRevision").asText("");
                            default -> "";
                        };
                update(
                        c,
                        "INSERT INTO studio_res_dependency"
                                + " (version_id,relation_code,target_id,target_revision) VALUES"
                                + " (?,?,?,?)",
                        version,
                        field,
                        ref.asText(),
                        pin.matches("[1-9][0-9]{0,19}") ? pin : null);
            }
        }
    }

    public static void submission(
            Connection c, String tenant, String space, String user, String key, JsonNode ids)
            throws Exception {
        if (!ids.isArray() || ids.isEmpty()) throw fail(409, "INVALID_MODEL_SUBMISSION");
        int ordinal = 0;
        for (var run : ids) {
            if (!run.isTextual() || run.asText().isBlank())
                throw fail(409, "INVALID_MODEL_SUBMISSION");
            update(
                    c,
                    "INSERT INTO studio_model_turn_run"
                            + " (tenant_id,space_id,user_id,request_key,run_id,ordinal_no) VALUES"
                            + " (?,?,?,?,?,?)",
                    tenant,
                    space,
                    user,
                    key,
                    run.asText(),
                    ordinal++);
        }
    }
}
