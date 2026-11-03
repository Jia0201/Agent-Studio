package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import io.agentstudio.contracts.ContractValidator;
import java.sql.Connection;
import java.util.*;

/** Private, versioned presentation/template documents. Sample data never creates execution evidence. */
final class DesignDocumentsApi {
 static final Map<String,String> KINDS=Map.of("result_card","result-card","application_template","application-template");
 final Resources resources;final ConfigurationStore store;
 final ContractValidator card=new ContractValidator("legacy-result-card.schema.json"),template=new ContractValidator("legacy-application-template.schema.json");
 DesignDocumentsApi(Resources resources,ConfigurationStore store){this.resources=resources;this.store=store;}
 AccountApi.Result handle(HttpExchange x,Accounts.Actor a)throws Exception{
  String path=x.getRequestURI().getPath().substring(4),method=x.getRequestMethod(),key=x.getRequestHeaders().getFirst("Idempotency-Key");
  if(path.equals("/studio/design-documents")){
   if(method.equals("GET")){String kind=AccountApi.query(x.getRequestURI().getRawQuery()).getOrDefault("kind","mobile_home");return KINDS.containsKey(kind)?AccountApi.ok(list(a,kind)):null;}
   if(method.equals("POST")){var doc=PlatformServer.body(x);if(!KINDS.containsKey(doc.path("kind").asText())){x.setStreams(new java.io.ByteArrayInputStream(ConfigurationStore.JSON.writeValueAsBytes(doc)),null);return null;}return new AccountApi.Result(201,save(a,null,null,key,doc));}
  }
  String[] p=path.split("/");if(p.length<4||!p[1].equals("studio")||!p[2].equals("design-documents"))return null;
  String id=LegacyDefinitions.uuid(p[3]),kind=kind(a,id);if(kind==null)return null;
  if(p.length==4&&method.equals("GET"))return AccountApi.ok(get(a,id));
  if(p.length==4&&method.equals("PATCH"))return AccountApi.ok(save(a,id,AgentApplicationsApi.revision(x.getRequestHeaders().getFirst("If-Match")),key,PlatformServer.body(x)));
  if(p.length==5&&p[4].equals("versions")&&method.equals("GET"))return AccountApi.ok(versions(a,id));
  if(p.length==5&&p[4].equals("publish")&&method.equals("POST"))return AccountApi.ok(publish(a,id,key,PlatformServer.body(x)));
  if(p.length==5&&p[4].equals("use-template")&&method.equals("POST"))return new AccountApi.Result(201,useTemplate(a,id,key,PlatformServer.body(x)));
  return null;
 }
 String kind(Accounts.Actor a,String id)throws Exception{return resources.db.read(c->{var row=one(c,"SELECT kind FROM studio_v2_resource WHERE id=? AND tenant_id=? AND space_id=? AND owner_id=? AND deleted=FALSE",id,a.tenantId(),a.spaceId(),a.userId());String value=text(row,"kind");return KINDS.containsValue(value)?value:null;});}
 static String resourceKind(JsonNode doc){String result=KINDS.get(doc.path("kind").asText());if(result==null)throw fail(400,"INVALID_DESIGN_DOCUMENT_KIND");return result;}
 interface Mutation{JsonNode run(Connection c)throws Exception;}
 JsonNode once(Accounts.Actor a,String scope,String key,JsonNode input,Mutation action)throws Exception{
  requestKey(key);String scopeKey=Passwords.digest(a.tenantId()+":"+a.spaceId()+":"+scope),digest=Passwords.digest(json(input));
  return resources.db.tx(c->{resources.writeContext(c,a);var old=one(c,"SELECT digest,response_json FROM studio_v2_business_request WHERE actor_id=? AND scope_id=? AND request_key=?",a.userId(),scopeKey,key);if(old!=null){if(!text(old,"digest").equals(digest))throw fail(409,"IDEMPOTENCY_CONFLICT");return ConfigurationStore.JSON.readTree(text(old,"response_json"));}var result=action.run(c);update(c,"INSERT INTO studio_v2_business_request VALUES (?,?,?,?,?)",a.userId(),scopeKey,key,digest,json(result));return result;});
 }
 static void requestKey(String key){if(key==null||!key.matches("[A-Za-z0-9._:-]{1,120}"))throw fail(400,"IDEMPOTENCY_KEY_REQUIRED");}
 static void trim(ObjectNode body,String...fields){for(String field:fields)if(body.path(field).isTextual())body.put(field,body.path(field).asText().trim());}
 JsonNode validate(JsonNode input){
  if(!input.isObject())throw fail(400,"INVALID_DESIGN_DOCUMENT");var doc=(ObjectNode)input.deepCopy();trim(doc,"name","cardId","goal");String kind=resourceKind(doc);
  if(kind.equals("result-card")){
   for(var field:doc.path("fields"))if(field.isObject())trim((ObjectNode)field,"label");
   if(!card.valid(doc))throw fail(400,"INVALID_RESULT_CARD");
   for(var field:doc.path("fields"))for(String segment:field.path("path").asText().split("\\."))if(Set.of("__proto__","prototype","constructor").contains(segment))throw fail(400,"INVALID_CARD_DATA_PATH");
   try{if(json(doc.path("sampleData")).getBytes(java.nio.charset.StandardCharsets.UTF_8).length>32768)throw fail(400,"CARD_SAMPLE_TOO_LARGE");}catch(ConfigurationStore.Failure e){throw e;}catch(Exception e){throw fail(400,"INVALID_CARD_SAMPLE");}
  }else{
   for(var member:doc.at("/definition/members"))if(member.isObject())trim((ObjectNode)member,"name","role");
   if(!template.valid(doc))throw fail(400,"INVALID_APPLICATION_TEMPLATE");var definition=doc.path("definition");boolean single=definition.path("kind").asText().equals("single");if(single!=definition.path("templateKey").asText().equals("single")||single&&definition.path("members").size()!=1)throw fail(400,"INVALID_TEAM_MODE");
   if(definition.at("/icon/kind").asText().equals("upload"))throw fail(400,"TEMPLATE_PRIVATE_BINDING");Set<String> keys=new HashSet<>();for(var m:definition.path("members"))if(!keys.add(m.path("key").asText()))throw fail(400,"DUPLICATE_MEMBER_KEY");
   int index=0;for(var m:definition.path("members")){
    if(m.hasNonNull("deploymentId")||m.at("/icon/kind").asText().equals("upload"))throw fail(400,"TEMPLATE_PRIVATE_BINDING");for(String field:List.of("skillVersionIds","mcpConnectionIds","memoryResourceIds","toolIds"))if(!m.path(field).isMissingNode()&&!m.path(field).isEmpty())throw fail(400,"TEMPLATE_PRIVATE_BINDING");
    if(m.path("parameterSettings").has("system"))throw fail(400,"MEMBER_SYSTEM_PROMPT_ONLY");
    if(m.has("contextPolicy")&&m.at("/contextPolicy/reserveRatio").asDouble()>=m.at("/contextPolicy/triggerRatio").asDouble())throw fail(400,"INVALID_CONTEXT_POLICY");
    var targets=new HashSet<String>();for(var target:m.path("allowTargets"))if(!targets.add(target.asText())||target.asText().equals(m.path("key").asText())||!keys.contains(target.asText()))throw fail(400,"INVALID_DELEGATION_TARGET");
    if(!targets.isEmpty()&&(!definition.path("templateKey").asText().equals("supervisor")||index!=0))throw fail(400,"INVALID_DELEGATION_OWNER");index++;
   }
  }return doc;
 }
 void cardIdAvailable(Connection c,Accounts.Actor a,JsonNode doc,String self)throws Exception{
  if(!doc.path("kind").asText().equals("result_card")||!doc.has("cardId"))return;String wanted=doc.path("cardId").asText();
  for(var row:rows(c,"SELECT r.id,v.body_json,p.body_json AS published_json FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=r.revision LEFT JOIN studio_v2_resource_version p ON p.resource_id=r.id AND p.id=JSON_VALUE(v.body_json,'$.publishedVersionId') WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.kind='result-card' AND r.deleted=FALSE",a.tenantId(),a.spaceId(),a.userId())){
   String id=text(row,"id");if(id.equals(self))continue;for(String field:List.of("body_json","published_json")){String json=text(row,field);if(json.isEmpty())continue;var other=ConfigurationStore.JSON.readTree(json).path("document");if(other.path("cardId").asText(id).equals(wanted))throw fail(409,"CARD_ID_CONFLICT");}
  }
 }
 ObjectNode record(JsonNode resource){var out=ConfigurationStore.JSON.createObjectNode();for(String field:List.of("id","revision","versionId","document","publishedVersionId"))if(resource.has(field))out.set(field,resource.get(field));if(!out.has("publishedVersionId"))out.putNull("publishedVersionId");out.put("resourceId",resource.path("id").asText()).put("createdAt",resource.path("updatedAt").asText(resource.path("createdAt").asText()));return out;}
 JsonNode current(Connection c,Accounts.Actor a,String id,boolean lock)throws Exception{
  var r=one(c,"SELECT kind FROM studio_v2_resource WHERE id=? AND tenant_id=? AND space_id=? AND owner_id=? AND deleted=FALSE",id,a.tenantId(),a.spaceId(),a.userId());String kind=text(r,"kind");if(!KINDS.containsValue(kind))throw fail(404,"DESIGN_DOCUMENT_NOT_FOUND");return resources.get(c,a,kind,id,null,lock);
 }
 JsonNode get(Accounts.Actor a,String id)throws Exception{return resources.db.read(c->record(current(c,a,id,false)));}
 Object list(Accounts.Actor a,String kind)throws Exception{String resource=KINDS.get(kind);if(resource==null)throw fail(400,"INVALID_DESIGN_DOCUMENT_KIND");var items=new ArrayList<JsonNode>();for(var value:resources.list(a,resource))items.add(record(value));return Map.of("items",items);}
 Object versions(Accounts.Actor a,String id)throws Exception{return resources.db.read(c->{var current=current(c,a,id,false);var items=new ArrayList<JsonNode>();for(var row:rows(c,"SELECT id,revision,body_json,created_at FROM studio_v2_resource_version WHERE resource_id=? ORDER BY revision DESC",id)){var doc=(ObjectNode)ConfigurationStore.JSON.readTree(text(row,"body_json"));doc.put("id",text(row,"id")).put("resourceId",id).put("versionId",text(row,"id")).put("revision",number(row,"revision")).put("createdAt",java.time.Instant.ofEpochMilli(number(row,"created_at")).toString());doc.set("publishedVersionId",current.path("publishedVersionId").isMissingNode()?com.fasterxml.jackson.databind.node.NullNode.instance:current.path("publishedVersionId"));items.add(doc);}return Map.of("items",items);});}
 JsonNode save(Accounts.Actor a,String id,Long revision,String key,JsonNode input)throws Exception{
  var doc=validate(input);String kind=resourceKind(doc);if(id!=null&&(revision==null||revision<1))throw fail(400,"EXPECTED_REVISION_REQUIRED");
  return once(a,"design-save:"+Objects.toString(id,"new"),key,node(Map.of("expectedRevision",revision==null?0:revision,"document",doc)),c->{JsonNode previous=id==null?null:current(c,a,id,true);if(previous!=null&&!resourceKind(previous.path("document")).equals(kind))throw fail(409,"DESIGN_DOCUMENT_KIND_IMMUTABLE");cardIdAvailable(c,a,doc,id);var body=ConfigurationStore.JSON.createObjectNode().put("name",doc.path("name").asText()).put("description",doc.path("description").asText());body.set("document",doc);body.set("publishedVersionId",previous==null||previous.path("publishedVersionId").isMissingNode()?com.fasterxml.jackson.databind.node.NullNode.instance:previous.path("publishedVersionId"));return record(resources.save(c,a,kind,id,body,revision));});
 }
 JsonNode publish(Accounts.Actor a,String id,String key,JsonNode input)throws Exception{
  fields(input,"versionId","expectedRevision");String version=LegacyDefinitions.uuid(required(input,"versionId",64));if(!input.path("expectedRevision").isIntegralNumber()||input.path("expectedRevision").asLong()<1)throw fail(400,"EXPECTED_REVISION_REQUIRED");
  return once(a,"design-publish:"+id,key,input,c->{var current=current(c,a,id,true);if(current.path("revision").asLong()!=input.path("expectedRevision").asLong())throw fail(409,"RESOURCE_VERSION_CONFLICT");if(!current.at("/document/kind").asText().equals("result_card"))throw fail(400,"DOCUMENT_PUBLICATION_NOT_SUPPORTED");var row=one(c,"SELECT body_json FROM studio_v2_resource_version WHERE resource_id=? AND id=?",id,version);if(row==null)throw fail(404,"DESIGN_DOCUMENT_VERSION_NOT_FOUND");var selected=validate(ConfigurationStore.JSON.readTree(text(row,"body_json")).path("document"));cardIdAvailable(c,a,selected,id);var wrapper=ConfigurationStore.JSON.createObjectNode().put("name",current.path("name").asText()).put("description",current.path("description").asText()).put("publishedVersionId",version);wrapper.set("document",current.path("document"));return record(resources.save(c,a,"result-card",id,wrapper,current.path("revision").asLong()));});
 }
 JsonNode useTemplate(Accounts.Actor a,String id,String requestKey,JsonNode input)throws Exception{
  requestKey(requestKey);fields(input,"versionId","name");String version=LegacyDefinitions.uuid(required(input,"versionId",64)),name=required(input,"name",80);
  var saved=resources.db.read(c->{var current=current(c,a,id,false);if(!current.at("/document/kind").asText().equals("application_template"))throw fail(404,"TEMPLATE_NOT_FOUND");var row=one(c,"SELECT revision FROM studio_v2_resource_version WHERE resource_id=? AND id=?",id,version);if(row==null)throw fail(404,"DESIGN_DOCUMENT_VERSION_NOT_FOUND");return resources.get(c,a,"application-template",id,number(row,"revision"),false);});
  var doc=validate(saved.path("document"));var detached=(ObjectNode)doc.path("definition").deepCopy();if(detached.at("/icon/kind").asText().equals("upload"))detached.remove("icon");
  for(var m:detached.path("members")){var member=(ObjectNode)m;member.putNull("deploymentId");for(String field:List.of("skillVersionIds","mcpConnectionIds","memoryResourceIds","toolIds"))member.putArray(field);member.put("memoryWrite","off").putObject("parameterSettings");if(member.at("/icon/kind").asText().equals("upload"))member.remove("icon");}
  if(detached.path("kind").asText().equals("single"))((ObjectNode)detached.path("members").get(0)).put("name",name);
  String key=ConfigurationStore.hash("use-template:"+id+":"+requestKey);var canonical=new LegacyDefinitions(resources).canonical(a,name,doc.path("goal").asText(),detached,LegacyDefinitions.versionId(a,key,input));var created=store.save(a.principal(),null,null,key,canonical);return node(Map.of("applicationId",created.path("id").asText()));
 }
}
