package io.agentstudio.platform;
import static io.agentstudio.platform.Jdbc.*;
import com.sun.net.httpserver.HttpExchange;
final class PublicationApi {
 final AgentPublications publications;
 PublicationApi(ConfigurationStore store,Resources resources,AgentPublications.Prepare prepare){publications=new AgentPublications(store,resources,prepare);}
 Object decorate(Accounts.Actor actor,Object body)throws Exception{
  if(body==null)return null;var value=node(body);var summaries=new java.util.ArrayList<com.fasterxml.jackson.databind.node.ObjectNode>();if(value.path("application").isObject()&&value.path("application").has("currentDraftRevision"))summaries.add((com.fasterxml.jackson.databind.node.ObjectNode)value.path("application"));for(var item:value.path("items"))if(item.isObject()&&item.has("currentDraftRevision"))summaries.add((com.fasterxml.jackson.databind.node.ObjectNode)item);publications.decorateAll(actor,summaries);return value;
 }
 AccountApi.Result handle(HttpExchange x,Accounts.Actor actor)throws Exception{
  String[] p=x.getRequestURI().getPath().substring(4).split("/");String method=x.getRequestMethod();
  if(p.length==4&&p[1].equals("agent-applications")){String agent=LegacyDefinitions.uuid(p[2]);if(p[3].equals("versions")&&method.equals("GET"))return AccountApi.ok(publications.versions(actor,agent));if(p[3].equals("releases")&&method.equals("GET"))return AccountApi.ok(publications.releases(actor,agent));if(p[3].equals("publish")&&method.equals("POST"))return AccountApi.ok(publications.publish(actor,agent,PlatformServer.body(x),x.getRequestHeaders().getFirst("Idempotency-Key")));}
  if(p.length==4&&p[1].equals("agent-deployments")&&p[3].equals("rollback")&&method.equals("POST"))return AccountApi.ok(publications.rollback(actor,LegacyDefinitions.uuid(p[2]),PlatformServer.body(x),x.getRequestHeaders().getFirst("Idempotency-Key")));
  return null;
 }
}
