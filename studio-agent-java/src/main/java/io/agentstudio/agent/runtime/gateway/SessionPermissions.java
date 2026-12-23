package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.agent.model.SessionModelProxy;
import io.agentstudio.agent.runtime.spi.*;
import io.agentstudio.agent.runtime.support.*;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.*;
import java.util.*;

/** A guest can select only a signed-in session's frozen tools. It cannot supply an endpoint. */
final class SessionPermissions {
    private static final String SCRIPT_FILE = "studio/skill-scripts.json";
    private final PinnedModelResolver resolver;
    private final StudioMcpToolClient mcp;
    private final Set<String> approved;
    private final SessionNode node;

    SessionPermissions(PinnedModelResolver resolver, StudioMcpToolClient mcp,
            Set<String> approved, SessionNode node) {
        this.resolver = resolver;
        this.mcp = mcp;
        this.approved = approved;
        this.node = node;
    }

    PinnedModelResolver resolver() { return resolver; }
    Set<String> approved() { return approved; }

    TeamBinding validate(RuntimeAgentSpec spec) {
        boolean roles = spec.definitionFiles().containsKey(TeamBinding.FILE);
        if (roles && !node.executionOnly())
            throw new IsolatedRuntimeEngine.Unavailable("SANDBOX_UNSUPPORTED_TEAM");
        var team = roles ? TeamBinding.from(spec) : null;
        validate(spec, team);
        return team;
    }

    // Registration owns the immutable policy. Recheck the frozen grants on admission
    // without fetching a newer definition, or reparsing a team's member set.
    void validate(RuntimeAgentSpec spec, TeamBinding team) {
        validateMember(spec, team != null);
        if (team == null) return;
        if (!node.executionOnly() || !resolver.supports(team.decisionModel())
                || !resolver.supports(team.orchestrationModel()))
            throw new IsolatedRuntimeEngine.Unavailable("SANDBOX_UNSUPPORTED_MODEL_OR_BUDGET");
        for (var member : team.members().values()) validateMember(member, false);
    }

    private void validateMember(RuntimeAgentSpec spec, boolean rootWithRoles) {
        if (!resolver.supports(spec.modelId()) || spec.maxIters() < 1 || spec.maxIters() > 32)
            throw new IsolatedRuntimeEngine.Unavailable("SANDBOX_UNSUPPORTED_MODEL_OR_BUDGET");
        var files = spec.definitionFiles();
        if ((!rootWithRoles && (files.containsKey("studio/fixed-team.json")
                    || files.containsKey(TeamBinding.FILE))) || files.containsKey("studio/fixed-memory.json")
                || spec.rawDefinition() != null && (!spec.rawDefinition().path("defaultMemoryStoreIds").isEmpty()
                    || spec.rawDefinition().has("_studioMemorySnapshot")))
            throw new IsolatedRuntimeEngine.Unavailable("SANDBOX_UNSUPPORTED_TEAM_OR_MEMORY");
        if (files.containsKey(SCRIPT_FILE) && !node.scriptsEnabled())
            throw new IsolatedRuntimeEngine.Unavailable("SANDBOX_SCRIPT_DISABLED");
        if (spec.rawDefinition() != null && spec.rawDefinition().has("tools"))
            checkToolPolicies(spec);
    }

    /** Preserve the deny-by-default policy emitted by DefinitionCompiler, including explicit denials. */
    private static void checkToolPolicies(RuntimeAgentSpec spec) {
        var policy = spec.rawDefinition().get("tools");
        var denied = new IsolatedRuntimeEngine.Unavailable("SANDBOX_UNSUPPORTED_TOOL_POLICY");
        if (!policy.isArray()) throw denied;
        Map<String, Set<String>> expected = new HashMap<>();
        for (var server : spec.mcpServers()) {
            if (server.name().isBlank() || server.enableTools().isEmpty()
                    || expected.put(server.name(), new HashSet<>(server.enableTools())) != null) throw denied;
        }
        boolean skills = SkillCatalogSupport.hasSkills(spec);
        for (var group : policy) {
            boolean builtin = "agent_toolset".equals(group.path("type").asText());
            if (!builtin && !"mcp_toolset".equals(group.path("type").asText())) throw denied;
            if (!group.path("configs").isArray()
                    || group.at("/defaultConfig/enabled").asBoolean(true)
                    || !"deny".equals(group.at("/defaultConfig/permissionPolicy/type").asText())) throw denied;
            Set<String> allowed = builtin ? null : expected.remove(group.path("mcpServerName").asText());
            if (!builtin && allowed == null) throw denied;
            Set<String> configured = new HashSet<>();
            for (var entry : group.path("configs")) {
                String name = entry.path("name").asText();
                if (!configured.add(name) || !entry.path("enabled").isBoolean()) throw denied;
                if (!entry.path("enabled").booleanValue()) continue;
                if (!"always_allow".equals(entry.at("/permissionPolicy/type").asText())) throw denied;
                if (builtin) {
                    if (!skills || !SkillCatalogSupport.LOAD_SKILL_TOOL_NAME.equals(name)) throw denied;
                    skills = false;
                } else if (!allowed.remove(name)) throw denied;
            }
            if (!builtin && !allowed.isEmpty()) throw denied;
        }
        if (skills || !expected.isEmpty()) throw denied;
    }

    record Catalog(List<ToolDefinition> tools, Map<String,RuntimeAgentSpec.McpServerSpec> servers,
                   Map<String,JsonNode> scripts) {
        private boolean visible(ToolDefinition tool, TurnFiles files, TurnPython python) {
            return (files.enabled() || !TurnFiles.reserved(tool.name())) && TurnPython.visible(tool.name(), python);
        }
    }

    Catalog catalog(RuntimeAgentSpec spec) throws Exception {
        return catalog(spec, true);
    }

    Catalog catalog(RuntimeAgentSpec spec, boolean entryAgent) throws Exception {
        List<ToolDefinition> tools = new ArrayList<>();
        Map<String,RuntimeAgentSpec.McpServerSpec> servers = new HashMap<>();
        Map<String,JsonNode> scripts = new HashMap<>();
        if (SkillCatalogSupport.hasSkills(spec)) tools.add(SkillCatalogSupport.toolDefinition(spec));
        for (var entry : mcp.discoverTools(spec.mcpServers())) {
            servers.put(entry.name(), entry.server());
            tools.add(new ToolDefinition(entry.name(), entry.description(), entry.inputSchema()));
        }
        if (spec.definitionFiles().containsKey(SCRIPT_FILE)) {
            JsonNode bindings = JSON.readTree(spec.definitionFiles().get(SCRIPT_FILE));
            if (!bindings.isArray() || bindings.isEmpty()) throw new SecurityException();
            for (var script : bindings) {
                boolean selectPath = script.path("selectPath").booleanValue();
                if (!script.isObject() || script.size() != (selectPath ? 6 : 5)) throw new SecurityException();
                for (String field : List.of("memberKey","name","description","resourceVersionId","packageHash"))
                    if (!script.path(field).isTextual() || script.get(field).asText().isBlank())
                        throw new SecurityException();
                String name = script.get("name").asText();
                if (name.equals(SkillCatalogSupport.LOAD_SKILL_TOOL_NAME)
                        || !script.get("packageHash").asText().matches("[0-9a-f]{64}"))
                    throw new SecurityException();
                JsonNode schema = selectPath ? JSON.valueToTree(SkillCatalogSupport.pathParameters())
                        : JSON.createObjectNode().put("type","object").set("properties", JSON.createObjectNode());
                tools.add(new ToolDefinition(name, script.get("description").asText(), schema));
                scripts.put(name, script);
            }
        }
        if (tools.stream().anyMatch(t -> TurnFiles.reserved(t.name()) || TurnPython.NAME.equals(t.name())))
            throw new SecurityException();
        // Worker registrations are immutable. The model and invocation gates are turn-specific.
        if (entryAgent && node.filesEnabled()) TurnFiles.register(tools);
        if (entryAgent && TurnPython.eligible(spec, node)) tools.add(TurnPython.definition());
        Set<String> names = new HashSet<>();
        for (var tool : tools)
            if (!tool.name().matches("[a-zA-Z0-9_-]{1,64}") || !names.add(tool.name())
                    || !tool.parametersSchema().isObject()) throw new SecurityException();
        return new Catalog(List.copyOf(tools), Map.copyOf(servers), Map.copyOf(scripts));
    }

    // The SDK provides both the trigger and the summary prompt. No tools, user attachments,
    // knowledge retrieval or streaming answer channel are available to this internal call.
    CompletionResult summarize(RuntimeAgentSpec spec, RuntimeKind runtime, JsonNode input,
            SessionCall transport) throws Exception {
        if (!input.isArray() || input.isEmpty() || input.size() > 4096) throw new SecurityException();
        var messages = JSON.readerForListOf(ChatMessage.class).<List<ChatMessage>>readValue(input);
        for (var msg : messages)
            if (!Set.of("system","user","assistant","tool").contains(msg.role()) || msg.toolCalls() == null)
                throw new SecurityException();
        var pin = resolver.resolveForSession(spec.modelId(), runtime);
        var clean = new RuntimeModelConfig(pin.modelId(), pin.modelName(), pin.baseUrl(), pin.apiKey(),
                pin.protocol(), pin.requestTimeout(), pin.temperature(), pin.topP(), pin.maxTokens(), Map.of());
        var value = SessionModelProxy.complete(clean, approved, messages, List.of(), transport, null);
        if (!value.toolCalls().isEmpty() || value.text() == null || value.text().isBlank()
                || !"stop".equals(value.finishReason())) throw new SecurityException();
        return new CompletionResult(value.text(), "", List.of(), value.finishReason());
    }

    CompletionResult model(RuntimeAgentSpec spec, RuntimeKind runtime, Catalog catalog,
            JsonNode input, TurnFiles files, TurnPython python, SessionCall cancelled, StreamListener listener)
            throws Exception {
        if (!input.isArray() || input.isEmpty() || input.size() > 4096) throw new SecurityException();
        var messages = JSON.readerForListOf(ChatMessage.class).<List<ChatMessage>>readValue(input);
        for (var msg : messages)
            if (!Set.of("assistant","user","system","tool").contains(msg.role())
                    || msg.toolCalls() == null) throw new SecurityException();
        var pin = resolver.resolveForSession(spec.modelId(), runtime);
        var visible = catalog.tools().stream().filter(t -> catalog.visible(t, files, python)).toList();
        CompletionResult result = SessionModelProxy.complete(
                pin, approved, messages, visible, cancelled, listener, files.media(node, cancelled));
        if (result.toolCalls().size() > 32) throw new SecurityException();
        for (var call : result.toolCalls())
            if (visible.stream().noneMatch(tool -> tool.name().equals(call.name())))
                throw new SecurityException();
        TurnPython.validateCalls(result.toolCalls());
        // Internal reasoning never leaves the model transport.
        return new CompletionResult(result.text(), "", result.toolCalls(), result.finishReason());
    }

    String invoke(Catalog catalog, RuntimeAgentSpec spec, String owner, String session, String run,
            ToolCall call, JsonNode arguments, SessionCall transport, TurnFiles files) throws Exception {
        if (!arguments.isObject() || !arguments.equals(JSON.readTree(call.argumentsJson())))
            throw new SecurityException();
        String name = call.name();
        if (TurnFiles.reserved(name)) return files.invoke(name, arguments, node, transport);
        if (catalog.servers().containsKey(name))
            return mcp.callTool(catalog.servers().get(name), name, arguments);
        if (SkillCatalogSupport.LOAD_SKILL_TOOL_NAME.equals(name) && SkillCatalogSupport.hasSkills(spec)) {
            String skill = arguments.path("skill_name").asText(arguments.path("skill_id").asText());
            if (spec.skills().stream().noneMatch(s -> s.name().equals(skill))) throw new SecurityException();
            return SkillCatalogSupport.loadSkill(spec, arguments);
        }
        var script = catalog.scripts().get(name);
        if (script == null) throw new SecurityException();
        if (script.path("selectPath").booleanValue() && (arguments.size() != 2
                || !SkillCatalogSupport.validSelectionPath(arguments.path("path").textValue())
                || !arguments.path("input").isObject())) throw new SecurityException();
        String[] actor = owner.split("/");
        var request = JSON.createObjectNode().put("tenantId",actor[0]).put("workspaceId",actor[1])
                .put("userId",actor[2]).put("officialRuntimeSessionId",session)
                .put("runId",run).put("operationId",UUID.randomUUID().toString())
                .put("memberKey",script.get("memberKey").asText())
                .put("resourceVersionId",script.get("resourceVersionId").asText());
        request.set("input", arguments);
        if (files.enabled()) request.put("fileAccess", true);
        return files.receive(node.script(request, transport));
    }
}
