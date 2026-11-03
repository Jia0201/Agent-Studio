package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import io.minio.*;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Private immutable package archive. This API never executes uploaded code. */
final class SkillPackagesApi {
    private static final io.agentstudio.contracts.ContractValidator CONTRACT=new io.agentstudio.contracts.ContractValidator("legacy-skill-package.schema.json");
    interface Blobs {void put(String key,byte[] bytes)throws Exception;byte[] get(String key)throws Exception;}
    final Resources resources;final Blobs blobs;final List<JsonNode> approved;
    SkillPackagesApi(Resources resources,Blobs blobs,List<JsonNode> approvedPolicies){this.resources=resources;this.blobs=blobs;var copy=new ArrayList<JsonNode>();var ids=new HashSet<String>();for(var policy:approvedPolicies){validatePolicy(policy);if(!ids.add(policy.path("id").asText()))throw new IllegalArgumentException("Duplicate sandbox policy");copy.add(policy.deepCopy());}approved=List.copyOf(copy);}
    static Blobs minio(String endpoint,String user,String password,String bucket){
        var client=MinioClient.builder().endpoint(endpoint).credentials(user,password).region("us-east-1").httpClient(new okhttp3.OkHttpClient.Builder().connectTimeout(5,TimeUnit.SECONDS).callTimeout(20,TimeUnit.SECONDS).retryOnConnectionFailure(false).build()).build();
        return new Blobs(){public void put(String key,byte[] bytes)throws Exception{client.putObject(PutObjectArgs.builder().bucket(bucket).object(key).stream(new ByteArrayInputStream(bytes),bytes.length,-1).contentType("application/json").build());}public byte[] get(String key)throws Exception{try(var in=client.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())){byte[] bytes=in.readNBytes(3_200_001);if(bytes.length>3_200_000)throw fail(409,"SKILL_PACKAGE_SIZE_MISMATCH");return bytes;}}};
    }
    static void validatePolicy(JsonNode p){
        fields(p,"id","tenantId","workspaceId","name","image","network","timeoutSeconds","maxOutputBytes");for(String k:List.of("id","tenantId","workspaceId"))LegacyDefinitions.uuid(required(p,k,64));required(p,"name",120);
        if(!required(p,"image",300).matches("[a-zA-Z0-9./:_-]+@sha256:[a-f0-9]{64}"))throw fail(400,"INVALID_SANDBOX_IMAGE");
        limit(p,"timeoutSeconds",1,300);limit(p,"maxOutputBytes",1024,1048576);var n=p.path("network");fields(n,"versionId","mode","allowedHosts","maxRequests","maxResponseBytes");LegacyDefinitions.uuid(required(n,"versionId",64));String mode=required(n,"mode",32);if(!Set.of("deny","approved_https").contains(mode)||!n.path("allowedHosts").isArray()||n.path("allowedHosts").size()>32)throw fail(400,"INVALID_SANDBOX_NETWORK");var hosts=new HashSet<String>();for(var host:n.path("allowedHosts"))if(!host.isTextual()||host.asText().length()>253||!host.asText().matches("(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,63}")||!hosts.add(host.asText()))throw fail(400,"INVALID_SANDBOX_HOST");if(mode.equals("deny")&&!hosts.isEmpty())throw fail(400,"INVALID_SANDBOX_NETWORK");limit(n,"maxRequests",0,32);limit(n,"maxResponseBytes",1,1048576);
    }
    private static void limit(JsonNode n,String key,long min,long max){if(!n.path(key).isIntegralNumber()||!n.path(key).canConvertToLong()||n.path(key).asLong()<min||n.path(key).asLong()>max)throw fail(400,"INVALID_SANDBOX_LIMIT");}
    private void access(java.sql.Connection c,Accounts.Actor a)throws Exception{var current=one(c,Accounts.CONTEXT+" AND u.id=? AND s.id=?",a.userId(),a.spaceId());if(current==null||!text(current,"tenant_id").equals(a.tenantId()))throw fail(403,"WORKSPACE_FORBIDDEN");}
    Object policies(Accounts.Actor a)throws Exception{resources.db.read(c->{access(c,a);return null;});var items=new ArrayList<JsonNode>();for(var p:approved)if(p.path("tenantId").asText().equals(a.tenantId())&&p.path("workspaceId").asText().equals(a.spaceId())){var visible=(ObjectNode)p.deepCopy();visible.remove(List.of("tenantId","workspaceId"));items.add(visible);}return Map.of("items",items,"status",items.isEmpty()?"not_configured":"configured","runtimeStatus","not_verified");}
    private JsonNode policy(Accounts.Actor a,String id){for(var p:approved)if(p.path("id").asText().equals(id)&&p.path("tenantId").asText().equals(a.tenantId())&&p.path("workspaceId").asText().equals(a.spaceId()))return p;throw fail(409,"SANDBOX_POLICY_NOT_APPROVED");}
    static String digest(byte[] bytes)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
    static void path(String value){if(value.isEmpty()||value.length()>240||value.indexOf('\\')>=0||value.chars().anyMatch(c->c<32||c==127))throw fail(400,"SKILL_PATH_INVALID");for(String part:value.split("/",-1))if(part.isEmpty()||part.startsWith(".")||part.contains(":"))throw fail(400,"SKILL_PATH_INVALID");}
    static String packageHash(JsonNode files)throws Exception{var sorted=new TreeMap<String,String>();for(var file:files)sorted.put(file.path("path").asText(),file.path("sha256").asText());var manifest=ConfigurationStore.JSON.createArrayNode();for(var entry:sorted.entrySet())manifest.addObject().put("path",entry.getKey()).put("sha256",entry.getValue());return digest(ConfigurationStore.JSON.writeValueAsBytes(manifest));}
    static void validate(JsonNode input)throws Exception{
        if(!CONTRACT.valid(input))throw fail(400,"INVALID_SKILL_PACKAGE");
        fields(input,"idempotencyKey","name","description","instructions","policyVersionId","entrypoint","files","packageHash");LegacyDefinitions.uuid(required(input,"idempotencyKey",64));LegacyDefinitions.uuid(required(input,"policyVersionId",64));if(!required(input,"name",80).matches("[a-zA-Z][a-zA-Z0-9_-]{0,79}"))throw fail(400,"INVALID_SKILL_NAME");
        if(!input.path("description").isTextual()||input.path("description").asText().length()>500)throw fail(400,"INVALID_SKILL_DESCRIPTION");String instructions=secret(input,"instructions",50000),entrypoint=required(input,"entrypoint",240);path(entrypoint);if(!entrypoint.endsWith(".py"))throw fail(400,"INVALID_SKILL_ENTRYPOINT");if(!input.path("packageHash").asText().matches("[a-f0-9]{64}"))throw fail(400,"SKILL_PACKAGE_INVALID");
        var files=input.path("files");if(!files.isArray()||files.isEmpty()||files.size()>128)throw fail(400,"SKILL_PACKAGE_INVALID");var paths=new HashSet<String>();long total=0;byte[] skill=null;
        for(var file:files){fields(file,"path","sha256","contentBase64");String path=required(file,"path",240);path(path);if(!path.equals(file.path("path").asText()))throw fail(400,"SKILL_PATH_INVALID");if(!paths.add(path))throw fail(400,"SKILL_PATH_DUPLICATE");if(!file.path("sha256").asText().matches("[a-f0-9]{64}")||!file.path("contentBase64").isTextual()||file.path("contentBase64").asText().length()>1400000)throw fail(400,"SKILL_FILE_INVALID");byte[] bytes;try{bytes=Base64.getDecoder().decode(file.path("contentBase64").asText());}catch(IllegalArgumentException bad){throw fail(400,"SKILL_FILE_INVALID");}if(bytes.length>1048576||!Base64.getEncoder().encodeToString(bytes).equals(file.path("contentBase64").asText())||!digest(bytes).equals(file.path("sha256").asText()))throw fail(400,"SKILL_FILE_INVALID");total+=bytes.length;if(path.equals("SKILL.md"))skill=bytes;}
        if(total>2097152||skill==null||!paths.contains(entrypoint)||!packageHash(files).equals(input.path("packageHash").asText()))throw fail(400,"SKILL_PACKAGE_INVALID");
        if(!Arrays.equals(instructions.getBytes(StandardCharsets.UTF_8),skill))throw fail(400,"SKILL_INSTRUCTIONS_MISMATCH");
        for(String path:paths){int slash=path.indexOf('/');while(slash>=0){if(paths.contains(path.substring(0,slash)))throw fail(400,"SKILL_PATH_CONFLICT");slash=path.indexOf('/',slash+1);}}
    }
    private static String objectKey(Accounts.Actor a,String hash){return "skills/"+a.tenantId()+"/"+a.spaceId()+"/"+a.userId()+"/"+hash+".json";}
    private JsonNode replay(java.sql.Connection c,Accounts.Actor a,String scope,String key,String hash)throws Exception{var prior=one(c,"SELECT digest,response_json FROM studio_v2_business_request WHERE actor_id=? AND scope_id=? AND request_key=?",a.userId(),scope,key);if(prior==null)return null;if(!text(prior,"digest").equals(hash))throw fail(409,"IDEMPOTENCY_CONFLICT");return ConfigurationStore.JSON.readTree(text(prior,"response_json"));}
    JsonNode create(Accounts.Actor a,JsonNode input)throws Exception{
        validate(input);String key=input.path("idempotencyKey").asText(),hash=digest(ConfigurationStore.JSON.writeValueAsBytes(input)),scope=Passwords.digest(a.tenantId()+":"+a.spaceId()+":skill-package");
        JsonNode prior=resources.db.read(c->{access(c,a);return replay(c,a,scope,key,hash);});if(prior!=null)return prior;policy(a,input.path("policyVersionId").asText());if(blobs==null)throw fail(503,"SKILL_STORAGE_NOT_CONFIGURED");
        String object=objectKey(a,input.path("packageHash").asText());var ordered=new TreeMap<String,JsonNode>();for(var file:input.path("files"))ordered.put(file.path("path").asText(),file);var archivedFiles=ConfigurationStore.JSON.createArrayNode();for(var file:ordered.values()){var entry=archivedFiles.addObject();for(String field:List.of("path","sha256","contentBase64"))entry.set(field,file.get(field));}byte[] bytes=ConfigurationStore.JSON.writeValueAsBytes(archivedFiles);
        // No database connection is held during remote object I/O. Unknown writes are not
        // replayed here; an explicit same-key submission can reconcile immutable content.
        try{blobs.put(object,bytes);if(!MessageDigest.isEqual(bytes,blobs.get(object)))throw fail(409,"SKILL_ARCHIVE_MISMATCH");}catch(ConfigurationStore.Failure e){throw e;}catch(Exception e){throw fail(503,"SKILL_ARCHIVE_UNAVAILABLE");}
        return resources.db.tx(c->{resources.writeContext(c,a);access(c,a);var old=replay(c,a,scope,key,hash);if(old!=null)return old;policy(a,input.path("policyVersionId").asText());var manifest=ConfigurationStore.JSON.createObjectNode();for(String f:List.of("name","description","instructions","policyVersionId","entrypoint","packageHash"))manifest.set(f,input.get(f));manifest.put("executionMode","sandbox").put("scriptsDeclared",true);
            var body=ConfigurationStore.JSON.createObjectNode().put("type","skill").put("name",input.path("name").asText()).put("executionMode","sandbox").put("scriptsDeclared",true).put("readOnly",false).put("status","ready");body.set("manifest",manifest);var saved=resources.save(c,a,"agent-resource",null,body,null);var response=ConfigurationStore.JSON.createObjectNode().put("id",saved.path("id").asText()).put("versionId",saved.path("versionId").asText()).put("packageHash",input.path("packageHash").asText()).put("status","ready");update(c,"INSERT INTO studio_v2_business_request VALUES (?,?,?,?,?)",a.userId(),scope,key,hash,json(response));return response;});
    }
    JsonNode get(Accounts.Actor a,String versionId)throws Exception{
        LegacyDefinitions.uuid(versionId);var fixed=resources.db.read(c->{access(c,a);var row=one(c,"SELECT r.id,v.revision,v.body_json,v.content_hash FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id WHERE v.id=? AND r.kind='agent-resource' AND r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.deleted=FALSE",versionId,a.tenantId(),a.spaceId(),a.userId());if(row==null)throw fail(404,"RESOURCE_NOT_FOUND");if(!Passwords.digest(text(row,"body_json")).equals(text(row,"content_hash")))throw fail(409,"SKILL_RESOURCE_HASH_MISMATCH");return resources.get(c,a,"agent-resource",text(row,"id"),number(row,"revision"),false);});
        var m=fixed.path("manifest");if(!fixed.path("type").asText().equals("skill")||!m.path("executionMode").asText().equals("sandbox")||!m.path("packageHash").asText().matches("[a-f0-9]{64}"))throw fail(404,"SKILL_PACKAGE_NOT_FOUND");if(blobs==null)throw fail(503,"SKILL_STORAGE_NOT_CONFIGURED");byte[] archived;try{archived=blobs.get(objectKey(a,m.path("packageHash").asText()));}catch(Exception e){throw fail(503,"SKILL_ARCHIVE_UNAVAILABLE");}
        if(archived.length>3200000)throw fail(409,"SKILL_PACKAGE_SIZE_MISMATCH");JsonNode files;try{files=ConfigurationStore.JSON.readTree(archived);}catch(Exception e){throw fail(409,"SKILL_ARCHIVE_CORRUPT");}
        var checked=(ObjectNode)m.deepCopy();checked.remove(List.of("executionMode","scriptsDeclared"));checked.put("idempotencyKey",versionId);checked.set("files",files);validate(checked);
        var result=(ObjectNode)m.deepCopy();result.put("id",fixed.path("id").asText()).put("versionId",versionId).put("revision",fixed.path("revision").asLong()).put("contentHash",fixed.path("contentHash").asText());result.set("files",files);return result;
    }
    AccountApi.Result handle(HttpExchange x,Accounts.Actor a)throws Exception{String path=x.getRequestURI().getPath(),method=x.getRequestMethod();
        if(path.equals("/api/agent-sandbox/policies")&&method.equals("GET"))return AccountApi.ok(policies(a));
        if(path.equals("/api/agent-skill-packages")&&method.equals("POST"))return new AccountApi.Result(201,create(a,PlatformServer.body(x,3200000)));
        if(path.matches("/api/agent-skill-packages/[^/]+")&&method.equals("GET")){x.getResponseHeaders().set("Cache-Control","private, no-store");return AccountApi.ok(get(a,path.substring(path.lastIndexOf('/')+1)));}return null;
    }
}
