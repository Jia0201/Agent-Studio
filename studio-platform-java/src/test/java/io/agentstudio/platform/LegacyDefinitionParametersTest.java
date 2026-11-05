package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import java.util.*;

/** Exercises the real workbench-to-fixed-definition mapping, without any remote service. */
class LegacyDefinitionParametersTest {
 Resources resources; Accounts.Actor actor; LegacyDefinitions definitions; JsonNode connection;
 @BeforeEach void setup()throws Exception {
  var ds=new JdbcDataSource();ds.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");var db=new Jdbc(ds);
  db.read(c->{for(String file:List.of("V001__configuration.sql","V003__accounts_resources.sql"))for(String sql:new String(getClass().getResourceAsStream("/db/"+file).readAllBytes()).split(";"))if(!sql.isBlank())c.createStatement().execute(sql);return null;});
  var ids=new Accounts(db,true).bootstrap("19900000405","Controlled-parameter-test-only","Test");
  actor=db.read(c->Accounts.actor(one(c,Accounts.CONTEXT+" AND u.id=? AND s.id=?",ids.get("userId"),ids.get("workspaceId")),""));
  resources=new Resources(db,new byte[32],Set.of("http://127.0.0.1:18107/v1"));definitions=new LegacyDefinitions(resources);
  connection=node(resources.customConnection(actor,node(Map.of("name","Controlled","protocol","openai","baseUrl","http://127.0.0.1:18107/v1","credentialAlias","Fixture","apiKey","controlled-local-only"))));
 }
 JsonNode canonical(String dialect,Map<String,Object> values)throws Exception {
  var config=(ObjectNode)node(Map.of("name","Controlled","model","controlled","providerId",connection.path("providerId").asText(),"credentialId",connection.path("credentialId").asText(),"capabilities",Map.of("operations",List.of("chat"),"parameters",new ArrayList<>(values.keySet()))));
  config.putObject("endpointConfig").putObject("chat").put("adapter","openai").put("parameterDialect",dialect);
  var model=resources.deployment(actor,null,config);
  var legacy=definitions.initial(node(Map.of("name","Controlled","deploymentId",model.path("id").asText())));
  var settings=((ObjectNode)legacy.path("members").get(0)).putObject("parameterSettings");values.forEach((key,value)->settings.set(key,node(Map.of("mode","custom","value",value))));
  return definitions.canonical(actor,"Controlled","",legacy,UUID.randomUUID().toString());
 }
 @Test void reasoningUsesOnlyThePreviouslySupportedDialects()throws Exception {
  for(String dialect:List.of("standard","deepseek","kimi","gemini"))assertEquals("low",canonical(dialect,Map.of("reasoning_effort","low")).at("/members/0/parameters/reasoning_effort").asText(),dialect);
  for(String dialect:List.of("qwen","mimo"))assertEquals("PARAMETER_UNSUPPORTED",assertThrows(ConfigurationStore.Failure.class,()->canonical(dialect,Map.of("reasoning_effort","low"))).getMessage(),dialect);
 }
 @Test void thinkingMappingPreservesDisabledAndRejectsUnsupportedDialect()throws Exception {
  assertFalse(canonical("qwen",Map.of("thinking_mode","disabled")).at("/members/0/parameters/enable_thinking").asBoolean(true));
  for(String dialect:List.of("deepseek","mimo","kimi"))assertEquals("disabled",canonical(dialect,Map.of("thinking_mode","disabled")).at("/members/0/parameters/thinking/type").asText(),dialect);
  assertEquals("PARAMETER_UNSUPPORTED",assertThrows(ConfigurationStore.Failure.class,()->canonical("standard",Map.of("thinking_mode","disabled"))).getMessage());
 }
 @Test void zeroValuesAndUiSettingsSurviveTheFixedDefinitionRoundTrip()throws Exception {
  var fixed=canonical("standard",Map.of("temperature",0,"top_k",0));
  assertEquals(0,fixed.at("/members/0/parameters/temperature").asInt(-1));assertEquals(0,fixed.at("/members/0/parameters/top_k").asInt(-1));
  var back=definitions.workbench(actor,fixed);assertEquals(0,back.at("/members/0/parameterSettings/temperature/value").asInt(-1));assertEquals(0,back.at("/members/0/parameterSettings/top_k/value").asInt(-1));assertFalse(fixed.toString().contains("controlled-local-only"));
 }
}
