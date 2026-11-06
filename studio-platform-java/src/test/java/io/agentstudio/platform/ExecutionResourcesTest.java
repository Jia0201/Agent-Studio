package io.agentstudio.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.net.*;
import java.net.http.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionResourcesTest {
    @TempDir Path directory;
    @Test void savedModelAndInstructionSkillCompileWithPrivateVersionedCredentialResolution()throws Exception {
        var source=new JdbcDataSource();source.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");var db=new Jdbc(source);
        db.read(c->{for(String file:List.of("V001__configuration.sql","V002__official_links.sql","V003__accounts_resources.sql"))for(String sql:new String(getClass().getResourceAsStream("/db/"+file).readAllBytes()).split(";"))if(!sql.isBlank())c.createStatement().execute(sql);return null;});
        var accounts=new Accounts(db,true);var identity=accounts.bootstrap("19900000003","Controlled-password-2026","Test");
        var a=db.read(c->Accounts.actor(Jdbc.one(c,Accounts.CONTEXT+" AND u.id=? AND s.id=?",identity.get("userId"),identity.get("workspaceId")),""));
        var resources=new Resources(db,new byte[32],Set.of("http://127.0.0.1:18107/v1"));
        var connection=ConfigurationStore.JSON.valueToTree(resources.customConnection(a,ConfigurationStore.JSON.valueToTree(Map.of("name","Controlled","protocol","openai","baseUrl","http://127.0.0.1:18107/v1","credentialAlias","Fixture","apiKey","fixture-key-one"))));
        var deployment=resources.deployment(a,null,ConfigurationStore.JSON.valueToTree(Map.of("name","Controlled","model","controlled-model","providerId",connection.path("providerId").asText(),"credentialId",connection.path("credentialId").asText(),"capabilities",Map.of("operations",List.of("chat"),"parameters",List.of("temperature")),"parameters",Map.of("temperature",0))));
        var skill=resources.agentResource(a,ConfigurationStore.JSON.valueToTree(Map.of("type","skill","name","Order guidance","manifest",Map.of("name","order_guidance","description","Use the order lookup","instructions","Always report the order status exactly.","executionMode","instruction_only","scriptsDeclared",false))));
        var fullConfig=(ObjectNode)deployment.path("config").deepCopy();
        fullConfig.putObject("endpointConfig").putObject("chat").put("adapter","openai").put("addressMode","full-url").put("requestUrl","http://127.0.0.1:18107/v1");
        var full=resources.deployment(a,null,fullConfig);
        var fullPin=new ExecutionResources(resources).model(a.principal(),pin(full));
        assertEquals("http://127.0.0.1:18107/v1",fullPin.path("requestUrl").asText());
        var def=(ObjectNode)ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);var member=(ObjectNode)def.path("members").get(0);
        member.set("model",pin(deployment));member.put("systemPrompt","You are a helpful assistant.");member.withArray("skills").add(pin(skill));
        var store=new ConfigurationStore(source).freezeWith(new ExecutionResources(resources)::freezeDefinition);var saved=store.save(a.principal(),null,null,"first",def);
        var compiler=new DefinitionCompiler(ConfigurationStore.JSON.readTree("{\"environmentId\":\"test\",\"vaultIds\":[],\"models\":[],\"mcpBindings\":[]}"),directory,resources);
        // Rotation after the model version was saved does not silently change that version.
        resources.credential(a,connection.path("credentialId").asText(),ConfigurationStore.JSON.valueToTree(Map.of("secret","fixture-key-two")));
        assertEquals(saved,store.save(a.principal(),null,null,"first",def));
        var next=store.save(a.principal(),saved.path("id").asText(),1L,"second",def);
        assertEquals("2",next.at("/definition/members/0/model/dependencies/credential/revision").asText());
        assertEquals("1",saved.at("/definition/members/0/model/dependencies/credential/revision").asText());
        var compiled=compiler.compile(a.principal(),saved);String fingerprint=compiled.path("model").asText().substring(7);
        var modelPin=ConfigurationStore.JSON.readTree(Files.readString(directory.resolve(fingerprint+".json")));
        assertEquals(1,modelPin.at("/source/credentialRevision").asInt());assertEquals(0,modelPin.at("/parameters/temperature").asInt(-1));
        assertFalse(Files.readString(directory.resolve(fingerprint+".json")).contains("fixture-key"));
        assertEquals("workspace",compiled.at("/skills/0/type").asText());assertTrue(compiled.path("definitionFiles").path("skills/order_guidance/SKILL.md").asText().contains("Always report"));
        var enabled=new ArrayList<String>();for(var tool:compiled.at("/tools/0/configs"))if(tool.path("enabled").asBoolean())enabled.add(tool.path("name").asText());
        assertEquals(List.of("load_skill_through_path"),enabled);
        assertFalse(compiled.at("/tools/0/defaultConfig/enabled").asBoolean(true));
        assertEquals(compiled,compiler.compile(a.principal(),saved));
        var bounded=def.deepCopy();((ObjectNode)bounded.path("limits")).put("timeoutMs",1000);((ObjectNode)bounded.path("members").get(0)).set("model",pin(full));var timed=store.save(a.principal(),null,null,"bounded-timeout",bounded);var timedCompiled=compiler.compile(a.principal(),timed);var timedPin=ConfigurationStore.JSON.readTree(Files.readString(directory.resolve(timedCompiled.path("model").asText().substring(7)+".json")));assertEquals(1000,timedPin.path("requestTimeoutMs").asLong());assertEquals("http://127.0.0.1:18107/v1",timedPin.path("requestUrl").asText());

        var http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);String token="controlled-resolver-token-123456789";http.createContext("/internal/agent-models/",new InternalModelAccess(resources,directory,token));http.start();
        try{
            var client=HttpClient.newHttpClient();var uri=URI.create("http://127.0.0.1:"+http.getAddress().getPort()+"/internal/agent-models/"+fingerprint);
            assertEquals(401,client.send(HttpRequest.newBuilder(uri).GET().build(),HttpResponse.BodyHandlers.ofString()).statusCode());
            var request=HttpRequest.newBuilder(uri).header("Authorization","Bearer "+token).GET().build();var resolved=client.send(request,HttpResponse.BodyHandlers.ofString());
            assertEquals(200,resolved.statusCode());assertEquals("fixture-key-one",ConfigurationStore.JSON.readTree(resolved.body()).path("apiKey").asText());
            resources.credential(a,connection.path("credentialId").asText(),ConfigurationStore.JSON.valueToTree(Map.of("revoke",true)));
            assertEquals(403,client.send(request,HttpResponse.BodyHandlers.ofString()).statusCode());
        }finally{http.stop(0);}
        var stranger=new PlatformServer.Principal(a.tenantId(),a.spaceId(),UUID.randomUUID().toString());assertThrows(ConfigurationStore.Failure.class,()->compiler.compile(stranger,saved));
    }
    @Test void eachRetainedAgentProtocolAndFullUrlRemainInTheirOwnFixedModelPin()throws Exception{
        var source=new JdbcDataSource();source.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");var db=new Jdbc(source);
        db.read(c->{for(String file:List.of("V001__configuration.sql","V003__accounts_resources.sql"))for(String sql:new String(getClass().getResourceAsStream("/db/"+file).readAllBytes()).split(";"))if(!sql.isBlank())c.createStatement().execute(sql);return null;});
        var accounts=new Accounts(db,true);var identity=accounts.bootstrap("19900000404","Controlled-protocol-password","Test");var actor=db.read(c->Accounts.actor(Jdbc.one(c,Accounts.CONTEXT+" AND u.id=? AND s.id=?",identity.get("userId"),identity.get("workspaceId")),""));var resources=new Resources(db,new byte[32],Set.of("http://127.0.0.1:18107/v1","http://127.0.0.1:18107/exact"));
        for(String adapter:List.of("openai","openai-responses","anthropic"))for(boolean full:List.of(false,true))for(long timeout:List.of(5000L,300001L,600000L,600001L,3600000L,Long.MAX_VALUE)){
            String protocol=adapter.equals("anthropic")?"anthropic":"openai";var connection=ConfigurationStore.JSON.valueToTree(resources.customConnection(actor,ConfigurationStore.JSON.valueToTree(Map.of("name","Controlled","protocol",protocol,"baseUrl","http://127.0.0.1:18107/v1","credentialAlias","Fixture","apiKey","controlled-protocol-key"))));
            var config=(ObjectNode)ConfigurationStore.JSON.valueToTree(Map.of("name","Controlled","model","controlled","providerId",connection.path("providerId").asText(),"credentialId",connection.path("credentialId").asText(),"capabilities",Map.of("operations",List.of("chat"),"parameters",List.of("temperature"))));var endpoint=config.putObject("endpointConfig").putObject("chat").put("adapter",adapter).put("addressMode",full?"full-url":"inherit").put("timeoutMs",timeout);if(full)endpoint.put("requestUrl","http://127.0.0.1:18107/exact");JsonNode deployment;
            if(timeout>600000){
                // 模拟已保存的旧版本，绕过新建部署的 schema 校验，不修改旧记录。
                var body=ConfigurationStore.JSON.createObjectNode().put("name","Controlled").put("providerId",connection.path("providerId").asText()).put("credentialId",connection.path("credentialId").asText()).put("enabled",true);
                body.set("config",config);
                deployment=db.tx(c->Resources.publicView("deployment",resources.save(c,actor,"deployment",null,body,null)));
            }else deployment=resources.deployment(actor,null,config);
            var frozen=new ExecutionResources(resources).model(actor.principal(),pin(deployment));assertEquals(adapter,frozen.path("adapter").asText());assertEquals(Math.min(timeout,600000),frozen.path("requestTimeoutMs").asLong());assertEquals(full,frozen.has("requestUrl"));if(full)assertEquals("http://127.0.0.1:18107/exact",frozen.path("requestUrl").asText());assertFalse(frozen.toString().contains("controlled-protocol-key"));
            if(timeout>=600000){
                var definition=(ObjectNode)ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
                ((ObjectNode)definition.path("limits")).put("timeoutMs",600000);
                var member=(ObjectNode)definition.path("members").get(0);member.set("model",pin(deployment));member.put("systemPrompt","Controlled timeout test");((ObjectNode)member.path("parameters")).put("max_tokens",64);
                var store=new ConfigurationStore(source).freezeWith(new ExecutionResources(resources)::freezeDefinition);
                var saved=store.save(actor.principal(),null,null,"timeout-"+deployment.path("id").asText(),definition);
                var compiler=new DefinitionCompiler(ConfigurationStore.JSON.readTree("{\"vaultIds\":[],\"models\":[],\"mcpBindings\":[]}"),directory,resources);
                var compiled=compiler.compile(actor.principal(),saved);
                var modelPin=ConfigurationStore.JSON.readTree(Files.readString(directory.resolve(compiled.path("model").asText().substring(7)+".json")));
                assertEquals(600000,modelPin.path("requestTimeoutMs").asLong());
            }
            assertEquals(deployment,resources.get(actor,"deployment",deployment.path("id").asText()));
            assertEquals(timeout,resources.get(actor,"deployment",deployment.path("id").asText()).at("/config/endpointConfig/chat/timeoutMs").asLong());
        }
    }
    private static JsonNode pin(JsonNode resource){return ConfigurationStore.JSON.createObjectNode().put("id",resource.path("id").asText()).put("revision",resource.path("revision").asText());}
}
