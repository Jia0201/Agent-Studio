package io.agentstudio.platform;
import static org.junit.jupiter.api.Assertions.*;
import static io.agentstudio.platform.Jdbc.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ModelUsageTest {
 @Test void durationDecimalsZeroAndMissingRemainDistinctFromIntegerTokens(){
  var records=ConfigurationStore.JSON.createArrayNode();
  records.add(node(Map.of("status","succeeded","usage",Map.of("audioSeconds","0.5","videoSeconds","1.25","inputTokens","0","totalTokens","0"))));
  records.add(node(Map.of("status","succeeded","usage",Map.of("audioSeconds","0","videoSeconds","0.75","inputTokens","2","totalTokens","2"))));
  records.add(node(Map.of("status","succeeded","usage",Map.of("audioSeconds","0.25","inputTokens","0.5"))));
  records.addObject().put("status","failed").putNull("usage");
  var summary=ModelUsage.summary(records);
  assertEquals("0.75",summary.path("audioSeconds").asText());assertEquals("2",summary.path("videoSeconds").asText());assertEquals("2",summary.path("inputTokens").asText());
  assertEquals(1,summary.at("/missingByField/audioSeconds").asInt());assertEquals(2,summary.at("/missingByField/inputTokens").asInt());assertTrue(summary.path("images").isNull());
 }
 @Test void reportUsesFrozenOperationAndEnforcesOwnerScope()throws Exception{
  var f=new ModelConversationsTest();f.setup();try{
   var run=f.done(f.models.submit(f.actor,f.input(false)).get(0).path("id").asText());
   var snapshot=run.path("snapshot").deepCopy();((com.fasterxml.jackson.databind.node.ObjectNode)snapshot).put("operation","asr");
   f.db.tx(c->{update(c,"UPDATE studio_v2_model_run SET snapshot_json=?,usage_json=? WHERE id=?",json(snapshot),json(Map.of("audioSeconds","0.5","totalTokens","0")),run.path("id").asText());return null;});
   var report=ModelUsage.report(f.models,f.actor,Map.of());assertEquals("asr",report.at("/records/0/operation").asText());assertEquals("0.5",report.at("/summary/audioSeconds").asText());
   var other=new Accounts.Actor(UUID.randomUUID().toString(),f.actor.spaceId(),f.actor.tenantId(),"member","member",false,"","Other","","Test");assertTrue(ModelUsage.report(f.models,other,Map.of()).path("records").isEmpty());
  }finally{f.stop();}
 }
}
