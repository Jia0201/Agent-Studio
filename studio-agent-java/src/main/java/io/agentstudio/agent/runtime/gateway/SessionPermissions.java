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
    static final String MODEL_PINS = "_studioModelPins";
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

    static JsonNode modelPins(RuntimeAgentSpec spec) {
        return spec.rawDefinition() == null ? null : spec.rawDefinition().get(MODEL_PINS);
    }

    private boolean supports(String model, JsonNode registered) {
        return resolver.supports(model) && (registered == null || registered.path(model.substring(7)).isTextual());
    }

    TeamBinding validate(RuntimeAgentSpec spec) {
        boolean roles = spec.definitionFiles().containsKey(TeamBinding.FILE);
        if (roles && !node.executionOnly())
            throw new IsolatedRuntimeEngine.Unavailable("SANDBOX_UNSUPPORTED_TEAM");
        var team = roles ? TeamBinding.from(spec) : null;
        validate(spec, team);
        if (spec.definitionFiles().containsKey(TaskAcceptance.FILE)) {
            if (!node.executionOnly()) throw new IsolatedRuntimeEngine.Unavailable("INVALID_COMPLETION_POLICY");
            TaskAcceptance.read(spec, team);
        }
        return team;
    }

    // Registration owns the immutable policy. Recheck the frozen grants on admission
    // without fetching a newer definition, or reparsing a team's member set.
    void validate(RuntimeAgentSpec spec, TeamBinding team) {
        validateMember(spec, team != null, team == null ? null : team.entryMemberKey());
        if (team == null) return;
        if (!node.executionOnly())
            throw new IsolatedRuntimeEngine.Unavailable("SANDBOX_UNSUPPORTED_MODEL_OR_BUDGET");
        team.members().forEach((key, member) -> validateMember(member, false, key));
    }

    private void validateMember(RuntimeAgentSpec spec, boolean rootWithRoles, String key) {
        if (!supports(spec.modelId(), modelPins(spec)) || spec.maxIters() < 1 || spec.maxIters() > 32)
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
        customTools(spec, key);
    }

    private Map<String, JsonNode> customTools(RuntimeAgentSpec spec, String expectedMember) {
        if (spec.rawDefinition() == null || !spec.rawDefinition().has("customTools")) return Map.of();
        if (!node.customToolsEnabled()) throw new IsolatedRuntimeEngine.Unavailable("CUSTOM_TOOL_SERVICE_UNAVAILABLE");
        var entries = spec.rawDefinition().get("customTools");
        var invalid = new IsolatedRuntimeEngine.Unavailable("INVALID_CUSTOM_TOOL_BINDING");
        if (!entries.isArray() || entries.isEmpty() || entries.size() > 32
                || spec.agentKey() != null && spec.agentKey().startsWith("studio-builder-")) throw invalid;
        var result = new LinkedHashMap<String, JsonNode>();
        var versions = new HashSet<String>();
        var reserved = new HashSet<>(Set.of(SkillCatalogSupport.LOAD_SKILL_TOOL_NAME, "wait_async_results",
                "bash", "read", "write", "edit", "grep", "find", "ls", "powershell",
                TeamConversation.GET, TeamConversation.PUT, TeamConversation.SEND));
        spec.mcpServers().forEach(server -> reserved.addAll(server.enableTools()));
        for (var entry : entries) {
            if (!entry.isObject() || entry.size() != 5) throw invalid;
            for (var field : List.of("memberKey", "resourceVersionId", "name", "description"))
                if (!entry.path(field).isTextual() || entry.get(field).textValue().isBlank()) throw invalid;
            String name = entry.get("name").textValue();
            String key = entry.get("memberKey").textValue();
            String version = entry.get("resourceVersionId").textValue();
            if (expectedMember == null) expectedMember = key;
            if (!key.matches("[A-Za-z][A-Za-z0-9_-]{0,63}") || !expectedMember.equals(key)
                    || !version.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}") || !versions.add(version)
                    || !name.matches("[A-Za-z_][A-Za-z0-9_]{0,63}") || reserved.contains(name)
                    || name.startsWith("studio_") || name.startsWith("agent_")
                    || entry.get("description").textValue().length() > 1000
                    || !"object".equals(entry.at("/parametersSchema/type").textValue())
                    || result.putIfAbsent(name, entry) != null) throw invalid;
        }
        return Collections.unmodifiableMap(result);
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
                   Map<String,JsonNode> scripts, Map<String,JsonNode> custom, Set<String> readOnly) {
        Catalog(List<ToolDefinition> tools, Map<String,RuntimeAgentSpec.McpServerSpec> servers,
                Map<String,JsonNode> scripts, Map<String,JsonNode> custom) {
            this(tools, servers, scripts, custom, Set.of());
        }
        boolean mayWrite(String name) {
            return "studio_write_text".equals(name) || TurnPython.isScript(name) || scripts.containsKey(name)
                    || custom.containsKey(name) || servers.containsKey(name) && !readOnly.contains(name);
        }
        Catalog withNativeTools(NativeTeam team) {
            return withTools(team.tools());
        }

        Catalog withTeamTools(List<ToolDefinition> extra) {
            for (var tool : tools) {
                if (Set.of(TeamConversation.SEND, TeamConversation.GET, TeamConversation.PUT, "agent_send")
                        .contains(tool.name())) throw new SecurityException();
            }
            return withTools(extra);
        }

        private Catalog withTools(List<ToolDefinition> extra) {
            if (extra.isEmpty()) return this;
            var names = new HashSet<String>();
            for (var tool : tools) names.add(tool.name());
            for (var tool : extra) if (!names.add(tool.name())) throw new SecurityException();
            var all = new ArrayList<>(tools);
            all.addAll(extra);
            return new Catalog(List.copyOf(all), servers, scripts, custom, readOnly);
        }

        private boolean visible(ToolDefinition tool, TurnFiles files, TurnPython python) {
            return (files.permitted(tool.name()) || !TurnFiles.reserved(tool.name())) && TurnPython.visible(tool.name(), python);
        }
    }

    Catalog catalog(RuntimeAgentSpec spec) throws Exception {
        return catalog(spec, true, null);
    }

    Catalog catalog(RuntimeAgentSpec spec, boolean entryAgent, SessionCall transport) throws Exception {
        List<ToolDefinition> tools = new ArrayList<>();
        Map<String,RuntimeAgentSpec.McpServerSpec> servers = new HashMap<>();
        Map<String,JsonNode> scripts = new HashMap<>();
        var custom = customTools(spec, null);
        custom.forEach((name, tool) -> tools.add(new ToolDefinition(name, tool.get("description").textValue(),
                tool.get("parametersSchema"))));
        if (SkillCatalogSupport.hasSkills(spec)) tools.add(SkillCatalogSupport.toolDefinition(spec));
        Set<String> readOnly = new HashSet<>();
        for (var entry : mcp.discoverTools(spec.mcpServers(), transport)) {
            if (entry.readOnly()) readOnly.add(entry.name());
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
        if (tools.stream().anyMatch(t -> TurnFiles.reserved(t.name()) || TurnPython.isScript(t.name())))
            throw new SecurityException();
        // Worker registrations are immutable. The model and invocation gates are turn-specific.
        if (entryAgent) WorkspaceTools.register(spec, tools);
        if (entryAgent && node.filesEnabled()) TurnFiles.register(tools);
        if (entryAgent && TurnPython.eligible(spec, node))
            TurnPython.LANGUAGES.forEach(language -> tools.add(TurnPython.definition(language)));
        Set<String> names = new HashSet<>();
        for (var tool : tools)
            if (!tool.name().matches("[a-zA-Z0-9_-]{1,64}") || !names.add(tool.name())
                    || !tool.parametersSchema().isObject()) throw new SecurityException();
        return new Catalog(List.copyOf(tools), Map.copyOf(servers), Map.copyOf(scripts), custom, Set.copyOf(readOnly));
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
        var clean = resolveModel(spec, runtime, transport).forSummary();
        var value = SessionModelProxy.complete(clean, approved, messages, List.of(), transport, null);
        if (!value.toolCalls().isEmpty() || value.text() == null || value.text().isBlank()
                || !"stop".equals(value.finishReason())) throw new SecurityException();
        return new CompletionResult(value.text(), "", List.of(), value.finishReason());
    }

    private RuntimeModelConfig resolveModel(RuntimeAgentSpec spec, RuntimeKind runtime, SessionCall transport)
            throws Exception {
        return SessionModelProxy.prepare(transport, () -> resolver.resolveForSession(spec.modelId(), runtime,
                modelPins(spec), transport, SessionModelProxy.firstDeadline(transport, transport.deadline())));
    }

    CompletionResult model(RuntimeAgentSpec spec, RuntimeKind runtime, Catalog catalog,
            JsonNode input, TurnFiles files, TurnPython python, int modelBudget, SessionCall cancelled, StreamListener listener,
            String builderContext, String reminder)
            throws Exception {
        if (!input.isArray() || input.isEmpty() || input.size() > 4096) throw new SecurityException();
        var messages = JSON.readerForListOf(ChatMessage.class).<List<ChatMessage>>readValue(input);
        for (var msg : messages)
            if (!Set.of("assistant","user","system","tool").contains(msg.role())
                    || msg.toolCalls() == null) throw new SecurityException();
        var pin = resolveModel(spec, runtime, cancelled);
        var visible = catalog.tools().stream().filter(t -> catalog.visible(t, files, python))
                .filter(t -> modelBudget > 0 || !TurnPython.isScript(t.name()))
                .map(t -> python == null ? t : python.describe(t, files, modelBudget)).toList();
        boolean home = BuilderTurnContext.home(spec);
        if (builderContext != null && !home) throw new SecurityException();
        var inputs = BuilderTurnContext.forModel(files.forModel(messages, visible, python), builderContext);
        if (reminder != null && !reminder.isEmpty()) {
            inputs = new ArrayList<>(inputs);
            if (!inputs.isEmpty() && "system".equals(inputs.get(0).role())) {
                var first = inputs.get(0);
                inputs.set(0, new ChatMessage("system", first.content() + reminder, null, null, List.of()));
            } else inputs.add(0, new ChatMessage("system", reminder, null, null, List.of()));
        }
        long mediaDeadline = SessionModelProxy.firstDeadline(cancelled, cancelled.deadline(), pin.requestTimeout().toNanos());
        var media = SessionModelProxy.prepare(cancelled, () -> files.media(node, cancelled, mediaDeadline));
        CompletionResult result = SessionModelProxy.complete(
                pin, approved, inputs, visible, cancelled, listener, media, home);
        if (result.toolCalls().size() > 32) throw new SecurityException();
        for (var call : result.toolCalls())
            if (visible.stream().noneMatch(tool -> tool.name().equals(call.name())))
                throw new SecurityException();
        TurnPython.validateCalls(result.toolCalls());
        // Internal reasoning never leaves the model transport.
        return new CompletionResult(result.text(), "", result.toolCalls(), result.finishReason());
    }

    // The worker can consume each model-approved name and argument pair only once.
    static ToolCall consume(List<ToolCall> pending, JsonNode result) throws Exception {
        if (result.size() != 4 || pending.isEmpty()) throw new SecurityException();
        String name = result.path("name").textValue();
        var args = result.path("arguments");
        for (var it = pending.iterator(); it.hasNext();) {
            ToolCall allowed = it.next();
            if (allowed.name().equals(name) && args.equals(JSON.readTree(allowed.argumentsJson()))) {
                it.remove();
                return allowed;
            }
        }
        throw new SecurityException();
    }

    String invoke(Catalog catalog, RuntimeAgentSpec spec, String owner, String session, String run,
            ToolCall call, JsonNode arguments, SessionCall transport, TurnFiles files) throws Exception {
        if (!arguments.isObject() || !arguments.equals(JSON.readTree(call.argumentsJson())))
            throw new SecurityException();
        String name = call.name();
        if (TurnFiles.reserved(name)) return files.invoke(name, arguments, node, transport);
        if (WorkspaceTools.mounted(spec, name) && catalog.tools().stream().anyMatch(t -> name.equals(t.name())))
            return WorkspaceTools.read(resolver, spec, owner, name, arguments, transport, transport.deadline());
        if (catalog.servers().containsKey(name))
            return mcp.callTool(catalog.servers().get(name), name, arguments, transport);
        if (SkillCatalogSupport.LOAD_SKILL_TOOL_NAME.equals(name) && SkillCatalogSupport.hasSkills(spec)) {
            String skill = arguments.path("skill_name").asText(arguments.path("skill_id").asText());
            if (spec.skills().stream().noneMatch(s -> s.name().equals(skill))) throw new SecurityException();
            return SkillCatalogSupport.loadSkill(spec, arguments);
        }
        boolean custom = catalog.custom().containsKey(name);
        var binding = custom ? catalog.custom().get(name) : catalog.scripts().get(name);
        if (binding == null) throw new SecurityException();
        if (binding.path("selectPath").booleanValue() && (arguments.size() != 2
                || !SkillCatalogSupport.validSelectionPath(arguments.path("path").textValue())
                || !arguments.path("input").isObject())) throw new SecurityException();
        String[] actor = owner.split("/");
        var request = JSON.createObjectNode().put("tenantId",actor[0]).put("workspaceId",actor[1])
                .put("userId",actor[2]).put("officialRuntimeSessionId",session)
                .put("runId",run).put("operationId",UUID.randomUUID().toString())
                .put("memberKey",binding.get("memberKey").asText())
                .put("resourceVersionId",binding.get("resourceVersionId").asText());
        request.set("input", arguments);
        if (custom) return node.customTool(request.put("name", name), transport);
        if (files.enabled()) request.put("fileAccess", true);
        return files.receive(SandboxReply.forModel(node.script(request, transport)));
    }
}
