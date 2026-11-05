package io.agentstudio.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Converts a saved configuration into an immutable official Agent definition. */
public final class DefinitionCompiler {
    // AgentScope Harness 2.0.4 protects these names from the default tool filter.
    // Explicit denies prevent implicit dynamic teams, subagents and skill mutation.
    static final List<String> PLATFORM_TOOLS=List.of(("team listTasks listClaimableTasks createTask assignTask claimTask unclaimTask completeTask failTask sendMessage broadcastMessage listMessages listMembers spawnMember shutdownMember submitPlan approvePlan rejectPlan completeTeam agent_spawn agent_send agent_list agent_generate sessions_spawn sessions_send sessions_list sessions_history sessions_pending_completions task_output task_cancel task_list wait_async_results plan_enter plan_write plan_exit skill_manage propose_skill").split(" "));
    private final JsonNode resources;
    private final Path modelPins;
    private final ExecutionResources database;
    @FunctionalInterface public interface McpBindingResolver { JsonNode resolve(PlatformServer.Principal principal,String agentId,JsonNode resource)throws Exception; }
    @FunctionalInterface public interface SkillFilesResolver { JsonNode resolve(PlatformServer.Principal principal,JsonNode resource)throws Exception; }
    private McpBindingResolver mcpResolver;
    private SkillFilesResolver skillFilesResolver;
    private boolean fixedTeamsEnabled;
    private boolean fixedMemoryEnabled;
    public DefinitionCompiler fixedMemory(boolean enabled){this.fixedMemoryEnabled=enabled;return this;}
    public DefinitionCompiler fixedTeams(boolean enabled){this.fixedTeamsEnabled=enabled;return this;}
    public DefinitionCompiler mcpResolver(McpBindingResolver resolver){this.mcpResolver=resolver;return this;}
    public DefinitionCompiler skillFiles(SkillFilesResolver resolver){this.skillFilesResolver=resolver;return this;}
    public DefinitionCompiler(JsonNode resources,Path modelPins){this(resources,modelPins,null);}
    public DefinitionCompiler(JsonNode resources,Path modelPins,Resources database){this.resources=resources;this.modelPins=modelPins;this.database=database==null?null:new ExecutionResources(database);}
    public JsonNode catalog(PlatformServer.Principal principal,String agentId) throws Exception {
        var result=ConfigurationStore.JSON.createObjectNode();
        for(String category:List.of("models","mcpBindings")){
            var items=result.putArray(category);
            for(var resource:resources.path(category))if(principal.tenantId().equals(resource.path("tenantId").asText()) && principal.workspaceId().equals(resource.path("workspaceId").asText()) && (!resource.has("userId") || principal.userId().equals(resource.path("userId").asText())) && (resource.path("applicationId").isMissingNode() || Objects.equals(agentId,resource.path("applicationId").asText()))) {
                var item=items.addObject().put("id",resource.path("id").asText()).put("revision",resource.path("revision").asText()).put("name",resource.path("displayName").asText(resource.path("id").asText()));
                if(category.equals("mcpBindings"))item.set("tools",resource.path("tools"));
            }
        }
        if(database!=null){
            var models=(com.fasterxml.jackson.databind.node.ArrayNode)result.path("models");
            for(var model:database.list(principal,"deployment")){
                boolean chat=false;for(var operation:model.at("/config/capabilities/operations"))if(operation.asText().equals("chat"))chat=true;
                if(chat)models.addObject().put("id",model.path("id").asText()).put("revision",model.path("revision").asText()).put("name",model.path("name").asText());
            }
            var skills=result.putArray("skills");
            for(var resource:database.list(principal,"agent-resource")){
                if(resource.path("type").asText().equals("skill"))skills.addObject().put("id",resource.path("id").asText()).put("revision",resource.path("revision").asText()).put("name",resource.path("name").asText());
                if(resource.path("type").asText().equals("mcp"))((com.fasterxml.jackson.databind.node.ArrayNode)result.path("mcpBindings")).addObject().put("id",resource.path("id").asText()).put("revision",resource.path("revision").asText()).put("name",resource.path("name").asText()).set("tools",resource.at("/manifest/allowedTools"));
            }
        }
        return result;
    }
    public JsonNode compile(PlatformServer.Principal principal,JsonNode saved) throws Exception {
        // This check also applies to previously cached definitions that ignored the legacy string enum.
        for(var member:saved.at("/definition/members")){
            var memory=saved.at("/definition/presentation/members").path(member.path("key").asText());
            String mode=memory.path("memoryWrite").asText("off");
            if(!Set.of("off","append_reply").contains(mode))throw new ConfigurationStore.Failure(422,"INVALID_MEMORY_WRITE_MODE");
            boolean selected=!memory.path("memoryResourceIds").isEmpty()||!member.path("memoryBindings").isEmpty();
            if(mode.equals("append_reply")||selected&&!fixedMemoryEnabled)throw new ConfigurationStore.Failure(422,"MEMORY_RESOURCE_INTEGRATION_PENDING");
            if(selected&&saved.at("/definition/members").size()!=1)throw new ConfigurationStore.Failure(422,"FIXED_TEAM_MEMORY_NOT_ENABLED");
            if(selected&&member.path("memoryBindings").isEmpty())throw new ConfigurationStore.Failure(422,"MEMORY_VERSION_NOT_PINNED");
        }
        if(saved.at("/definition/members").size()>1&&!fixedTeamsEnabled)
            throw new ConfigurationStore.Failure(422,"FIXED_TEAM_RUNTIME_NOT_ENABLED");
        String compilationKey=ConfigurationStore.hash("compiler-team-v1/"+principal.tenantId()+"/"+principal.workspaceId()+"/"+principal.userId()+"/"+saved.path("id").asText()+"/"+saved.path("revision").asText()+"/"+saved.path("contentSha256").asText());
        Files.createDirectories(modelPins);
        Path compilation=modelPins.resolve("definition-"+compilationKey+".json");
        if(Files.isRegularFile(compilation)&&!Files.isSymbolicLink(compilation))return ConfigurationStore.JSON.readTree(Files.readString(compilation));
        JsonNode definition=saved.path("definition");
        var members=CompiledTeamDefinition.validate(definition);
        var compiledMembers=new LinkedHashMap<String,ObjectNode>();
        long fileBudget=0;
        for(var member:members){
            var compiledMember=compileMember(principal,saved,member);
            fileBudget+=ConfigurationStore.JSON.writeValueAsBytes(compiledMember.path("definitionFiles")).length;
            if(fileBudget>SkillRuntimeFiles.MAX_DEFINITION_BYTES)throw new ConfigurationStore.Failure(413,"SKILL_DEFINITION_BUDGET_EXCEEDED");
            compiledMembers.put(member.path("key").asText(),compiledMember);
        }
        ObjectNode result=compiledMembers.get(definition.path("entryMemberKey").asText()).deepCopy();
        result.put("name",definition.path("name").asText());
        if(members.size()>1){
            var team=ConfigurationStore.JSON.createObjectNode().put("schemaVersion","studio-fixed-team/1").put("entryMemberKey",definition.path("entryMemberKey").asText()).put("timeoutMs",definition.at("/limits/timeoutMs").asLong());
            var entries=team.putArray("members");
            for(var member:members){var entry=entries.addObject().put("key",member.path("key").asText());entry.set("allowTargets",member.path("allowTargets"));entry.set("definition",compiledMembers.get(member.path("key").asText()));}
            CompiledTeamDefinition.validateCompiled(team);
            ((ObjectNode)result.path("definitionFiles")).put(CompiledTeamDefinition.FILE,ConfigurationStore.JSON.writeValueAsString(team));
            var configs=(com.fasterxml.jackson.databind.node.ArrayNode)result.at("/tools/0/configs");
            for(var config:configs)if(config.path("name").asText().equals("agent_spawn")){((ObjectNode)config).put("enabled",true).set("permissionPolicy",ConfigurationStore.JSON.valueToTree(Map.of("type","always_allow")));}
        }
        SkillRuntimeFiles.definitionBudget(result);
        String compiled=ConfigurationStore.JSON.writeValueAsString(result);
        Path temporary=Files.createTempFile(modelPins,".definition-",".tmp",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try{
            Files.writeString(temporary,compiled);
            try{Files.createLink(compilation,temporary);}
            catch(FileAlreadyExistsException concurrent){var first=ConfigurationStore.JSON.readTree(Files.readString(compilation));if(!first.equals(result))throw new ConfigurationStore.Failure(409,"EXECUTION_RESOURCE_PIN_CONFLICT");}
        }finally{Files.deleteIfExists(temporary);}
        return result;
    }
    private ObjectNode compileMember(PlatformServer.Principal principal,JsonNode saved,JsonNode member)throws Exception{
        JsonNode definition=saved.path("definition");
        if(member.path("model").isNull()||member.path("model").isMissingNode())throw new ConfigurationStore.Failure(422,"MODEL_REQUIRED");
        if(member.path("systemPrompt").asText().isBlank())throw new ConfigurationStore.Failure(422,"INSTRUCTIONS_REQUIRED");
        var extra=definition.path("presentation").path("members").path(member.path("key").asText());
        if(!extra.path("toolIds").isEmpty())throw new ConfigurationStore.Failure(422,"HOST_TOOL_INTEGRATION_NOT_AUTHORIZED");
        ObjectNode modelPin;
        var model=findOptional("models",member.path("model"),principal,saved.path("id").asText());
        if(model!=null)modelPin=model.path("configuration").deepCopy();
        else if(database!=null)modelPin=database.model(principal,member.path("model"));
        else throw new ConfigurationStore.Failure(403,"RESOURCE_VERSION_NOT_AUTHORIZED");
        AgentModelParameters.validate(modelPin.path("adapter").asText("openai"),member.path("parameters"));
        modelPin.set("parameters",member.path("parameters"));
        long requestTimeout=modelPin.path("requestTimeoutMs").asLong(120000);
        if(requestTimeout<1000||requestTimeout>300000)throw new ConfigurationStore.Failure(422,"INVALID_MODEL_REQUEST_TIMEOUT");
        modelPin.put("requestTimeoutMs",Math.min(requestTimeout,definition.at("/limits/timeoutMs").asLong(120000)));
        String encoded=ConfigurationStore.JSON.writeValueAsString(ConfigurationStore.JSON.convertValue(modelPin,Object.class));
        String fingerprint=ConfigurationStore.hash(encoded);
        Files.createDirectories(modelPins);
        Path destination=modelPins.resolve(fingerprint+".json");
        if(!Files.exists(destination)) {
            Path temporary=Files.createTempFile(modelPins,".pin-",".tmp",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(temporary,encoded);Files.move(temporary,destination,StandardCopyOption.ATOMIC_MOVE);
        } else if(!Files.readString(destination).equals(encoded))throw new ConfigurationStore.Failure(409,"MODEL_PIN_CONFLICT");
        var result=ConfigurationStore.JSON.createObjectNode().put("name",member.path("name").asText(definition.path("name").asText())).put("system",member.path("systemPrompt").asText()).put("model","studio:"+fingerprint).put("maxIters",definition.at("/limits/maxIterations").asInt());
        result.put("defaultEnvironmentId",resources.path("environmentId").asText());
        result.set("defaultVaultIds",resources.path("vaultIds"));var skills=result.putArray("skills");
        var files=result.putObject("definitionFiles");var skillNames=new HashSet<String>();long fileBytes=2;
        if(!member.path("memoryBindings").isEmpty()){
            if(database==null)throw new ConfigurationStore.Failure(422,"MEMORY_RESOURCE_NOT_CONFIGURED");
            result.set(FixedMemoryDefinition.SNAPSHOT,FixedMemoryDefinition.snapshot(database,principal,saved,member));
        }
        for(var pin:member.path("skills")){
            if(database==null)throw new ConfigurationStore.Failure(422,"SKILL_RESOURCE_NOT_CONFIGURED");
            var skill=database.resource(principal,"agent-resource",pin);var manifest=skill.path("manifest");
            if(!skill.path("type").asText().equals("skill")||!manifest.path("executionMode").asText().equals("instruction_only")||manifest.path("scriptsDeclared").asBoolean())throw new ConfigurationStore.Failure(422,"SKILL_EXECUTION_MODE_NOT_AUTHORIZED");
            String name=manifest.path("name").asText();if(!name.matches("[A-Za-z][A-Za-z0-9_-]{0,79}")||!skillNames.add(name))throw new ConfigurationStore.Failure(422,"SKILL_NAME_CONFLICT");
            SkillRuntimeFiles.path(name);
            skills.addObject().put("type","workspace").put("name",name).put("id",pin.path("id").asText()).put("version",pin.path("revision").asText());
            // JSON quoted strings are valid YAML scalar values; instructions are kept in the body.
            fileBytes=SkillRuntimeFiles.putFile(files,"skills/"+name+"/SKILL.md","---\nname: "+ConfigurationStore.JSON.writeValueAsString(name)+"\ndescription: "+ConfigurationStore.JSON.writeValueAsString(manifest.path("description").asText(skill.path("name").asText()))+"\n---\n\n"+manifest.path("instructions").asText(),fileBytes);
            boolean references=false;for(var file:manifest.path("files"))if(!file.path("path").asText().equals("SKILL.md"))references=true;
            if(references&&skillFilesResolver==null)throw new ConfigurationStore.Failure(422,"SKILL_RUNTIME_FILES_UNAVAILABLE");
            if(skillFilesResolver!=null){
                var resolved=skillFilesResolver.resolve(principal,skill);if(!resolved.isObject())throw new ConfigurationStore.Failure(502,"SKILL_RUNTIME_FILES_INVALID");
                var entries=resolved.fields();while(entries.hasNext()){
                    var entry=entries.next();SkillRuntimeFiles.path(entry.getKey());
                    if(entry.getKey().equals("SKILL.md")||!entry.getValue().isTextual())throw new ConfigurationStore.Failure(502,"SKILL_RUNTIME_FILES_INVALID");
                    fileBytes=SkillRuntimeFiles.putFile(files,"skills/"+name+"/"+entry.getKey(),entry.getValue().asText(),fileBytes);
                }
            }
        }
        var tools=result.putArray("tools");tools.add(ConfigurationStore.JSON.valueToTree(Map.of("type","agent_toolset","defaultConfig",Map.of("enabled",false,"permissionPolicy",Map.of("type","deny")),"configs",PLATFORM_TOOLS.stream().map(name->Map.of("name",name,"enabled",false,"permissionPolicy",Map.of("type","deny"))).toList())));
        if(!skills.isEmpty()){
            // The official loader sees only the filtered DefinitionStore SkillBox. These instruction-only
            // definitions contain fixed archived resources, no originDir or arbitrary host filesystem access.
            ((com.fasterxml.jackson.databind.node.ArrayNode)tools.get(0).path("configs")).add(ConfigurationStore.JSON.valueToTree(Map.of("name","load_skill_through_path","enabled",true,"permissionPolicy",Map.of("type","always_allow"))));
        }
        if(result.has(FixedMemoryDefinition.SNAPSHOT))for(String name:List.of("memory_store_list","memory_store_read"))
            ((com.fasterxml.jackson.databind.node.ArrayNode)tools.get(0).path("configs")).add(ConfigurationStore.JSON.valueToTree(Map.of("name",name,"enabled",true,"permissionPolicy",Map.of("type","always_allow"))));
        var servers=result.putArray("mcpServers");
        for(var pin:member.path("mcpBindings")) {
            var binding=mcp(principal,pin,saved.path("id").asText());
            String name=pin.path("id").asText();
            var server=servers.addObject().put("name",name).put("transport","http").put("type","http").put("url",binding.path("url").asText()).put("required",true).put("timeout","PT10S");server.set("enableTools",binding.path("tools"));if(binding.has("headers"))server.set("headers",binding.path("headers"));
            var toolset=tools.addObject().put("type","mcp_toolset").put("mcpServerName",name);
            toolset.set("defaultConfig",ConfigurationStore.JSON.valueToTree(Map.of("enabled",false,"permissionPolicy",Map.of("type","deny"))));
            var entries=toolset.putArray("configs");for(var tool:binding.path("tools"))entries.add(ConfigurationStore.JSON.valueToTree(Map.of("name",tool.asText(),"enabled",true,"permissionPolicy",Map.of("type","always_allow"))));
        }
        return result;
    }
    private JsonNode mcp(PlatformServer.Principal principal,JsonNode pin,String agentId)throws Exception{
        var direct=findOptional("mcpBindings",pin,principal,agentId);if(direct!=null)return direct;
        if(database==null)throw new ConfigurationStore.Failure(403,"RESOURCE_VERSION_NOT_AUTHORIZED");
        var resource=database.resource(principal,"agent-resource",pin);if(!resource.path("type").asText().equals("mcp"))throw new ConfigurationStore.Failure(422,"MCP_RESOURCE_TYPE_MISMATCH");
        if(mcpResolver!=null)return mcpResolver.resolve(principal,agentId,resource);
        var manifest=resource.path("manifest");
        for(var approved:resources.path("mcpBindings")){
            if(!principal.tenantId().equals(approved.path("tenantId").asText())||!principal.workspaceId().equals(approved.path("workspaceId").asText())||approved.has("userId")&&!principal.userId().equals(approved.path("userId").asText())||approved.has("applicationId")&&!agentId.equals(approved.path("applicationId").asText()))continue;
            if(!manifest.path("url").asText().equals(approved.path("sourceUrl").asText(approved.path("url").asText())))continue;
            var allowed=new HashSet<String>();approved.path("tools").forEach(t->allowed.add(t.asText()));
            for(var requested:manifest.path("allowedTools"))if(!allowed.contains(requested.asText()))throw new ConfigurationStore.Failure(403,"MCP_TOOL_NOT_APPROVED");
            ObjectNode binding=approved.deepCopy();binding.set("tools",manifest.path("allowedTools"));return binding;
        }
        throw new ConfigurationStore.Failure(422,"MCP_GATEWAY_APPROVAL_REQUIRED");
    }
    private JsonNode findOptional(String category,JsonNode pin,PlatformServer.Principal principal,String agentId){
        for(var resource:resources.path(category))if(resource.path("id").equals(pin.path("id")) && resource.path("revision").equals(pin.path("revision")) && principal.tenantId().equals(resource.path("tenantId").asText()) && principal.workspaceId().equals(resource.path("workspaceId").asText()) && (!resource.has("userId") || principal.userId().equals(resource.path("userId").asText())) && (resource.path("applicationId").isMissingNode() || agentId.equals(resource.path("applicationId").asText())))return resource;
        return null;
    }
}
