package io.agentstudio.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Internal bridge for server-authorized, immutable experience grants. No resource-management rights. */
final class GrantedExperienceExecution {
    record Grant(PlatformServer.Principal owner,String applicationId,long revision,String contentSha256,String publicationId) {}
    private final ConfigurationStore configurations;
    private final ExecutionLinks execution;
    GrantedExperienceExecution(ConfigurationStore configurations,ExecutionLinks execution){this.configurations=configurations;this.execution=execution;}

    private JsonNode configuration(Grant grant,PlatformServer.Principal consumer)throws Exception {
        if(execution==null)throw failure(503,"AGENT_RUNTIME_UNAVAILABLE");
        if(grant==null||grant.owner()==null||consumer==null||!grant.owner().tenantId().equals(consumer.tenantId())
                ||!grant.owner().workspaceId().equals(consumer.workspaceId())||grant.owner().userId().equals(consumer.userId()))
            throw failure(403,"GRANTED_RUNTIME_SCOPE_INVALID");
        LegacyDefinitions.uuid(consumer.userId());LegacyDefinitions.uuid(grant.applicationId());LegacyDefinitions.uuid(grant.publicationId());
        if(grant.revision()<1||grant.contentSha256()==null||!grant.contentSha256().matches("[a-f0-9]{64}"))throw failure(409,"INVALID_PUBLICATION_GRANT");
        var saved=configurations.get(grant.owner(),grant.applicationId(),grant.revision());
        if(!saved.path("contentSha256").asText().equals(grant.contentSha256()))throw failure(409,"PUBLICATION_CONFIGURATION_MISMATCH");
        return saved;
    }
    private JsonNode link(Grant grant,PlatformServer.Principal consumer,String sessionId)throws Exception {
        configuration(grant,consumer);LegacyDefinitions.uuid(sessionId);
        var link=execution.session(consumer,sessionId);
        if(!link.path("agentId").asText().equals(grant.applicationId())||link.path("configurationRevision").asLong()!=grant.revision())
            throw failure(404,"SESSION_NOT_FOUND");
        if(!link.path("engine").asText().equals("agentscope-service-java-2.0.4"))throw failure(409,"SESSION_ENGINE_MISMATCH");
        return link;
    }
    JsonNode createSession(Grant grant,PlatformServer.Principal consumer,String key)throws Exception {
        AgentPublications.key(key);configuration(grant,consumer);
        String sessionKey=ConfigurationStore.hash("granted-session:"+grant.publicationId()+":"+grant.applicationId()+":"+key);
        return execution.createGrantedSession(grant.owner(),consumer,grant.applicationId(),grant.revision(),sessionKey);
    }
    /** Management-only caller must independently authorize access; never expose this from a consumer route. */
    JsonNode evidence(Grant grant,PlatformServer.Principal consumer,String sessionId)throws Exception {
        var saved=configuration(grant,consumer);var link=link(grant,consumer,sessionId);
        var result=ConfigurationStore.JSON.createObjectNode();result.set("session",link);result.set("configuration",saved);
        result.set("officialEvents",execution.events(consumer,sessionId,"0"));result.set("runtimeEvents",execution.runtimeEvents(consumer,sessionId,"0"));return result;
    }
    JsonNode send(Grant grant,PlatformServer.Principal consumer,String sessionId,String input,String key)throws Exception {
        AgentPublications.key(key);
        if(input==null||input.isBlank()||input.length()>32768)throw failure(400,"INVALID_MESSAGE");
        configuration(grant,consumer);
        if(sessionId==null){
            sessionId=createSession(grant,consumer,key).path("id").asText();
        }else link(grant,consumer,sessionId);
        var receipt=execution.send(consumer,sessionId,ConfigurationStore.hash("granted-turn:"+key),input);
        var response=ConfigurationStore.JSON.createObjectNode().put("accepted",true).put("sessionId",sessionId).putNull("run");
        try {
            long before=receipt.at("/studio/beforeSequence").asLong(-1);
            if(before>=0)for(var run:projectedRuns(grant,consumer,sessionId))if(run.path("startSequence").asLong()>before){response.set("run",safeRun(run));break;}
        }catch(Exception observationUnavailable){response.put("observationStatus","unavailable");}
        return response;
    }
    JsonNode session(Grant grant,PlatformServer.Principal consumer,String sessionId)throws Exception {
        var link=link(grant,consumer,sessionId);
        return ConfigurationStore.JSON.createObjectNode().put("id",sessionId).put("sessionId",sessionId).put("applicationId",grant.applicationId())
                .put("configurationRevision",Long.toString(grant.revision())).put("createdAt",link.path("createdAt").asText());
    }
    private ArrayNode projectedRuns(Grant grant,PlatformServer.Principal consumer,String sessionId)throws Exception {
        var fixed=configuration(grant,consumer);var link=link(grant,consumer,sessionId);
        return LegacyExecutionProjection.runs(link,fixed,rootEvents(execution.runtimeEvents(consumer,sessionId,"0")));
    }
    List<JsonNode> runs(Grant grant,PlatformServer.Principal consumer,String sessionId)throws Exception {
        var result=new ArrayList<JsonNode>();for(var run:projectedRuns(grant,consumer,sessionId))result.add(safeRun(run));return List.copyOf(result);
    }
    /** Management preview route only, after authorizing the owner's preview identity and binding. */
    JsonNode managementRuns(Grant grant,PlatformServer.Principal consumer,String sessionId)throws Exception {
        return projectedRuns(grant,consumer,sessionId);
    }
    JsonNode run(Grant grant,PlatformServer.Principal consumer,String sessionId,String runId)throws Exception {
        LegacyDefinitions.uuid(runId);for(var run:runs(grant,consumer,sessionId))if(run.path("id").asText().equals(runId))return run;throw failure(404,"RUN_NOT_FOUND");
    }
    JsonNode cancel(Grant grant,PlatformServer.Principal consumer,String sessionId,String runId)throws Exception {
        run(grant,consumer,sessionId,runId);
        execution.cancel(consumer,sessionId,runId);
        return ConfigurationStore.JSON.createObjectNode().put("accepted",true).put("sessionId",sessionId).put("runId",runId).put("status","cancel_requested");
    }
    JsonNode publicEvents(Grant grant,PlatformServer.Principal consumer,String sessionId,String after,String requestedRun)throws Exception {
        if(after==null||!after.matches("[0-9]{1,18}"))throw failure(400,"INVALID_CURSOR");if(requestedRun!=null)LegacyDefinitions.uuid(requestedRun);
        var fixed=configuration(grant,consumer);var link=link(grant,consumer,sessionId);var raw=execution.runtimeEvents(consumer,sessionId,"0");
        var all=LegacyExecutionProjection.runs(link,fixed,rootEvents(raw));var known=new LinkedHashMap<String,JsonNode>();for(var run:all)known.put(run.path("id").asText(),run);
        if(requestedRun!=null&&!known.containsKey(requestedRun))throw failure(404,"RUN_NOT_FOUND");
        var response=ConfigurationStore.JSON.createObjectNode();var items=response.putArray("items");String runId=null;long start=Long.parseLong(after),cursor=start;
        for(var event:raw){
            long sequence=event.path("seq").asLong();cursor=Math.max(cursor,sequence);String type=LegacyExecutionProjection.type(event);var payload=event.path("payload");
            if(type.equals("session.run_started"))runId=payload.path("run_id").asText();
            if(runId==null||!known.containsKey(runId)||sequence<=start||requestedRun!=null&&!requestedRun.equals(runId))continue;
            if(type.equals("agent.message")&&!isRootOutput(event))continue;
            String exposed=switch(type){
                case "session.run_started"->"run.started";
                case "agent.message"->"agent.output.completed";
                case "session.error"->"run.failed";
                case "session.status_idle","session.status_terminated"->"run."+known.get(runId).path("status").asText();
                case "session.interrupted"->switch(payload.path("status").asText()){case "interrupt_requested"->"run.cancel_requested";case "interrupted"->"run.cancelled";default->null;};
                default->null;
            };
            if(exposed==null)continue;
            var item=items.addObject().put("schemaVersion","agent-event/0.1.0").put("eventId",event.path("id").asText()).put("eventType",exposed).put("runId",runId).put("eventSequence",Long.toString(sequence));
            String time=LegacyExecutionProjection.time(event);if(time!=null)item.put("occurredAt",time);var safe=item.putObject("payload");
            if(type.equals("agent.message")&&payload.path("text").isTextual())safe.put("output",payload.path("text").asText());
            if(type.equals("session.error"))safe.put("code","OFFICIAL_EXECUTION_FAILED").put("message","智能体执行失败，请稍后重试或联系管理员");
        }
        response.put("nextCursor",Long.toString(cursor)).putNull("run");var selected=requestedRun==null?(all.isEmpty()?null:all.get(all.size()-1)):known.get(requestedRun);
        if(selected!=null)response.set("run",safeRun(selected));return response;
    }
    private static boolean isRootOutput(JsonNode event){return event.path("source").asText("").isBlank()&&event.at("/payload/source").asText("").isBlank()&&event.at("/payload/member_instance_id").asText("").isBlank();}
    private static ArrayNode rootEvents(JsonNode raw){var result=ConfigurationStore.JSON.createArrayNode();for(var event:raw)if(!LegacyExecutionProjection.type(event).equals("agent.message")||isRootOutput(event))result.add(event);return result;}
    private static JsonNode safeRun(JsonNode source){var result=ConfigurationStore.JSON.createObjectNode();for(String field:List.of("id","sessionId","input","status","result","createdAt","lastSequence"))if(source.has(field))result.set(field,source.get(field));return result;}
    private static ConfigurationStore.Failure failure(int status,String code){return new ConfigurationStore.Failure(status,code);}
}
