package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.*;

/** Lossless workbench representation of the single configuration authority, not a second compiler. */
final class LegacyDefinitions {
 final Resources resources;
 LegacyDefinitions(Resources resources){this.resources=resources;}
 JsonNode initial(JsonNode input){
  fields(input,"name","goal","kind","templateKey","deploymentId","systemPrompt");
  String name=required(input,"name",80),kind=input.path("kind").asText("single"),template=input.path("templateKey").asText(kind.equals("single")?"single":"supervisor");
  var member=ConfigurationStore.JSON.createObjectNode().put("key","main").put("name",name).put("role",kind.equals("single")?"assistant":"coordinator").put("systemPrompt",input.path("systemPrompt").asText(""));
  member.set("deploymentId",input.hasNonNull("deploymentId")?input.get("deploymentId"):NullNode.instance);
  member.putArray("skillVersionIds");member.putArray("mcpConnectionIds");
  var definition=ConfigurationStore.JSON.createObjectNode().put("kind",kind).put("templateKey",template);definition.putArray("members").add(member);return definition;
 }
 JsonNode canonical(Accounts.Actor a,String name,String goal,JsonNode legacy,String versionId)throws Exception{
  fields(legacy,"kind","templateKey","icon","members");
  String kind=required(legacy,"kind",10),template=required(legacy,"templateKey",20);
  if(!Set.of("single","multi").contains(kind)||!Set.of("single","supervisor","sequential","parallel").contains(template)||kind.equals("single")!=template.equals("single"))throw fail(400,"INVALID_TEAM_MODE");
  if(!legacy.path("members").isArray()||legacy.path("members").isEmpty()||legacy.path("members").size()>16||kind.equals("single")&&legacy.path("members").size()!=1)throw fail(400,"INVALID_MEMBERS");
  if(goal.length()>500)throw fail(400,"INVALID_GOAL");
  AgentIconsApi.validate(resources,a,legacy.path("icon"));
  for(var member:legacy.path("members"))AgentIconsApi.validate(resources,a,member.path("icon"));
  var output=ConfigurationStore.JSON.createObjectNode().put("schemaVersion","agent-definition/1").put("name",name);
  var presentation=output.putObject("presentation").put("versionId",versionId).put("kind",kind).put("templateKey",template).put("goal",goal);if(legacy.has("icon"))presentation.set("icon",legacy.get("icon"));
  var options=presentation.putObject("members");var members=output.putArray("members");
  output.set("limits",node(Map.of("maxIterations",8,"timeoutMs",120000)));
  return resources.db.read(c->{
   Set<String> keys=new HashSet<>();
   for(var member:legacy.path("members")){
    fields(member,"key","name","icon","role","systemPrompt","deploymentId","skillVersionIds","mcpConnectionIds","toolIds","memoryResourceIds","memoryWrite","parameterSettings","contextPolicy","allowTargets","executionPolicy");
    String key=required(member,"key",64);if(!key.matches("[A-Za-z][A-Za-z0-9_-]*")||!keys.add(key))throw fail(400,"INVALID_MEMBER_KEY");
    String memberName=required(member,"name",80),role=required(member,"role",80);
    if(!member.path("systemPrompt").isTextual()||member.path("systemPrompt").asText().length()>32768)throw fail(400,"INVALID_SYSTEM_PROMPT");
    var m=members.addObject().put("key",key).put("name",memberName).put("systemPrompt",member.path("systemPrompt").asText());
    var ui=options.putObject(key).put("role",role);
    for(String field:List.of("icon","parameterSettings","contextPolicy","executionPolicy","memoryResourceIds","memoryWrite","toolIds"))if(member.has(field))ui.set(field,member.get(field));
    m.putNull("model");m.putObject("parameters");
    if(member.hasNonNull("deploymentId")){
     String id=uuid(member.path("deploymentId").asText());var model=resources.get(c,a,"deployment",id,null,false);m.set("model",pin(model));
     var settings=ConfigurationStore.JSON.createObjectNode();var defaults=model.path("personalDefaults").path("chat");if(defaults.isObject())settings.setAll((ObjectNode)defaults);
     var overrides=member.path("parameterSettings");if(!overrides.isMissingNode())resources.validate("parameter-settings",overrides);
     if(overrides.has("system"))throw fail(400,"MEMBER_SYSTEM_PROMPT_ONLY");
     if(overrides.isObject())overrides.fields().forEachRemaining(e->{if(!e.getValue().path("mode").asText().equals("inherit"))settings.set(e.getKey(),e.getValue());});
     // A member system prompt has a dedicated authority. Personal system text must never leak into it.
     settings.remove("system");var definitions=ModelParameters.definitions(model,"chat");var filtered=ConfigurationStore.JSON.createArrayNode();for(var d:definitions)if(!d.path("key").asText().equals("system"))filtered.add(d);
     var parameters=ModelParameters.resolve(filtered,settings).parameters();var mapped=m.putObject("parameters");
     parameters.fields().forEachRemaining(e->{String target=switch(e.getKey()){case "topP"->"top_p";case "maxTokens"->"max_tokens";default->e.getKey();};if(!Set.of("temperature","top_p","top_k","max_tokens","max_completion_tokens","reasoning_effort","parallel_tool_calls","thinking_mode").contains(target))throw fail(400,"AGENT_PARAMETER_NOT_MIGRATED_"+e.getKey().toUpperCase(Locale.ROOT));if(target.equals("thinking_mode")){String dialect=model.at("/config/endpointConfig/chat/parameterDialect").asText("standard");if(dialect.equals("qwen"))mapped.put("enable_thinking",e.getValue().asText().equals("enabled"));else if(Set.of("deepseek","mimo","kimi").contains(dialect))mapped.putObject("thinking").put("type",e.getValue().asText());else throw fail(400,"PARAMETER_UNSUPPORTED");}else {if(target.equals("reasoning_effort")&&!Set.of("deepseek","kimi","gemini","standard").contains(model.at("/config/endpointConfig/chat/parameterDialect").asText("standard")))throw fail(400,"PARAMETER_UNSUPPORTED");mapped.set(target,e.getValue());}});
    }
    m.set("skills",resourcePins(c,a,member.path("skillVersionIds"),"skill"));m.set("mcpBindings",resourcePins(c,a,member.path("mcpConnectionIds"),"mcp"));
    var targets=member.path("allowTargets");if(!targets.isMissingNode()&&!targets.isArray())throw fail(400,"INVALID_DELEGATION_TARGET");m.set("allowTargets",targets.isArray()?targets:ConfigurationStore.JSON.createArrayNode());
    if(members.size()==1){output.put("entryMemberKey",key);if(member.has("executionPolicy")){var policy=member.get("executionPolicy");fields(policy,"maxTurns","timeoutSeconds");int turns=policy.path("maxTurns").asInt(8),timeout=policy.path("timeoutSeconds").asInt(120);if(turns<1||turns>32||timeout<1||timeout>300)throw fail(400,"EXECUTION_LIMIT_UNSUPPORTED");output.set("limits",node(Map.of("maxIterations",turns,"timeoutMs",timeout*1000)));}}
   }
   if(kind.equals("single")){output.put("name",members.get(0).path("name").asText());var firstUi=options.path(members.get(0).path("key").asText());if(firstUi.has("icon"))presentation.set("icon",firstUi.get("icon"));}
   for(int i=0;i<members.size();i++)if(!members.get(i).path("allowTargets").isEmpty()&&(!template.equals("supervisor")||i!=0))throw fail(400,"INVALID_DELEGATION_OWNER");
   return output;
  });
 }
 ArrayNode resourcePins(Connection c,Accounts.Actor a,JsonNode ids,String type)throws Exception{
  if(!ids.isArray()||ids.size()>32)throw fail(400,"INVALID_RESOURCE_BINDINGS");var result=ConfigurationStore.JSON.createArrayNode();Set<String> seen=new HashSet<>();
  for(var id:ids){String value=uuid(id.asText());if(!seen.add(value))throw fail(400,"DUPLICATE_RESOURCE_BINDING");
   // Old pages submit immutable version UUIDs. Restrict the lookup before resolving the version.
   var row=one(c,"SELECT r.id,v.revision FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id WHERE v.id=? AND r.kind='agent-resource' AND r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.deleted=FALSE",value,a.tenantId(),a.spaceId(),a.userId());
   JsonNode resource=row==null?resources.get(c,a,"agent-resource",value,null,false):resources.get(c,a,"agent-resource",text(row,"id"),number(row,"revision"),false);
   if(!resource.path("type").asText().equals(type))throw fail(400,"RESOURCE_TYPE_MISMATCH");result.add(pin(resource));
  }return result;
 }
 static ObjectNode pin(JsonNode resource){return ConfigurationStore.JSON.createObjectNode().put("id",resource.path("id").asText()).put("revision",resource.path("revision").asText());}
 static String uuid(String id){try{return UUID.fromString(id).toString();}catch(IllegalArgumentException e){throw fail(400,"INVALID_IDENTIFIER");}}
 static String versionId(Accounts.Actor a,String key,JsonNode body){return UUID.nameUUIDFromBytes((a.tenantId()+"/"+a.spaceId()+"/"+a.userId()+"/"+key+"/"+body.toString()).getBytes(StandardCharsets.UTF_8)).toString();}
 JsonNode workbench(Accounts.Actor a,JsonNode definition)throws Exception{
  var p=definition.path("presentation");var out=ConfigurationStore.JSON.createObjectNode().put("kind",p.path("kind").asText(definition.path("members").size()==1?"single":"multi")).put("templateKey",p.path("templateKey").asText(definition.path("members").size()==1?"single":"supervisor"));if(p.has("icon"))out.set("icon",p.get("icon"));var members=out.putArray("members");
  return resources.db.read(c->{for(var m:definition.path("members")){
   var member=members.addObject().put("key",m.path("key").asText()).put("name",m.path("name").asText()).put("role","assistant").put("systemPrompt",m.path("systemPrompt").asText());var ui=p.path("members").path(m.path("key").asText());if(ui.isObject())member.setAll((ObjectNode)ui);
   member.set("deploymentId",m.path("model").isObject()?m.path("model").path("id"):NullNode.instance);
   if(!ui.has("parameterSettings")&&!m.path("parameters").isEmpty()){var settings=member.putObject("parameterSettings");m.path("parameters").fields().forEachRemaining(e->{var setting=settings.putObject(e.getKey()).put("mode","custom");setting.set("value",e.getValue());});}
   for(String type:List.of("skills","mcpBindings")){var ids=member.putArray(type.equals("skills")?"skillVersionIds":"mcpConnectionIds");for(var pin:m.path(type)){
    // Historical pins remain visible after a resource is removed; do not substitute the current resource.
    var row=one(c,"SELECT v.id FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id WHERE r.id=? AND v.revision=? AND r.tenant_id=? AND r.space_id=? AND r.owner_id=?",pin.path("id").asText(),pin.path("revision").asLong(),a.tenantId(),a.spaceId(),a.userId());if(row!=null)ids.add(text(row,"id"));else ids.add(pin.path("id").asText());
   }}member.set("allowTargets",m.path("allowTargets"));
  }return out;});
 }
}
