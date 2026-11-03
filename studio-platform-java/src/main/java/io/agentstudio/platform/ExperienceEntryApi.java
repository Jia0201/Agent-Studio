package io.agentstudio.platform;
import static io.agentstudio.platform.Jdbc.*;
import com.sun.net.httpserver.HttpExchange;

/** Public entry policy only; no private prompts, model configuration, keys or execution evidence. */
final class ExperienceEntryApi {
 final ExperienceApplications experiences;
 ExperienceEntryApi(ExperienceApplications experiences){this.experiences=experiences;}
 AccountApi.Result handle(HttpExchange x)throws Exception{
  String path=x.getRequestURI().getPath();if(!path.matches("/api/mobile/experiences/[^/]+/entry"))return null;
  if(!x.getRequestMethod().equals("GET"))throw fail(405,"METHOD_NOT_ALLOWED");if(x.getRequestURI().getRawQuery()!=null)throw fail(400,"INVALID_QUERY");
  var snapshot=experiences.published(LegacyDefinitions.uuid(path.split("/")[4]));var p=snapshot.publication();
  x.getResponseHeaders().set("Cache-Control","no-store");var out=ConfigurationStore.JSON.createObjectNode().put("experienceId",snapshot.experienceId()).put("accessMode",p.path("accessMode").asText()).put("name",p.at("/presentation/document/name").asText());out.set("embedOrigins",p.path("embedOrigins"));return AccountApi.ok(out);
 }
}
