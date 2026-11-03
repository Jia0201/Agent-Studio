package io.agentstudio.platform;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** Transport to the complete official Service. There is no local Agent execution fallback. */
public final class OfficialServiceClient {
    private final URI base;
    private final String token;
    private final JsonNode scopes;
    private URI runtimeBase;
    private String internalToken;
    private String dynamicTenant;
    private final RuntimePreparationState.Cache<JsonNode> stagedDefinitions;
    private final RuntimePreparationState.Locks stageLocks=new RuntimePreparationState.Locks(128);
    private final RuntimePreparationState.Locks provisionLocks=new RuntimePreparationState.Locks(128);
    private final RuntimePreparationState.Cache<Boolean> provisioned;
    public OfficialServiceClient dynamicScopes(String tenant){if(tenant==null||!tenant.matches("[A-Za-z0-9_-]{1,128}"))throw new IllegalArgumentException("Invalid official tenant");dynamicTenant=tenant;return this;}
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    public OfficialServiceClient(URI base,String token) {
        this(base,token,ConfigurationStore.JSON.createArrayNode());
    }
    public OfficialServiceClient(URI base,String token,JsonNode scopes) {
        this(base,token,scopes,256);
    }
    OfficialServiceClient(URI base,String token,JsonNode scopes,int completedCacheCapacity) {
        if(!Set.of("127.0.0.1","localhost").contains(base.getHost()) || !base.getScheme().equals("http"))throw new IllegalArgumentException("The isolated integration requires an internal loopback Service");
        this.base=base;this.token=token;this.scopes=scopes;
        stagedDefinitions=new RuntimePreparationState.Cache<>(completedCacheCapacity);
        provisioned=new RuntimePreparationState.Cache<>(completedCacheCapacity);
    }
    public JsonNode scope(PlatformServer.Principal principal) throws Exception {
        for(var scope:scopes)if(principal.tenantId().equals(scope.path("tenantId").asText()) && principal.workspaceId().equals(scope.path("workspaceId").asText()) && (!scope.has("userId")||principal.userId().equals(scope.path("userId").asText()))) {
            for(String key:List.of("officialTenant","officialNamespace"))if(!scope.path(key).asText().matches("[A-Za-z0-9_-]{1,128}"))throw new IllegalArgumentException("Invalid official scope mapping");
            return scope;
        }
        if(dynamicTenant!=null){
            String namespace="studio-"+ConfigurationStore.hash(principal.tenantId()+"/"+principal.workspaceId()+"/"+principal.userId()).substring(0,48);
            return ConfigurationStore.JSON.createObjectNode().put("officialTenant",dynamicTenant).put("officialNamespace",namespace).put("dynamic",true);
        }
        throw new ConfigurationStore.Failure(403,"OFFICIAL_SCOPE_NOT_PROVISIONED");
    }
    public OfficialServiceClient runtime(URI runtimeBase,String internalToken){
        if(!Set.of("127.0.0.1","localhost").contains(runtimeBase.getHost()) || !"http".equals(runtimeBase.getScheme()) || internalToken.length()<32)throw new IllegalArgumentException("Invalid internal official runtime configuration");
        this.runtimeBase=runtimeBase;this.internalToken=internalToken;return this;
    }
    public JsonNode runtimeRequest(PlatformServer.Principal principal,String method,String path,JsonNode body)throws Exception {
        if(runtimeBase==null)throw new ConfigurationStore.Failure(503,"OFFICIAL_EVIDENCE_NOT_CONFIGURED");
        var scope=scope(principal);
        // Trusted service-to-service identity, derived only after platform session ownership checks.
        // Never forwarded from a browser/user-supplied identity header.
        var request=HttpRequest.newBuilder(runtimeBase.resolve(path)).timeout(Duration.ofSeconds(30)).header("Content-Type","application/json").header("X-Builder-Internal-Token",internalToken).header("X-Builder-Internal-User","namespace:"+scope.path("officialTenant").asText()+":"+scope.path("officialNamespace").asText()).method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofByteArray(ConfigurationStore.JSON.writeValueAsBytes(body))).build();
        long started=System.nanoTime();int status=0;
        try {
            var response=http.send(request,HttpResponse.BodyHandlers.ofByteArray());status=response.statusCode();
            if(status<200 || status>=300)throw new ConfigurationStore.Failure(502,"OFFICIAL_RUNTIME_HTTP_"+status);
            return ConfigurationStore.JSON.readTree(response.body());
        } finally { observation("runtime",method,path,status,started); }
    }
    public JsonNode request(PlatformServer.Principal principal,String method,String path,JsonNode body) throws Exception {
        var scope=scope(principal);
        provision(scope);
        if(method.equals("POST")&&path.equals("/api/v1/agents")&&body!=null){
            var copied=(com.fasterxml.jackson.databind.node.ObjectNode)body.deepCopy();
            var definition=(com.fasterxml.jackson.databind.node.ObjectNode)copied.path("definition");
            if(definition.has("_studioMemorySnapshot"))throw new ConfigurationStore.Failure(422,"MEMORY_PROJECTION_REQUIRED");
            // Official resource IDs belong to their namespace. Never reuse another tenant's environment/vault.
            if(scope.path("dynamic").asBoolean()){definition.remove("defaultEnvironmentId");definition.putArray("defaultVaultIds");}
            if(!definition.path("definitionFiles").isEmpty())copied.set("definition",stageDefinition(principal,definition));body=copied;
        }
        return request(method,path+(path.contains("?")?"&":"?")+"tenant="+scope.path("officialTenant").asText()+"&namespace="+scope.path("officialNamespace").asText(),body);
    }
    /** Official CP workspaces are the source of published definitionFiles; unknown create fields are ignored. */
    private JsonNode stageDefinition(PlatformServer.Principal principal,JsonNode definition)throws Exception {
        SkillRuntimeFiles.definitionBudget(definition);
        var validatedFiles=definition.path("definitionFiles").fields();
        while(validatedFiles.hasNext()){
            var file=validatedFiles.next();
            if(!file.getValue().isTextual())throw new ConfigurationStore.Failure(422,"SKILL_FILE_NOT_AUTHORIZED");
            if(file.getKey().equals(OfficialMemoryProjection.FILE)){
                JsonNode manifest;
                try{manifest=ConfigurationStore.JSON.readTree(file.getValue().asText());}
                catch(Exception invalid){throw new ConfigurationStore.Failure(422,"MEMORY_MANIFEST_INVALID");}
                OfficialMemoryProjection.validateManifest(manifest,definition.path("defaultMemoryStoreIds"));
            }else if(!file.getKey().equals(CompiledTeamDefinition.FILE)){
                if(!file.getKey().matches("skills/[A-Za-z][A-Za-z0-9_-]{0,79}/.+"))throw new ConfigurationStore.Failure(422,"SKILL_FILE_NOT_AUTHORIZED");
                String relative=file.getKey().substring(file.getKey().indexOf('/',7)+1);
                try{SkillRuntimeFiles.path(file.getKey().split("/",3)[1]);SkillRuntimeFiles.path(relative);}catch(Exception invalid){throw new ConfigurationStore.Failure(422,"SKILL_FILE_NOT_AUTHORIZED");}
            }
        }
        var scope=scope(principal);String key=ConfigurationStore.hash(scope.toString()+"/"+definition.toString());
        synchronized(stageLocks.forKey(key)) {
        var cached=stagedDefinitions.get(key);if(cached!=null)return cached;
        var input=ConfigurationStore.JSON.createObjectNode().put("name",definition.path("name").asText());
        for(String field:List.of("tools","mcpServers","skills"))input.set(field,definition.path(field));
        var workspace=request(principal,"POST","/api/workspaces",input);String id=workspace.path("id").asText();
        if(!id.matches("[A-Za-z0-9_-]{1,128}"))throw new ConfigurationStore.Failure(502,"OFFICIAL_WORKSPACE_ID_MISSING");
        String path="/api/workspaces/"+id;
        request(principal,"PUT",path+"/file",ConfigurationStore.JSON.createObjectNode().put("path","AGENTS.md").put("content",definition.path("system").asText()));
        var files=definition.path("definitionFiles").fields();
        while(files.hasNext()){
            var file=files.next();
            request(principal,"PUT",path+"/file",ConfigurationStore.JSON.createObjectNode().put("path",file.getKey()).put("content",file.getValue().asText()));
        }
        var published=request(principal,"POST",path+"/publish",ConfigurationStore.JSON.createObjectNode());
        if(published.path("version").asInt()<1||published.path("digest").asText().isBlank())throw new ConfigurationStore.Failure(502,"OFFICIAL_WORKSPACE_PUBLICATION_INVALID");
        var result=(com.fasterxml.jackson.databind.node.ObjectNode)definition.deepCopy();result.remove("definitionFiles");result.put("workspaceId",id);
        result.putObject("workspaceBinding").put("version",published.path("version").asInt()).put("digest",published.path("digest").asText()).putArray("overrides");
        stagedDefinitions.put(key,result);return result;
        }
    }
    private void provision(JsonNode scope)throws Exception {
        if(!scope.path("dynamic").asBoolean())return;
        String namespace=scope.path("officialNamespace").asText();
        synchronized(provisionLocks.forKey(namespace)) {
        if(Boolean.TRUE.equals(provisioned.get(namespace)))return;
        try{request("GET","/api/v1/namespaces/"+namespace,null);}
        catch(ConfigurationStore.Failure missing){
            if(!missing.getMessage().equals("OFFICIAL_SERVICE_HTTP_404"))throw missing;
            try{request("POST","/api/v1/namespaces",ConfigurationStore.JSON.createObjectNode().put("name",namespace).put("displayName","Agent Studio"));}
            catch(ConfigurationStore.Failure concurrent){if(!concurrent.getMessage().equals("OFFICIAL_SERVICE_HTTP_409"))throw concurrent;request("GET","/api/v1/namespaces/"+namespace,null);}
        }
        provisioned.put(namespace,true);
        }
    }
    public java.io.InputStream stream(PlatformServer.Principal principal,String path) throws Exception {
        var scope=scope(principal);
        var request=HttpRequest.newBuilder(base.resolve(path+"&tenant="+scope.path("officialTenant").asText()+"&namespace="+scope.path("officialNamespace").asText())).timeout(Duration.ofSeconds(30)).header("Authorization","Bearer "+token).header("Accept","text/event-stream").GET().build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
        if(response.statusCode()!=200){response.body().close();throw new ConfigurationStore.Failure(502,"OFFICIAL_EVENT_STREAM_UNAVAILABLE");}
        return response.body();
    }
    public JsonNode request(String method,String path,JsonNode body) throws Exception {
        var builder=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(75)).header("Authorization","Bearer "+token).header("Content-Type","application/json");
        long started=System.nanoTime();int status=0;
        try {
            var response=http.send(builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofByteArray(ConfigurationStore.JSON.writeValueAsBytes(body))).build(),HttpResponse.BodyHandlers.ofByteArray());status=response.statusCode();
            if(status<200 || status>=300)throw new ConfigurationStore.Failure(status==409?409:502,"OFFICIAL_SERVICE_HTTP_"+status);
            return ConfigurationStore.JSON.readTree(response.body());
        } finally { observation("control",method,path,status,started); }
    }
    int stagedDefinitionCacheSize(){return stagedDefinitions.size();}
    int provisionedNamespaceCacheSize(){return provisioned.size();}
    private static void observation(String component,String method,String path,int status,long started) {
        // No headers, credentials, query strings, prompt or response bodies in operational logs.
        String route=path.split("\\?",2)[0].replaceAll("[^A-Za-z0-9/_-]","_");
        System.out.println("official_request component="+component+" method="+method+" path="+route+" status="+status+" durationMs="+(System.nanoTime()-started)/1_000_000);
    }

}
