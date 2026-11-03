package io.agentstudio.platform;
import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.ContractValidator;
import java.sql.Connection;
import java.util.*;

/** Platform-owned, private versioned presentation documents; never owns Agent Run state. */
final class MobileHomes {
 final Resources resources;final ContractValidator validator=new ContractValidator("legacy-mobile-home.schema.json");
 static final String KIND="mobile-home",POINTER="mobile-publication",BINDING="mobile-session";
 MobileHomes(Resources resources){this.resources=resources;}
 interface Mutation{JsonNode run(Connection c)throws Exception;}
 JsonNode once(Accounts.Actor a,String scope,String key,JsonNode input,Mutation mutation)throws Exception{
  if(key==null||!key.matches("[A-Za-z0-9._:-]{1,120}"))throw fail(400,"IDEMPOTENCY_KEY_REQUIRED");
  String scoped=Passwords.digest(a.tenantId()+":"+a.spaceId()+":"+scope),digest=Passwords.digest(json(input));
  return resources.db.tx(c->{resources.writeContext(c,a);var old=one(c,"SELECT * FROM studio_v2_business_request WHERE actor_id=? AND scope_id=? AND request_key=?",a.userId(),scoped,key);if(old!=null){if(!text(old,"digest").equals(digest))throw fail(409,"IDEMPOTENCY_CONFLICT");return ConfigurationStore.JSON.readTree(text(old,"response_json"));}var result=mutation.run(c);update(c,"INSERT INTO studio_v2_business_request VALUES (?,?,?,?,?)",a.userId(),scoped,key,digest,json(result));return result;});
 }
 JsonNode validate(Connection c,Accounts.Actor a,JsonNode doc)throws Exception{
  var normalized=(ObjectNode)doc.deepCopy();if(!normalized.has("applicationId"))normalized.putNull("applicationId");if(!normalized.has("cardVersionIds"))normalized.putArray("cardVersionIds");
  if(!validator.valid(normalized))throw fail(400,"INVALID_MOBILE_HOME");if(!normalized.path("cardVersionIds").isEmpty())throw fail(400,"HOME_CARD_BINDING_NOT_SUPPORTED");
  if(normalized.hasNonNull("applicationId")&&one(c,"SELECT agent_id FROM studio_v2_agent WHERE agent_id=? AND tenant_id=? AND workspace_id=? AND created_by=?",normalized.path("applicationId").asText(),a.tenantId(),a.spaceId(),a.userId())==null)throw fail(404,"AGENT_NOT_FOUND");return normalized;
 }
 JsonNode save(Accounts.Actor a,String id,Long revision,String key,JsonNode doc)throws Exception{
  if(!doc.isObject())throw fail(400,"INVALID_MOBILE_HOME");return once(a,"home-save:"+Objects.toString(id,"new"),key,node(Map.of("expectedRevision",revision==null?0:revision,"document",doc)),c->{var body=validate(c,a,doc);var wrapper=ConfigurationStore.JSON.createObjectNode();wrapper.set("document",body);var saved=resources.save(c,a,KIND,id,wrapper,revision);return record(saved,pointer(c,a,saved.path("id").asText()));});
 }
 JsonNode pointer(Connection c,Accounts.Actor a,String home)throws Exception{
  var row=one(c,"SELECT r.id FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=r.revision WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.kind=? AND r.deleted=FALSE AND JSON_VALUE(v.body_json,'$.homeId')=?",a.tenantId(),a.spaceId(),a.userId(),POINTER,home);return row==null?null:resources.get(c,a,POINTER,text(row,"id"),null,false);
 }
 ObjectNode record(JsonNode resource,JsonNode pointer){var out=ConfigurationStore.JSON.createObjectNode();for(String f:List.of("id","revision","versionId","createdAt","document","builtinTemplateKey"))if(resource.has(f))out.set(f,resource.get(f));out.put("resourceId",resource.path("id").asText());if(pointer==null)out.putNull("publishedVersionId");else out.set("publishedVersionId",pointer.path("versionIdPinned"));return out;}
 JsonNode get(Accounts.Actor a,String home)throws Exception{return resources.db.read(c->record(resources.get(c,a,KIND,home,null,false),pointer(c,a,home)));}
 Object list(Accounts.Actor a)throws Exception{
  var pointers=new HashMap<String,JsonNode>();for(var p:resources.list(a,POINTER))pointers.put(p.path("homeId").asText(),p);var items=new ArrayList<JsonNode>();for(var home:resources.list(a,KIND))items.add(record(home,pointers.get(home.path("id").asText())));return Map.of("items",items);
 }
 Object versions(Accounts.Actor a,String home)throws Exception{return resources.db.read(c->{resources.get(c,a,KIND,home,null,false);var p=pointer(c,a,home);var items=new ArrayList<JsonNode>();for(var row:rows(c,"SELECT revision FROM studio_v2_resource_version WHERE resource_id=? ORDER BY revision DESC",home))items.add(record(resources.get(c,a,KIND,home,number(row,"revision"),false),p));return Map.of("items",items);});}
 JsonNode publish(Accounts.Actor a,String home,String key,JsonNode input)throws Exception{
  fields(input,"versionId","expectedRevision");String version=required(input,"versionId",64);long expected=input.path("expectedRevision").asLong(-1);if(expected<1)throw fail(400,"EXPECTED_REVISION_REQUIRED");
  return once(a,"home-publish:"+home,key,input,c->{var current=resources.get(c,a,KIND,home,null,true);if(current.path("revision").asLong()!=expected)throw fail(409,"RESOURCE_VERSION_CONFLICT");var row=one(c,"SELECT revision FROM studio_v2_resource_version WHERE resource_id=? AND id=?",home,version);if(row==null)throw fail(404,"HOME_VERSION_NOT_FOUND");var fixed=resources.get(c,a,KIND,home,number(row,"revision"),false);validate(c,a,fixed.path("document"));var prior=pointer(c,a,home);var body=node(Map.of("homeId",home,"versionIdPinned",version,"revisionPinned",number(row,"revision")));var p=prior!=null&&prior.path("versionIdPinned").asText().equals(version)?prior:resources.save(c,a,POINTER,prior==null?null:prior.path("id").asText(),body,prior==null?null:prior.path("revision").asLong());return record(current,p);});
 }
 JsonNode presentation(Accounts.Actor a,String home)throws Exception{return resources.db.read(c->{resources.get(c,a,KIND,home,null,false);var p=pointer(c,a,home);if(p==null)throw fail(409,"HOME_NOT_PUBLISHED");var fixed=resources.get(c,a,KIND,home,p.path("revisionPinned").asLong(),false);var result=ConfigurationStore.JSON.createObjectNode().put("homeId",home).put("versionId",fixed.path("versionId").asText()).put("revision",fixed.path("revision").asLong()).putNull("deploymentId");result.set("applicationId",fixed.path("document").path("applicationId"));result.set("document",fixed.path("document"));result.putArray("cards");return result;});}
 JsonNode initialize(Accounts.Actor a)throws Exception{
  return once(a,"home-initialize","builtin-homes-v1",node(Map.of("version",1)),c->{for(String style:List.of("chatgpt","doubao","gemini","qwen","deepseek")){
   var doc=ConfigurationStore.JSON.createObjectNode().put("kind","mobile_home").put("name",Map.of("chatgpt","ChatGPT","doubao","豆包","gemini","Gemini","qwen","千问","deepseek","DeepSeek").get(style)+" 风格首页").putNull("applicationId").put("style",style).put("title","有什么可以帮你？").put("description","").put("inputPlaceholder","输入消息").put("showHistory",true).put("showAttachments",false).put("showVoice",false);doc.putArray("questions");doc.putArray("cardVersionIds");var wrapper=ConfigurationStore.JSON.createObjectNode().put("builtinTemplateKey",style);wrapper.set("document",validate(c,a,doc));var home=resources.save(c,a,KIND,null,wrapper,null);resources.save(c,a,POINTER,null,node(Map.of("homeId",home.path("id").asText(),"versionIdPinned",home.path("versionId").asText(),"revisionPinned",1)),null);
  }return node(Map.of("initialized",true));});
 }
}
