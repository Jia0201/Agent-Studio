package io.agentstudio.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static io.agentstudio.platform.Jdbc.*;

/** Versioned platform resources, resolved only for their authenticated owner. No execution loop. */
final class ExecutionResources {
    private final Resources resources;
    ExecutionResources(Resources resources){this.resources=resources;}
    private Accounts.Actor actor(PlatformServer.Principal p)throws Exception {
        return resources.db.read(c->{var row=one(c,Accounts.CONTEXT+" AND u.id=? AND s.id=? AND t.id=?",p.userId(),p.workspaceId(),p.tenantId());
            if(row==null)throw fail(403,"WORKSPACE_FORBIDDEN");return Accounts.actor(row,"");});
    }
    JsonNode resource(PlatformServer.Principal p,String kind,JsonNode pin)throws Exception {
        var a=actor(p);long revision;
        try{revision=Long.parseLong(pin.path("revision").asText());if(revision<1)throw new NumberFormatException();}
        catch(NumberFormatException e){throw fail(400,"INVALID_RESOURCE_REVISION");}
        return resources.db.read(c->resources.get(c,a,kind,pin.path("id").asText(),revision,false));
    }
    JsonNode currentResource(PlatformServer.Principal p,String kind,String id)throws Exception{
        var a=actor(p);return resources.db.read(c->resources.get(c,a,kind,id,null,false));
    }
    List<JsonNode> list(PlatformServer.Principal p,String kind)throws Exception {return resources.list(actor(p),kind);}
    JsonNode freezeDefinition(PlatformServer.Principal p,JsonNode input)throws Exception {
        ObjectNode frozen=input.deepCopy();Accounts.Actor a=null;
        var icons=new ArrayList<JsonNode>();
        if(frozen.path("presentation").has("icon"))icons.add(frozen.at("/presentation/icon"));
        for(var member:frozen.at("/presentation/members"))if(member.has("icon"))icons.add(member.path("icon"));
        for(var icon:icons){if(icon.path("kind").asText().equals("upload")&&a==null)a=actor(p);AgentIconsApi.validate(resources,a,icon);}
        for(var member:frozen.path("members")){
            var memoryIds=frozen.path("presentation").path("members").path(member.path("key").asText()).path("memoryResourceIds");
            if(member.has("memoryBindings")||!memoryIds.isEmpty())((ObjectNode)member).set("memoryBindings",FixedMemoryDefinition.bindings(this,p,frozen,member));
            var model=member.path("model");if(!model.isObject()||!model.path("id").asText().matches("[a-fA-F0-9-]{36}"))continue;
            if(a==null)a=actor(p);final Accounts.Actor owner=a;
            var dependency=resources.db.read(c->{
                var deployment=resources.get(c,owner,"deployment",model.path("id").asText(),Long.valueOf(model.path("revision").asText()),false);
                ObjectNode result=ConfigurationStore.JSON.createObjectNode();
                String protocol="";
                for(String kind:List.of("provider","credential")){
                    String id=deployment.path(kind+"Id").asText();JsonNode supplied=model.path("dependencies").path(kind);
                    if(!supplied.isMissingNode()&&!id.equals(supplied.path("id").asText()))throw fail(403,"MODEL_DEPENDENCY_MISMATCH");
                    var resource=resources.get(c,owner,kind,id,supplied.isMissingNode()?null:Long.valueOf(supplied.path("revision").asText()),false);
                    if(kind.equals("provider"))protocol=resource.path("protocol").asText();
                    result.putObject(kind).put("id",id).put("revision",resource.path("revision").asText());
                }
                String adapter=deployment.at("/config/endpointConfig/chat/adapter").asText(protocol);
                AgentModelParameters.validate(adapter,member.path("parameters"));
                return result;
            });
            ((ObjectNode)model).set("dependencies",dependency);
        }
        return frozen;
    }
    ObjectNode model(PlatformServer.Principal p,JsonNode pin)throws Exception {
        var a=actor(p);
        return resources.db.read(c->{
            var deployment=resources.get(c,a,"deployment",pin.path("id").asText(),Long.valueOf(pin.path("revision").asText()),false);
            String providerId=deployment.path("providerId").asText(),credentialId=deployment.path("credentialId").asText();
            var currentProvider=resources.get(c,a,"provider",providerId,null,false);
            var currentCredential=resources.get(c,a,"credential",credentialId,null,false);available(currentProvider,currentCredential);
            var dependencies=pin.path("dependencies");
            if(dependencies.isObject()&&(!dependencies.at("/provider/id").asText().equals(providerId)||!dependencies.at("/credential/id").asText().equals(credentialId)))throw fail(403,"MODEL_DEPENDENCY_MISMATCH");
            var provider=dependencies.isObject()?resources.get(c,a,"provider",providerId,Long.valueOf(dependencies.at("/provider/revision").asText()),false):currentProvider;
            var credential=dependencies.isObject()?resources.get(c,a,"credential",credentialId,Long.valueOf(dependencies.at("/credential/revision").asText()),false):currentCredential;
            available(provider,credential);
            String protocol=provider.path("protocol").asText();if(!Set.of("openai","openai-responses","anthropic").contains(protocol))throw fail(422,"AGENT_MODEL_PROTOCOL_UNSUPPORTED");
            if(!credential.path("providerId").equals(provider.path("id")))throw fail(403,"CREDENTIAL_PROVIDER_MISMATCH");
            var config=deployment.path("config");boolean chat=false;for(var operation:config.path("capabilities").path("operations"))if(operation.asText().equals("chat"))chat=true;
            if(!chat)throw fail(422,"AGENT_CHAT_MODEL_REQUIRED");
            var endpoint=config.path("endpointConfig").path("chat");
            String adapter=endpoint.path("adapter").asText(protocol);if(!Set.of("openai","openai-responses","anthropic").contains(adapter)||adapter.equals("anthropic")!=protocol.equals("anthropic"))throw fail(422,"AGENT_MODEL_ADAPTER_UNSUPPORTED");
            String mode=endpoint.path("addressMode").asText("inherit");
            String url=mode.equals("model-base")?endpoint.path("baseUrlOverride").asText():provider.path("baseUrl").asText();
            String requestUrl=mode.equals("full-url")?endpoint.path("requestUrl").asText():null;resources.endpoint(requestUrl==null?url:requestUrl);
            var out=ConfigurationStore.JSON.createObjectNode().put("baseUrl",url).put("modelName",config.path("model").asText()).put("credentialRef","platform-version");
            out.put("adapter",adapter).put("requestTimeoutMs",ModelRequestTimeout.compatible(endpoint.path("timeoutMs").asLong(120000)));
            if(requestUrl!=null)out.put("requestUrl",requestUrl);
            out.putObject("source").put("tenantId",p.tenantId()).put("workspaceId",p.workspaceId()).put("userId",p.userId())
                .put("deploymentId",deployment.path("id").asText()).put("deploymentRevision",deployment.path("revision").asLong())
                .put("providerId",provider.path("id").asText()).put("providerRevision",provider.path("revision").asLong())
                .put("credentialId",credential.path("id").asText()).put("credentialRevision",credential.path("revision").asLong());
            return out;
        });
    }
    String credential(JsonNode pin)throws Exception {
        var source=pin.path("source");var p=new PlatformServer.Principal(source.path("tenantId").asText(),source.path("workspaceId").asText(),source.path("userId").asText());var a=actor(p);
        return resources.db.read(c->{
            var deployment=resources.get(c,a,"deployment",source.path("deploymentId").asText(),source.path("deploymentRevision").asLong(),false);
            if(!deployment.path("credentialId").asText().equals(source.path("credentialId").asText())||!deployment.path("providerId").asText().equals(source.path("providerId").asText()))throw fail(403,"MODEL_PIN_SCOPE_MISMATCH");
            var currentProvider=resources.get(c,a,"provider",source.path("providerId").asText(),null,false);
            var currentCredential=resources.get(c,a,"credential",source.path("credentialId").asText(),null,false);available(currentProvider,currentCredential);
            var credential=resources.get(c,a,"credential",source.path("credentialId").asText(),source.path("credentialRevision").asLong(),false);
            return resources.decrypt(credential.path("ciphertext").asText(),p.tenantId()+":"+p.workspaceId()+":"+p.userId()+":"+source.path("providerId").asText());
        });
    }
    private static void available(JsonNode provider,JsonNode credential){
        if(provider.has("enabled")&&!provider.path("enabled").asBoolean()||!credential.path("enabled").asBoolean()||credential.path("revoked").asBoolean())throw fail(403,"MODEL_CREDENTIAL_UNAVAILABLE");
    }
}
