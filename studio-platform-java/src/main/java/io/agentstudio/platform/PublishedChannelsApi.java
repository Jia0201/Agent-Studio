package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import java.util.*;

/** Web publication consumption; immutable official sessions remain owned by their login scope. */
final class PublishedChannelsApi {
 final Resources resources;final PublishedExecution execution;
 PublishedChannelsApi(Resources resources,PublishedExecution execution){this.resources=resources;this.execution=execution;}
 AccountApi.Result handle(HttpExchange x,Accounts.Actor actor)throws Exception{
  String[] p=x.getRequestURI().getPath().split("/");
  if(p.length!=5||!p[2].equals("agent-deployments")||!p[4].equals("runs"))return null;
  if(!x.getRequestMethod().equals("POST"))throw fail(405,"METHOD_NOT_ALLOWED");
  String deployment=LegacyDefinitions.uuid(p[3]);var input=PlatformServer.body(x);fields(input,"input","sessionId");
  String key=AgentPublications.key(x.getRequestHeaders().getFirst("Idempotency-Key"));
  var pointer=resources.db.read(c->one(c,"SELECT agent_id FROM studio_v2_agent_deployment WHERE id=? AND tenant_id=? AND space_id=? AND user_id=?",deployment,actor.tenantId(),actor.spaceId(),actor.userId()));
  if(pointer==null)throw fail(404,"AGENT_DEPLOYMENT_NOT_FOUND");
  return new AccountApi.Result(202,execution.send(actor,text(pointer,"agent_id"),input.hasNonNull("sessionId")?LegacyDefinitions.uuid(input.path("sessionId").asText()):null,required(input,"input",32768),ConfigurationStore.hash("web:"+deployment+":"+key)));
 }
}
