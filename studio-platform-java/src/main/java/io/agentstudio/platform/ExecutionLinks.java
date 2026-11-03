package io.agentstudio.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.*;
import javax.sql.DataSource;
import java.util.*;
import java.time.Instant;

/** Correlation and delivery receipts only; official Service owns running/terminal state. */
public final class ExecutionLinks {
    private final DataSource db;
    private final ConfigurationStore configurations;
    private final DefinitionCompiler compiler;
    private final OfficialServiceClient official;
    private OfficialMemoryProjection memoryProjection;
    private static final RuntimePreparationState.Locks PREPARATION_LOCKS=new RuntimePreparationState.Locks(128);
    public ExecutionLinks(DataSource db,ConfigurationStore configurations,DefinitionCompiler compiler,OfficialServiceClient official){this.db=db;this.configurations=configurations;this.compiler=compiler;this.official=official;}
    ExecutionLinks memoryProjection(OfficialMemoryProjection projection){this.memoryProjection=projection;return this;}
    public JsonNode resources(PlatformServer.Principal principal,String agentId)throws Exception {
        if(agentId!=null)configurations.get(principal,agentId,null);
        return compiler.catalog(principal,agentId);
    }
    public void validate(PlatformServer.Principal principal,JsonNode saved)throws Exception {compiler.compile(principal,saved);}
    public JsonNode runtimeEvents(PlatformServer.Principal principal,String id,String after)throws Exception {
        if(after==null||!after.matches("[0-9]{1,18}"))throw new ConfigurationStore.Failure(400,"INVALID_CURSOR");
        var link=session(principal,id);officialId(link);
        var raw=official.runtimeRequest(principal,"GET","/api/sessions/"+link.path("officialRuntimeSessionId").asText()+"/events?after="+after,null);
        for(var event:raw)if(event instanceof ObjectNode object&&object.has("seq"))object.put("seq",event.path("seq").asText());
        return raw;
    }
    /** Register and verify the fixed official definition; this never creates a chat or calls a model. */
    public JsonNode prepareConfiguration(PlatformServer.Principal principal,JsonNode supplied)throws Exception {
        return prepareConfigurationFor(principal,principal,supplied);
    }
    /** Internal grant boundary: callers must validate the immutable publication grant first. */
    public JsonNode prepareGrantedConfiguration(PlatformServer.Principal resourcePrincipal,PlatformServer.Principal runtimePrincipal,JsonNode supplied)throws Exception {
        requireGrantedScope(resourcePrincipal,runtimePrincipal);
        return prepareConfigurationFor(resourcePrincipal,runtimePrincipal,supplied);
    }
    private JsonNode prepareConfigurationFor(PlatformServer.Principal resourcePrincipal,PlatformServer.Principal principal,JsonNode supplied)throws Exception {
        var saved=configurations.get(resourcePrincipal,supplied.path("id").asText(),Long.valueOf(supplied.path("revision").asText()));
        if(!saved.path("contentSha256").equals(supplied.path("contentSha256")))throw new ConfigurationStore.Failure(409,"CONFIGURATION_VERSION_MISMATCH");
        String agentId=saved.path("id").asText();long revision=saved.path("revision").asLong();
        var scope=official.scope(principal);ObjectNode definition=compiler.compile(resourcePrincipal,saved).deepCopy();
        String agentKey="studio-"+ConfigurationStore.hash(principal.tenantId()+"/"+principal.workspaceId()+"/"+principal.userId()+"/"+agentId+"/"+revision+"/"+saved.path("contentSha256").asText());
        synchronized(PREPARATION_LOCKS.forKey(agentKey)) {
        String stableId=UUID.nameUUIDFromBytes(agentKey.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        // Existing sessions retain their original official IDs from before deterministic registration.
        try(var c=db.getConnection();var st=c.prepareStatement("SELECT official_agent_id FROM studio_v2_session_link WHERE tenant_id=? AND workspace_id=? AND user_id=? AND agent_id=? AND configuration_revision=? AND official_agent_id IS NOT NULL")) {
            bind(st,principal);st.setString(4,agentId);st.setLong(5,revision);try(var rs=st.executeQuery()){if(rs.next())stableId=rs.getString(1);}
        }
        if(definition.has("_studioMemorySnapshot")){
            if(memoryProjection==null)throw new ConfigurationStore.Failure(422,"MEMORY_RUNTIME_NOT_ENABLED");
            var preparedMemory=memoryProjection.prepare(principal,stableId,definition.path("_studioMemorySnapshot"));
            definition.set("defaultMemoryStoreIds",preparedMemory.path("storeIds"));
            var files=(ObjectNode)definition.path("definitionFiles");
            files.put(OfficialMemoryProjection.FILE,ConfigurationStore.JSON.writeValueAsString(preparedMemory.path("fixedManifest")));
            definition.remove("_studioMemorySnapshot");
        }
        JsonNode registered=null;
        try {registered=official.request(principal,"GET","/api/v1/agents/"+stableId,null);}
        catch(ConfigurationStore.Failure absent){if(!absent.getMessage().equals("OFFICIAL_SERVICE_HTTP_404"))throw absent;}
        if(registered==null) {
        ObjectNode create=ConfigurationStore.JSON.createObjectNode().put("id",stableId).put("tenant",scope.path("officialTenant").asText()).put("namespace",scope.path("officialNamespace").asText()).put("agentKey",agentKey).put("displayName",definition.path("name").asText()).put("ownerType","user");
        create.set("binding",ConfigurationStore.JSON.valueToTree(Map.of("kind","managed","priority",100)));create.set("definition",definition);
        registered=official.request(principal,"POST","/api/v1/agents",create);
        }
        var agent=registered.path("agent");
        if(!agent.path("tenant").equals(scope.path("officialTenant")) || !agent.path("namespace").equals(scope.path("officialNamespace")))throw new ConfigurationStore.Failure(502,"OFFICIAL_SCOPE_MISMATCH");
        if(!agent.path("agentKey").asText().equals(agentKey)||!agent.path("status").asText().equals("active"))throw new ConfigurationStore.Failure(409,"OFFICIAL_AGENT_NOT_READY");
        String officialAgent=agent.path("id").asText();if(officialAgent.isBlank())throw new ConfigurationStore.Failure(502,"OFFICIAL_AGENT_ID_MISSING");
        var actual=registered.path("definition");
        if(!actual.isObject())actual=official.request(principal,"GET","/api/v1/agents/"+officialAgent+"/definition",null).path("definition");
        for(String field:List.of("model","system","maxIters","skills","tools","mcpServers")){
            if(!definition.path(field).equals(actual.path(field)))throw new ConfigurationStore.Failure(502,"OFFICIAL_DEFINITION_MISMATCH");
        }
        if(definition.has("defaultMemoryStoreIds")&&!definition.path("defaultMemoryStoreIds").equals(actual.path("defaultMemoryStoreIds")))throw new ConfigurationStore.Failure(502,"OFFICIAL_MEMORY_BINDING_MISMATCH");
        if(actual.path("version").asLong()<1)throw new ConfigurationStore.Failure(502,"OFFICIAL_DEFINITION_VERSION_MISSING");
        return ConfigurationStore.JSON.createObjectNode().put("officialAgentId",officialAgent).put("officialDefinitionVersion",actual.path("version").asText())
            .put("agentId",agentId).put("configurationRevision",Long.toString(revision)).put("contentSha256",saved.path("contentSha256").asText())
            .put("officialTenant",scope.path("officialTenant").asText()).put("officialNamespace",scope.path("officialNamespace").asText())
            .put("officialModelId",definition.path("model").asText()).put("engine","agentscope-service-java-2.0.4").put("loadStatus","registered");
        }
    }
    public JsonNode createSession(PlatformServer.Principal principal,String agentId,long revision,String key) throws Exception {
        return createSessionFor(principal,principal,agentId,revision,key);
    }
    /** No HTTP route exposes this method. The consumer never acquires resource write access. */
    public JsonNode createGrantedSession(PlatformServer.Principal resourcePrincipal,PlatformServer.Principal runtimePrincipal,String agentId,long revision,String key)throws Exception {
        requireGrantedScope(resourcePrincipal,runtimePrincipal);
        return createSessionFor(resourcePrincipal,runtimePrincipal,agentId,revision,key);
    }
    private JsonNode createSessionFor(PlatformServer.Principal resourcePrincipal,PlatformServer.Principal principal,String agentId,long revision,String key)throws Exception {
        requireKey(key);
        var saved=configurations.get(resourcePrincipal,agentId,revision);
        var scope=official.scope(principal);
        String sessionId=UUID.nameUUIDFromBytes((principal.tenantId()+"/"+principal.workspaceId()+"/"+principal.userId()+"/"+key).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        try {
            var existing=session(principal,sessionId);
            if(!existing.path("agentId").asText().equals(agentId)||existing.path("configurationRevision").asLong()!=revision)throw new ConfigurationStore.Failure(409,"IDEMPOTENCY_CONFLICT");
            officialId(existing);return existing;
        }catch(ConfigurationStore.Failure absent){if(absent.status!=404)throw absent;}
        var definition=compiler.compile(resourcePrincipal,saved);
        // Register/read back a fixed definition before claiming a chat creation. A failed
        // registration has not submitted a chat or turn and must not strand this key.
        var prepared=prepareConfigurationFor(resourcePrincipal,principal,saved);
        try(var connection=db.getConnection();var statement=connection.prepareStatement("INSERT INTO studio_v2_session_link (tenant_id,workspace_id,user_id,session_id,agent_id,configuration_revision,engine,created_at) VALUES (?,?,?,?,?,?,?,?)")) {
            bind(statement,principal);statement.setString(4,sessionId);statement.setString(5,agentId);statement.setLong(6,revision);statement.setString(7,"agentscope-service-java-2.0.4");statement.setString(8,Instant.now().toString());statement.executeUpdate();
        }catch(SQLException e){
            if(!Set.of("23000","23505").contains(e.getSQLState()))throw e;
            var existing=session(principal,sessionId);
            if(!existing.path("agentId").asText().equals(agentId) || !existing.path("configurationRevision").asText().equals(Long.toString(revision)))throw new ConfigurationStore.Failure(409,"IDEMPOTENCY_CONFLICT");
            if(existing.path("officialSessionId").isNull())throw new ConfigurationStore.Failure(409,"SESSION_PROVISIONING_RESULT_UNKNOWN");
            return existing;
        }
        String officialAgent=prepared.path("officialAgentId").asText();
        ObjectNode createSession=ConfigurationStore.JSON.createObjectNode().put("tenant",scope.path("officialTenant").asText()).put("namespace",scope.path("officialNamespace").asText()).put("agentId",officialAgent).put("title",definition.path("name").asText());
        var chat=official.request(principal,"POST","/api/v1/chats",createSession).path("chat");
        String officialSession=chat.path("sessionId").asText();
        if(officialSession.isBlank() || chat.path("id").asText().isBlank() || chat.path("runtimeSessionId").asText().isBlank())throw new ConfigurationStore.Failure(502,"OFFICIAL_SESSION_ID_MISSING");
        try(var connection=db.getConnection();var statement=connection.prepareStatement("UPDATE studio_v2_session_link SET official_session_id=?,official_agent_id=?,official_chat_id=?,official_runtime_session_id=? WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND official_session_id IS NULL")) {
            statement.setString(1,officialSession);statement.setString(2,officialAgent);statement.setString(3,chat.path("id").asText());statement.setString(4,chat.path("runtimeSessionId").asText());statement.setString(5,principal.tenantId());statement.setString(6,principal.workspaceId());statement.setString(7,principal.userId());statement.setString(8,sessionId);
            if(statement.executeUpdate()!=1)throw new ConfigurationStore.Failure(409,"SESSION_LINK_CONFLICT");
        }
        return session(principal,sessionId);
    }
    public JsonNode session(PlatformServer.Principal principal,String id) throws Exception {
        try(var connection=db.getConnection();var statement=connection.prepareStatement("SELECT * FROM studio_v2_session_link WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?")){
            bind(statement,principal);statement.setString(4,id);
            try(var rows=statement.executeQuery()){
                if(!rows.next())throw new ConfigurationStore.Failure(404,"SESSION_NOT_FOUND");
                return ConfigurationStore.JSON.createObjectNode().put("id",id).put("agentId",rows.getString("agent_id")).put("configurationRevision",Long.toString(rows.getLong("configuration_revision"))).put("officialSessionId",rows.getString("official_session_id")).put("officialAgentId",rows.getString("official_agent_id")).put("officialChatId",rows.getString("official_chat_id")).put("officialRuntimeSessionId",rows.getString("official_runtime_session_id")).put("engine",rows.getString("engine")).put("createdAt",rows.getString("created_at"));
            }
        }
    }
    public JsonNode events(PlatformServer.Principal principal,String id,String after) throws Exception {
        if(after!=null && !after.matches("[0-9]{1,18}"))throw new ConfigurationStore.Failure(400,"INVALID_CURSOR");
        var link=session(principal,id);String officialId=officialId(link);
        var events=official.request(principal,"GET","/api/v1/sessions/"+officialId+"/events?after="+(after==null?"0":after)+"&limit=200",null).path("events");
        for(var event:events)if(event instanceof ObjectNode object && object.has("seq"))object.put("seq",event.path("seq").asText());
        return events;
    }
    public JsonNode evidence(PlatformServer.Principal principal,String id) throws Exception {
        var link=session(principal,id);officialId(link);
        var result=ConfigurationStore.JSON.createObjectNode();result.set("session",link);
        result.set("configuration",configurations.get(principal,link.path("agentId").asText(),Long.parseLong(link.path("configurationRevision").asText())));
        result.set("officialEvents",events(principal,id,"0"));
        // Data-plane evidence retains original run IDs/payloads which the CP projection omits.
        // Both logs remain owned by the official Service; this is a scoped read-through.
        var raw=official.runtimeRequest(principal,"GET","/api/sessions/"+link.path("officialRuntimeSessionId").asText()+"/events?after=0",null);
        for(var event:raw)if(event instanceof ObjectNode object && object.has("seq"))object.put("seq",event.path("seq").asText());
        result.set("runtimeEvents",raw);return result;
    }
    public java.io.InputStream stream(PlatformServer.Principal principal,String id,String after)throws Exception {
        if(after==null || !after.matches("[0-9]{1,18}"))throw new ConfigurationStore.Failure(400,"INVALID_CURSOR");
        return official.stream(principal,"/api/v1/sessions/"+officialId(session(principal,id))+"/events/stream?after="+after);
    }
    public JsonNode send(PlatformServer.Principal principal,String id,String key,String text) throws Exception {
        requireKey(key);if(text==null || text.isBlank() || text.length()>32768)throw new ConfigurationStore.Failure(400,"INVALID_MESSAGE");
        var link=session(principal,id);officialId(link);String hash=ConfigurationStore.hash(text);
        try(var connection=db.getConnection();var statement=connection.prepareStatement("INSERT INTO studio_v2_delivery VALUES (?,?,?,?,?,?,?,NULL)")){
            bind(statement,principal);statement.setString(4,id);statement.setString(5,key);statement.setString(6,hash);statement.setString(7,"dispatching");statement.executeUpdate();
        }catch(SQLException e){
            if(!Set.of("23000","23505").contains(e.getSQLState()))throw e;
            try(var connection=db.getConnection();var statement=connection.prepareStatement("SELECT * FROM studio_v2_delivery WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND request_key=?")){
                bind(statement,principal);statement.setString(4,id);statement.setString(5,key);
                try(var rows=statement.executeQuery()){
                    if(!rows.next() || !hash.equals(rows.getString("request_sha256")))throw new ConfigurationStore.Failure(409,"IDEMPOTENCY_CONFLICT");
                    if("acknowledged".equals(rows.getString("delivery_status")))return ConfigurationStore.JSON.readTree(rows.getString("receipt_json"));
                    if(!"not_dispatched".equals(rows.getString("delivery_status")))throw new ConfigurationStore.Failure(409,"DELIVERY_RESULT_UNKNOWN");
                    try(var claim=connection.prepareStatement("UPDATE studio_v2_delivery SET delivery_status='dispatching' WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND request_key=? AND delivery_status='not_dispatched'")) {
                        bind(claim,principal);claim.setString(4,id);claim.setString(5,key);if(claim.executeUpdate()!=1)throw new ConfigurationStore.Failure(409,"DELIVERY_RESULT_UNKNOWN");
                    }
                }
            }
        }
        long before=0;
        try {for(var event:runtimeEvents(principal,id,"0"))before=Math.max(before,event.path("seq").asLong());}
        catch(Exception e){
            try(var connection=db.getConnection();var statement=connection.prepareStatement("UPDATE studio_v2_delivery SET delivery_status='not_dispatched' WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND request_key=? AND delivery_status='dispatching'")) {bind(statement,principal);statement.setString(4,id);statement.setString(5,key);statement.executeUpdate();}
            throw new ConfigurationStore.Failure(503,"OFFICIAL_EVIDENCE_UNAVAILABLE");
        }
        ObjectNode metadata=ConfigurationStore.JSON.createObjectNode().put("requestKey",key).put("beforeSequence",Long.toString(before)).put("submittedAt",Instant.now().toString());
        try(var connection=db.getConnection();var statement=connection.prepareStatement("UPDATE studio_v2_delivery SET receipt_json=? WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND request_key=?")) {
            statement.setString(1,ConfigurationStore.JSON.writeValueAsString(Map.of("studio",metadata)));statement.setString(2,principal.tenantId());statement.setString(3,principal.workspaceId());statement.setString(4,principal.userId());statement.setString(5,id);statement.setString(6,key);statement.executeUpdate();
        }
        JsonNode receipt;
        try {receipt=official.request(principal,"POST","/api/v1/chats/"+link.path("officialChatId").asText()+"/turns",ConfigurationStore.JSON.valueToTree(Map.of("message",text)));}
        catch(Exception e){throw new ConfigurationStore.Failure(409,"DELIVERY_RESULT_UNKNOWN");}
        if(receipt instanceof ObjectNode object)object.set("studio",metadata);
        try(var connection=db.getConnection();var statement=connection.prepareStatement("UPDATE studio_v2_delivery SET delivery_status='acknowledged',receipt_json=? WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND request_key=?")){
            statement.setString(1,ConfigurationStore.JSON.writeValueAsString(receipt));statement.setString(2,principal.tenantId());statement.setString(3,principal.workspaceId());statement.setString(4,principal.userId());statement.setString(5,id);statement.setString(6,key);statement.executeUpdate();
        }
        return receipt;
    }
    public JsonNode cancel(PlatformServer.Principal principal,String id,String runId) throws Exception {
        if(runId==null || !runId.matches("[A-Za-z0-9_-]{1,128}"))throw new ConfigurationStore.Failure(400,"RUN_ID_REQUIRED");
        var link=session(principal,id);officialId(link);
        // This records delivery of one cancellation intent, not a second Run state machine.
        // An absent ACK cannot justify posting the interrupt again, even after process restart.
        String key="cancel:"+ConfigurationStore.hash(runId).substring(0,56),hash=ConfigurationStore.hash("user.interrupt:"+runId);
        try(var c=db.getConnection();var st=c.prepareStatement("INSERT INTO studio_v2_delivery VALUES (?,?,?,?,?,?,?,NULL)")){
            bind(st,principal);st.setString(4,id);st.setString(5,key);st.setString(6,hash);st.setString(7,"dispatching");st.executeUpdate();
        }catch(SQLException e){
            if(!Set.of("23000","23505").contains(e.getSQLState()))throw e;
            try(var c=db.getConnection();var st=c.prepareStatement("SELECT request_sha256,delivery_status,receipt_json FROM studio_v2_delivery WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND request_key=?")){
                bind(st,principal);st.setString(4,id);st.setString(5,key);try(var row=st.executeQuery()){
                    if(!row.next()||!hash.equals(row.getString("request_sha256")))throw new ConfigurationStore.Failure(409,"IDEMPOTENCY_CONFLICT");
                    if("acknowledged".equals(row.getString("delivery_status")))return ConfigurationStore.JSON.readTree(row.getString("receipt_json"));
                    throw new ConfigurationStore.Failure(409,"CANCEL_RESULT_UNKNOWN");
                }
            }
        }
        try {
            var receipt=official.runtimeRequest(principal,"POST","/api/sessions/"+link.path("officialRuntimeSessionId").asText()+"/events",ConfigurationStore.JSON.valueToTree(Map.of("events",List.of(Map.of("type","user.interrupt","payload",Map.of("run_id",runId))))));
            try(var c=db.getConnection();var st=c.prepareStatement("UPDATE studio_v2_delivery SET delivery_status='acknowledged',receipt_json=? WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND request_key=? AND delivery_status='dispatching'")){
                st.setString(1,ConfigurationStore.JSON.writeValueAsString(receipt));st.setString(2,principal.tenantId());st.setString(3,principal.workspaceId());st.setString(4,principal.userId());st.setString(5,id);st.setString(6,key);
                if(st.executeUpdate()!=1)throw new ConfigurationStore.Failure(409,"CANCEL_RESULT_UNKNOWN");
            }
            return receipt;
        }catch(Exception uncertain){throw new ConfigurationStore.Failure(409,"CANCEL_RESULT_UNKNOWN");}
    }
    private void requireGrantedScope(PlatformServer.Principal resource,PlatformServer.Principal runtime)throws Exception {
        if(resource==null||runtime==null||!resource.tenantId().equals(runtime.tenantId())||!resource.workspaceId().equals(runtime.workspaceId())||resource.userId().equals(runtime.userId()))
            throw new ConfigurationStore.Failure(403,"GRANTED_RUNTIME_SCOPE_INVALID");
        try{if(!UUID.fromString(runtime.userId()).toString().equals(runtime.userId()))throw new IllegalArgumentException();}
        catch(IllegalArgumentException invalid){throw new ConfigurationStore.Failure(403,"GRANTED_CONSUMER_ID_INVALID");}
        // Legacy static workspace mappings can collapse users into one official identity.
        if(!official.scope(runtime).path("dynamic").asBoolean())
            throw new ConfigurationStore.Failure(503,"GRANTED_RUNTIME_REQUIRES_ISOLATED_SCOPE");
    }
    private static String officialId(JsonNode session){if(session.path("officialSessionId").isNull())throw new ConfigurationStore.Failure(409,"SESSION_PROVISIONING_RESULT_UNKNOWN");return session.path("officialSessionId").asText();}
    private static void requireKey(String key){if(key==null || !key.matches("[A-Za-z0-9_-]{1,64}"))throw new ConfigurationStore.Failure(400,"IDEMPOTENCY_KEY_REQUIRED");}
    private static void bind(PreparedStatement statement,PlatformServer.Principal principal)throws SQLException{statement.setString(1,principal.tenantId());statement.setString(2,principal.workspaceId());statement.setString(3,principal.userId());}
}
