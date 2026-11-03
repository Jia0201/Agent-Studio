package io.agentstudio.platform;
import static org.junit.jupiter.api.Assertions.*;
import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import java.util.*;
import java.nio.file.*;

class ExperienceCardsApiTest {
    Jdbc db;Resources resources;ConfigurationStore store;Accounts.Actor actor;DesignDocumentsApi documents;ExperienceCardsApi api;
    final String session=UUID.randomUUID().toString(),runId=UUID.randomUUID().toString();ObjectNode official;
    @BeforeEach void setup()throws Exception{
        var ds=new JdbcDataSource();ds.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");db=new Jdbc(ds);db.read(c->{for(String name:List.of("V001__configuration.sql","V003__accounts_resources.sql"))for(String sql:new String(getClass().getResourceAsStream("/db/"+name).readAllBytes()).split(";"))if(!sql.isBlank())c.createStatement().execute(sql);c.createStatement().execute("CREATE ALIAS JSON_VALUE FOR 'io.agentstudio.platform.DesignDocumentsApiTest.jsonValue'");return null;});
        var ids=new Accounts(db,true).bootstrap("19900000491","Controlled-cards-test","Card test");actor=new Accounts.Actor(ids.get("userId"),ids.get("workspaceId"),ids.get("tenantId"),"admin","admin",true,"","Card test","19900000491","Test");resources=new Resources(db,new byte[32],Set.of());store=new ConfigurationStore(ds);documents=new DesignDocumentsApi(resources,store);
        official=ConfigurationStore.JSON.createObjectNode().put("id",runId).put("sessionId",session).put("status","succeeded").put("createdAt",java.time.Instant.now().toString());official.putObject("result").put("text","{\"cardId\":\"order\",\"cardData\":{\"count\":0,\"enabled\":false}}");
        api=new ExperienceCardsApi(resources,store,(a,s,r)->{if(!a.tenantId().equals(actor.tenantId())||!a.spaceId().equals(actor.spaceId())||!a.userId().equals(actor.userId())||!s.equals(session)||!r.equals(runId))throw fail(404,"RUN_NOT_FOUND");return official.deepCopy();});
    }
    ObjectNode card(String name){return (ObjectNode)node(Map.of("kind","result_card","cardId","order","name",name,"description","Controlled test only","type","fields","tone","neutral","fields",List.of(Map.of("label","Count","path","count"),Map.of("label","Enabled","path","enabled")),"sampleData",Map.of("count",999,"enabled",true)));}
    JsonNode savePublish(String name)throws Exception{var draft=documents.save(actor,null,null,UUID.randomUUID().toString(),card(name));documents.publish(actor,draft.path("id").asText(),UUID.randomUUID().toString(),node(Map.of("versionId",draft.path("versionId").asText(),"expectedRevision",1)));official.put("createdAt",java.time.Instant.ofEpochMilli(System.currentTimeMillis()+1).toString());return draft;}
    @Test void fixedOfficialOutputUsesPublishedStyleNeverSampleAndPreservesHistory()throws Exception{
        var first=savePublish("First");var result=api.resolve(actor,session,runId);assertEquals(first.path("versionId"),result.at("/items/0/versionId"));assertEquals(0,result.at("/items/0/cardData/count").asInt(-1));assertFalse(result.at("/items/0/cardData/enabled").asBoolean(true));assertTrue(result.at("/items/0/document/sampleData").isEmpty());
        var draft=documents.save(actor,first.path("id").asText(),2L,"next",card("Second"));documents.publish(actor,first.path("id").asText(),"next-publish",node(Map.of("versionId",draft.path("versionId").asText(),"expectedRevision",3)));
        assertEquals(result,api.resolve(actor,session,runId));
        official.withObject("result").put("text","{\"cardId\":\"order\",\"cardData\":{\"count\":1}}");assertEquals("CARD_RESULT_CHANGED",assertThrows(ConfigurationStore.Failure.class,()->api.resolve(actor,session,runId)).getMessage());
    }
    @Test void missingStyleRemainsMissingAfterLaterPublication()throws Exception{
        String start=official.path("createdAt").asText();var missing=api.resolve(actor,session,runId);assertTrue(missing.path("items").isEmpty());assertEquals("order",missing.at("/missing/0").asText());savePublish("Later");official.put("createdAt",start);assertEquals(missing,api.resolve(actor,session,runId));
    }
    @Test void firstHistoricalReadUsesPublicationAtRunStartNotCurrentVersion()throws Exception{
        var first=savePublish("First");long start=System.currentTimeMillis()+10;official.put("createdAt",java.time.Instant.ofEpochMilli(start).toString());
        var second=documents.save(actor,first.path("id").asText(),2L,"edit-after-run",card("Second"));documents.publish(actor,first.path("id").asText(),"publish-after-run",node(Map.of("versionId",second.path("versionId").asText(),"expectedRevision",3)));
        db.tx(c->{update(c,"UPDATE studio_v2_resource_version SET created_at=? WHERE resource_id=? AND revision>=3",start+100,first.path("id").asText());return null;});
        var result=api.resolve(actor,session,runId);assertEquals("First",result.at("/items/0/document/name").asText());assertEquals(first.path("versionId"),result.at("/items/0/versionId"));
    }
    @Test void absentOrInvalidOfficialRunTimeNeverFallsBackToCurrentCard()throws Exception{
        for(String timestamp:List.of("","not-a-date")){official.put("createdAt",timestamp);assertEquals("CARD_RUN_TIME_NOT_COLLECTED",assertThrows(ConfigurationStore.Failure.class,()->api.resolve(actor,session,runId)).getMessage());}
    }
    @Test void statesAndMissingOutputAreExplicitAndNeverRenderedAsCompleted()throws Exception{
        for(var pair:Map.of("running","CARD_RESULT_PENDING","waiting_tool_confirmation","CARD_RESULT_PENDING","unknown","CARD_RESULT_UNKNOWN","cancelled","CARD_RESULT_UNAVAILABLE","failed","CARD_RESULT_UNAVAILABLE").entrySet()){official.put("status",pair.getKey());assertEquals(pair.getValue(),assertThrows(ConfigurationStore.Failure.class,()->api.resolve(actor,session,runId)).getMessage());}
        official.put("status","succeeded").remove("result");assertEquals("CARD_RESULT_NOT_COLLECTED",assertThrows(ConfigurationStore.Failure.class,()->api.resolve(actor,session,runId)).getMessage());
    }
    @Test void otherRunSessionAndActorCannotReadEvenPinnedPresentation()throws Exception{
        savePublish("Scoped");api.resolve(actor,session,runId);
        assertThrows(ConfigurationStore.Failure.class,()->api.resolve(actor,UUID.randomUUID().toString(),runId));assertThrows(ConfigurationStore.Failure.class,()->api.resolve(actor,session,UUID.randomUUID().toString()));
        for(var other:List.of(new Accounts.Actor("other",actor.spaceId(),actor.tenantId(),"admin","admin",true,"","","",""),new Accounts.Actor(actor.userId(),"other",actor.tenantId(),"admin","admin",true,"","","",""),new Accounts.Actor(actor.userId(),actor.spaceId(),"other","admin","admin",true,"","","","")))assertThrows(ConfigurationStore.Failure.class,()->api.resolve(other,session,runId));
    }
    @Test void corruptedPublishedVersionOrPinnedPresentationIsRejected()throws Exception{
        var saved=savePublish("Integrity");db.tx(c->{update(c,"UPDATE studio_v2_resource_version SET content_hash='corrupt' WHERE id=?",saved.path("versionId").asText());return null;});assertEquals("CARD_VERSION_HASH_MISMATCH",assertThrows(ConfigurationStore.Failure.class,()->api.resolve(actor,session,runId)).getMessage());
        db.tx(c->{var row=one(c,"SELECT body_json FROM studio_v2_resource_version WHERE id=?",saved.path("versionId").asText());update(c,"UPDATE studio_v2_resource_version SET content_hash=? WHERE id=?",Passwords.digest(text(row,"body_json")),saved.path("versionId").asText());return null;});api.resolve(actor,session,runId);
        db.tx(c->{update(c,"UPDATE studio_v2_business_request SET digest='corrupt' WHERE request_key=?",runId);return null;});assertEquals("CARD_PRESENTATION_HASH_MISMATCH",assertThrows(ConfigurationStore.Failure.class,()->api.resolve(actor,session,runId)).getMessage());
    }
    @Test void sharedFixturesMatchActualTypescriptParser()throws Exception{
        var cases=ConfigurationStore.JSON.readTree(Files.readString(Path.of("../studio-contracts/fixtures/experience-cards.json")));for(var sample:cases)assertEquals(sample.path("expected"),ExperienceCardsApi.detect(sample.path("text").asText()),sample.path("name").asText());assertTrue(ExperienceCardsApi.detect("x".repeat(200001)).isEmpty());
    }
    @Test void httpRequiresSessionAndRefusesCallerSuppliedRunText()throws Exception{
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);server.createContext("/",x->{try{var result=api.handle(x,actor);x.sendResponseHeaders(result.status(),-1);}catch(ConfigurationStore.Failure e){x.sendResponseHeaders(e.status,-1);}catch(Exception e){x.sendResponseHeaders(500,-1);}finally{x.close();}});server.start();try{
            var client=java.net.http.HttpClient.newHttpClient();String base="http://127.0.0.1:"+server.getAddress().getPort()+"/api/studio/experience/runs/"+runId+"/cards";
            for(var input:List.of(Map.entry(base,"{}"),Map.entry(base+"?sessionId="+session,"{\"text\":\"forged\"}"),Map.entry(base+"?sessionId="+session+"&unexpected=1","{}"))){var req=java.net.http.HttpRequest.newBuilder(java.net.URI.create(input.getKey())).header("Content-Type","application/json").POST(java.net.http.HttpRequest.BodyPublishers.ofString(input.getValue())).build();assertEquals(400,client.send(req,java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode());}
            var req=java.net.http.HttpRequest.newBuilder(java.net.URI.create(base+"?sessionId="+session)).header("Content-Type","application/json").POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")).build();assertEquals(200,client.send(req,java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode());
        }finally{server.stop(0);}
    }
}
