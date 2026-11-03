package io.agentstudio.platform;
import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Parameter resolution, not model execution. Mirrors the language-neutral parameter contracts. */
final class ModelParameters {
 static final io.agentstudio.contracts.ContractValidator parametersContract=new io.agentstudio.contracts.ContractValidator("legacy-parameters.schema.json");
 static final JsonNode metadata;
 static {try(var in=ModelParameters.class.getResourceAsStream("/parameter-metadata.json")){metadata=ConfigurationStore.JSON.readTree(in);}catch(Exception e){throw new ExceptionInInitializerError(e);}}
 static ArrayNode definitions(JsonNode model,String operation){
  var config=model.path("config");boolean supported=false;for(var op:config.path("capabilities").path("operations"))if(op.asText().equals(operation))supported=true;
  if(!supported)throw fail(400,"OPERATION_UNSUPPORTED");
  var out=ConfigurationStore.JSON.createArrayNode();var published=model.path("parameterContracts").path(operation).path("definitions");if(published.isArray())return published.deepCopy();
  Set<String> keys=new HashSet<>();config.path("capabilities").path("parameters").forEach(v->keys.add(v.asText()));
  for(var item:metadata.path(operation))if(keys.contains(item.path("key").asText())){ObjectNode d=item.deepCopy();d.put("definitionVersion",model.path("definitionVersion").asLong(model.path("revision").asLong()));String key=d.path("key").asText();if(config.path("parameters").has(key)){d.put("platformDefaultMode","custom");d.set("platformDefaultValue",config.path("parameters").get(key));}out.add(d);}return out;
 }
 record Resolved(ObjectNode parameters,ArrayNode omitted,long version){}
 static Resolved resolve(ArrayNode definitions,JsonNode defaults){
  var settings=ConfigurationStore.JSON.createObjectNode();var parameters=ConfigurationStore.JSON.createObjectNode();var omitted=ConfigurationStore.JSON.createArrayNode();long version=0;
  for(var d:definitions){String key=d.path("key").asText();version=Math.max(version,d.path("definitionVersion").asLong());var v=ConfigurationStore.JSON.createObjectNode().put("mode",d.path("platformDefaultMode").asText("provider-default"));if(d.has("platformDefaultValue"))v.set("value",d.get("platformDefaultValue"));if(defaults.has(key)&&!defaults.path(key).path("mode").asText().equals("inherit"))v=(ObjectNode)defaults.get(key).deepCopy();settings.set(key,v);}
  defaults.fieldNames().forEachRemaining(k->{if(!settings.has(k))throw fail(400,"PARAMETER_UNSUPPORTED");});
  for(var d:definitions){String key=d.path("key").asText();var setting=settings.path(key);String mode=setting.path("mode").asText();if(mode.equals("provider-default")){omitted.add(key);continue;}if(!mode.equals("custom"))throw fail(400,"INVALID_PARAMETER_MODE");
   for(var condition:d.path("disabledWhen")){var other=settings.path(condition.path("key").asText());if(other.path("mode").asText().equals("custom")&&other.path("value").equals(condition.path("equals")))throw fail(400,"PARAMETER_DISABLED");}
   validate(d,setting.path("value"));if(key.equals("system")&&setting.path("value").asText().isEmpty())omitted.add(key);else parameters.set(key,setting.get("value"));
  }if(!parametersContract.valid(parameters))throw fail(400,"INVALID_PARAMETER_VALUE");return new Resolved(parameters,omitted,version);
 }
 static void validate(JsonNode d,JsonNode v){
  if(!d.path("support").asText().equals("supported"))throw fail(400,"PARAMETER_UNSUPPORTED");if(d.hasNonNull("disabledReason"))throw fail(400,"PARAMETER_DISABLED");String type=d.path("type").asText();
  if(type.equals("number")||type.equals("integer")){if(!v.isNumber()||!Double.isFinite(v.asDouble())||type.equals("integer")&&v.asDouble()!=Math.rint(v.asDouble()))throw fail(400,"PARAMETER_TYPE");double n=v.asDouble();if(d.has("min")&&(d.path("exclusiveMin").asBoolean()?n<=d.path("min").asDouble():n<d.path("min").asDouble())||d.has("max")&&(d.path("exclusiveMax").asBoolean()?n>=d.path("max").asDouble():n>d.path("max").asDouble()))throw fail(400,"PARAMETER_RANGE");if(d.has("step")){double steps=(n-d.path("min").asDouble())/d.path("step").asDouble();if(Math.abs(steps-Math.rint(steps))>1e-8)throw fail(400,"PARAMETER_STEP");}}
  if(type.equals("string")&&(!v.isTextual()||d.has("maxLength")&&v.asText().length()>d.path("maxLength").asInt())||type.equals("boolean")&&!v.isBoolean())throw fail(400,"PARAMETER_TYPE");
  if(type.equals("enum")){boolean found=false;for(var option:d.path("options"))if(option.equals(v))found=true;if(!found)throw fail(400,"PARAMETER_RANGE");}
 }
}
