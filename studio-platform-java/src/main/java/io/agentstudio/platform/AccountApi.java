package io.agentstudio.platform;
import static io.agentstudio.platform.Jdbc.*;
import com.sun.net.httpserver.HttpExchange;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/** Compatibility HTTP boundary for the existing workbench; business authority is Java/MySQL. */
final class AccountApi {
 AccountAssets assets;
 ModelApi modelApi;
 AgentApplicationsApi agentApplications;
 PublicationApi publications;
 MobileExperienceApi mobileExperience;
 StudioDirectoryApi studioDirectory;
 DesignDocumentsApi designDocuments;
 MobileChannelApi mobileChannel;
 PublishedChannelsApi publishedChannels;
 ExternalAgentApi externalAgents;
 RuntimeResourcesApi runtimeResources;
 SkillPackagesApi skillPackages;
 SkillWorkspaceApi skillWorkspaces;
 AgentIconsApi agentIcons;
 AgentTestingApi agentTesting;
 ArtifactApi artifacts;
 ExperienceCardsApi experienceCards;
 McpManagementApi mcpManagement;
 McpWorkspaceApi mcpWorkspaces;
 McpWorkspaceCredentialApi mcpCredentials;
 ExperienceApplicationsApi experienceApplications;
 ExperienceConsumerApi experienceConsumer;
 ExperienceChannelApi experienceChannel;
 ExperienceEntryApi experienceEntry;
 final Accounts accounts;final Tenants tenants;final Resources resources;final Set<String> origins;final boolean secureCookie;
 AccountApi(Accounts accounts,Resources resources,Set<String> origins,boolean secureCookie){this.accounts=accounts;this.tenants=new Tenants(accounts.db);this.resources=resources;this.origins=Set.copyOf(origins);this.secureCookie=secureCookie;}
 record Binary(byte[] bytes,String type){}
 record StreamBinary(java.io.InputStream stream,String type,long length,AutoCloseable source)implements AutoCloseable{
  public void close()throws Exception{source.close();}
 }
 record Result(int status,Object body){}
 void csrf(HttpExchange x){if(!Set.of("GET","HEAD","OPTIONS").contains(x.getRequestMethod())&&(!origins.contains(Objects.toString(x.getRequestHeaders().getFirst("Origin"),""))||!"1".equals(x.getRequestHeaders().getFirst("X-Studio-Request"))))throw fail(403,"CROSS_ORIGIN_DENIED");}
 static String cookie(HttpExchange x,String name){String raw=x.getRequestHeaders().getFirst("Cookie");if(raw!=null)for(String pair:raw.split(";")){String[] p=pair.trim().split("=",2);if(p.length==2&&p[0].equals(name))return p[1].replaceAll("^\"|\"$", "");}return null;}
 private void cookie(HttpExchange x,String name,String value,int age){x.getResponseHeaders().add("Set-Cookie",name+"="+value+"; Path=/; HttpOnly; SameSite=Strict; Max-Age="+age+(secureCookie?"; Secure":""));}
 Accounts.Actor actor(HttpExchange x)throws Exception{Accounts.Actor a=accounts.authenticate(cookie(x,"studio_session"));if(a==null)throw fail(401,"UNAUTHENTICATED");return a;}
 Result handle(HttpExchange x)throws Exception{
  if(experienceEntry!=null){var result=experienceEntry.handle(x);if(result!=null)return result;}
  if(experienceConsumer!=null){var result=experienceConsumer.handlePublic(x);if(result!=null)return result;}
  if(experienceChannel!=null&&ExperienceChannelApi.owns(x.getRequestURI().getPath()))return experienceChannel.handle(x);
  if(mobileChannel!=null&&MobileChannelApi.owns(x.getRequestURI().getPath()))return mobileChannel.handleChannel(x);
  csrf(x);String path=x.getRequestURI().getPath().substring(4),method=x.getRequestMethod();Map<String,String> query=query(x.getRequestURI().getRawQuery());String[] p=path.split("/");
  if(path.equals("/auth/captcha")&&method.equals("GET")){var c=accounts.captcha(cookie(x,"studio_challenge"),cookie(x,"studio_browser"),x.getRemoteAddress().getAddress().getHostAddress());cookie(x,"studio_challenge",c.id(),120);cookie(x,"studio_browser",c.browser(),86400);return ok(Map.of("challengeId",c.id(),"image",c.image(),"expiresIn",120));}
  if(path.equals("/auth/login/password")&&method.equals("POST")){
   cookie(x,"studio_challenge","",0);
   boolean include=Boolean.parseBoolean(System.getenv("STUDIO_MYSQL_LOGIN_ENTRY_V1"))
       &&"1".equals(x.getRequestHeaders().getFirst("X-Studio-Resource-Entry"))&&skillWorkspaces!=null&&mcpWorkspaces!=null&&mobileExperience!=null;
   var login=accounts.login(PlatformServer.body(x),cookie(x,"studio_challenge"),cookie(x,"studio_browser"),cookie(x,"studio_session"),x.getRemoteAddress().getAddress().getHostAddress(),include);
   cookie(x,"studio_session",login.token(),86400);
   var result=new LinkedHashMap<String,Object>();result.put("ok",true);result.put("actor",accounts.me(login.actor()));
   if(!login.directory().isEmpty()){
    var first=login.directory().get(0);var actor=login.actor();
    if(actor.userId().equals(text(first,"user_id"))&&actor.tenantId().equals(text(first,"tenant_id"))&&actor.spaceId().equals(text(first,"space_id"))){
     try{result.put("entry",ResourceEntry.present(this,actor,login.directory()));}
     catch(Exception unavailable){System.err.println("login_directory unavailable");}
    }
   }
   x.getResponseHeaders().set("Cache-Control","private, no-store");
   return ok(result);
  }
  if(method.equals("GET")){
   if(path.equals("/me")||path.equals("/me/avatar")){
    var profile=accounts.profileRow(WorkspaceDirectory.Scope.session(cookie(x,"studio_session")));
    if(path.equals("/me"))return ok(Accounts.profile(profile));
    if(assets==null)throw fail(503,"ASSET_STORE_UNAVAILABLE");
    return assets.read(x,profile);
   }
   String kind=switch(path){
    case "/providers"->"provider";case "/credentials"->"credential";case "/deployments"->"deployment";
    case "/agent-resources"->"agent-resource";
    case "/studio/design-documents"->designDocuments==null?null:DesignDocumentsApi.KINDS.get(query.getOrDefault("kind","mobile_home"));
    default->null;
   };
   if(kind!=null){
    var items=resources.privateLists(WorkspaceDirectory.Scope.session(cookie(x,"studio_session")),kind).get(kind);
    if(path.equals("/studio/design-documents"))return ok(Map.of("items",items.stream().map(designDocuments::record).toList()));
    return ok(path.equals("/agent-resources")?Map.of("items",items):items);
   }
   if(agentApplications!=null && path.equals("/agent-applications"))
    return ok(agentApplications.list(WorkspaceDirectory.Scope.session(cookie(x,"studio_session")),query,publications!=null));
   if(path.equals("/agent-model-options"))return ok(resources.modelOptions(WorkspaceDirectory.Scope.session(cookie(x,"studio_session"))));
   if(path.equals("/studio/overview") && studioDirectory!=null && "totals".equals(query.get("section")))
    return ok(studioDirectory.homeTotals(WorkspaceDirectory.Scope.session(cookie(x,"studio_session"))));
   if(path.equals("/studio/resource-entry") && skillWorkspaces!=null && mcpWorkspaces!=null && mobileExperience!=null){
    x.getResponseHeaders().set("Cache-Control","private, no-store");
    return ok(ResourceEntry.read(this,WorkspaceDirectory.Scope.session(cookie(x,"studio_session"))));
   }
   if(mobileExperience!=null && path.equals("/studio/design-documents") && query.getOrDefault("kind","mobile_home").equals("mobile_home")){
    x.getResponseHeaders().set("Cache-Control","private, no-store");
    return ok(Map.of("items",mobileExperience.homes.directory(WorkspaceDirectory.Scope.session(cookie(x,"studio_session")),null)));
   }
   if(mobileExperience!=null && p.length==5 && p[1].equals("studio") && p[2].equals("mobile-homes") && p[4].equals("versions")){
    var scope=WorkspaceDirectory.Scope.session(cookie(x,"studio_session"));
    return ok(Map.of("items",mobileExperience.homes.directory(scope,LegacyDefinitions.uuid(p[3]),true)));
   }
   if(mobileExperience!=null && p.length==4 && p[1].equals("studio") && p[2].equals("mobile-homes") && !p[3].equals("initialize")){
    var scope=WorkspaceDirectory.Scope.session(cookie(x,"studio_session"));
    x.getResponseHeaders().set("Cache-Control","private, no-store");
    var items=mobileExperience.homes.directory(scope,LegacyDefinitions.uuid(p[3]));
    if(items.isEmpty())throw fail(404,"RESOURCE_NOT_FOUND");
    return ok(items.get(0));
   }
   if(skillWorkspaces!=null && path.equals("/skill-workspaces"))return skillWorkspaces.directory(x,WorkspaceDirectory.Scope.session(cookie(x,"studio_session")));
   if(mcpWorkspaces!=null && path.equals("/studio/mcp-workspaces"))return mcpWorkspaces.directory(x,WorkspaceDirectory.Scope.session(cookie(x,"studio_session")));
  }
  var a=actor(x);
  if(experienceConsumer!=null){var result=experienceConsumer.handleManagement(x,a);if(result!=null)return result;}
  if(experienceChannel!=null){var result=experienceChannel.management(x,a);if(result!=null)return result;}
  if(experienceApplications!=null){var result=experienceApplications.handle(x,a);if(result!=null)return result;}
  if(experienceCards!=null){var result=experienceCards.handle(x,a);if(result!=null)return result;}
  if(agentTesting!=null){var result=agentTesting.handle(x,a);if(result!=null)return result;}
  if(artifacts!=null){var result=artifacts.handle(x,a);if(result!=null)return result;}
  if(agentIcons!=null){var result=agentIcons.handle(x,a);if(result!=null)return result;}
  if(mcpManagement!=null){var result=mcpManagement.handle(x,a);if(result!=null)return result;}
  if(mcpCredentials!=null){var result=mcpCredentials.handle(x,a);if(result!=null)return result;}
  if(mcpWorkspaces!=null){var result=mcpWorkspaces.handle(x,a);if(result!=null)return result;}
  if(runtimeResources!=null){var result=runtimeResources.handle(x,a);if(result!=null)return result;}
  if(skillPackages!=null){var result=skillPackages.handle(x,a);if(result!=null)return result;}
  if(skillWorkspaces!=null){var result=skillWorkspaces.handle(x,a);if(result!=null)return result;}
  if(publishedChannels!=null){var result=publishedChannels.handle(x,a);if(result!=null)return result;}
  if(mobileChannel!=null){var result=mobileChannel.bootstrap(x,a);if(result!=null)return result;}
  if(modelApi!=null&&ModelApi.owns(path))return modelApi.handle(x,a);
  if(path.equals("/auth/me")&&method.equals("GET"))return ok(accounts.me(a));
  if(path.equals("/auth/logout")&&method.equals("POST")){accounts.logout(a);cookie(x,"studio_session","",0);return ok(Map.of("ok",true));}
  if(path.equals("/me/avatar")){if(assets==null)throw fail(503,"ASSET_STORE_UNAVAILABLE");if(method.equals("POST"))return ok(assets.upload(a,AccountAssets.multipart(x)));if(method.equals("DELETE"))return ok(assets.delete(a));}
  if(path.equals("/me/profile")&&method.equals("PATCH")){accounts.rename(a,PlatformServer.body(x));return ok(accounts.profile(a));}
  if(path.equals("/me/password")&&method.equals("POST")){var login=accounts.password(a,PlatformServer.body(x));cookie(x,"studio_session",login.token(),86400);return ok(Map.of("ok",true));}
  if(path.equals("/me/contexts")&&method.equals("GET"))return ok(accounts.contexts(a));
  if(path.equals("/me/context")&&method.equals("POST")){var body=PlatformServer.body(x);fields(body,"workspaceId");var login=accounts.switchSpace(a,required(body,"workspaceId",64));cookie(x,"studio_session",login.token(),86400);Object contexts=accounts.contexts(login.actor());JsonNode first=node(contexts).path("items");JsonNode selected=null;for(var item:first)if(item.path("workspaceId").asText().equals(login.actor().spaceId()))selected=item;return ok(Map.of("context",selected,"resetClientState",true));}
  if(path.equals("/admin/sessions/revoke")&&method.equals("POST"))return ok(tenants.revokeSessions(a,PlatformServer.body(x)));
  if(path.equals("/admin/members")&&method.equals("POST"))return ok(tenants.createUser(a,PlatformServer.body(x)));
  if(path.equals("/platform/tenants")){if(method.equals("GET"))return ok(tenants.listTenants(a));if(method.equals("POST"))return new Result(201,tenants.createTenant(a,PlatformServer.body(x),x.getRequestHeaders().getFirst("Idempotency-Key")));}
  if(p.length>=4&&p[1].equals("tenants")){
   String tenant=p[2];
   if(p.length==4&&p[3].equals("workspaces")){if(method.equals("GET"))return ok(tenants.spaces(a,tenant));if(method.equals("POST"))return new Result(201,tenants.createSpace(a,tenant,PlatformServer.body(x),x.getRequestHeaders().getFirst("Idempotency-Key")));}
   if(p.length==4&&p[3].equals("members")){if(method.equals("GET"))return ok(tenants.members(a,tenant,null,false));if(method.equals("POST"))return ok(tenants.addByPhone(a,tenant,PlatformServer.body(x)));}
   if(p.length==5&&p[3].equals("members")&&method.equals("PUT"))return ok(tenants.setMember(a,tenant,null,p[4],PlatformServer.body(x)));
   if(p.length>=5&&p[3].equals("workspaces")){String space=p[4];if(p.length==5&&method.equals("PATCH"))return ok(tenants.rename(a,tenant,space,PlatformServer.body(x)));if(p.length==6&&Set.of("members","candidates").contains(p[5])&&method.equals("GET"))return ok(tenants.members(a,tenant,space,p[5].equals("candidates")));if(p.length==7&&p[5].equals("members")&&method.equals("PUT"))return ok(tenants.setMember(a,tenant,space,p[6],PlatformServer.body(x)));}
  }
  if(path.equals("/agent-api-keys")){var keys=new AgentApiKeys(resources);if(method.equals("GET"))return ok(keys.list(a));if(method.equals("POST"))return new Result(201,keys.create(a,PlatformServer.body(x)));}
  if(path.equals("/agent-api-keys/options")&&method.equals("GET"))return ok(new AgentApiKeys(resources).options(a));
  if(p.length==3&&p[1].equals("agent-api-keys")&&method.equals("DELETE"))return ok(new AgentApiKeys(resources).revoke(a,p[2]));
  if(path.equals("/provider-catalog")&&method.equals("GET"))return ok(resources.catalog);
  if(p.length==4&&p[1].equals("provider-catalog")&&method.equals("POST")){var catalog=new ProviderCatalog(resources);if(p[3].equals("preview"))return ok(catalog.preview(p[2],PlatformServer.body(x)));if(p[3].equals("import"))return new Result(201,catalog.importConnection(a,p[2],PlatformServer.body(x)));}
  if(path.equals("/provider-connections/custom")&&method.equals("POST"))return new Result(201,resources.customConnection(a,PlatformServer.body(x)));
  if(path.equals("/providers")){if(method.equals("POST"))return new Result(201,resources.provider(a,null,PlatformServer.body(x)));}
  if(p.length==3&&p[1].equals("providers")&&method.equals("PUT"))return ok(resources.provider(a,p[2],PlatformServer.body(x)));
  if(path.equals("/credentials")){if(method.equals("POST"))return new Result(201,resources.credential(a,null,PlatformServer.body(x)));}
  if(p.length==3&&p[1].equals("credentials")&&method.equals("PATCH"))return ok(resources.credential(a,p[2],PlatformServer.body(x)));
  if(p.length==4&&p[1].equals("credentials")&&p[3].equals("test")&&method.equals("POST")){accounts.rate("credential-test:"+a.userId(),10);return ok(CredentialProbe.test(resources,a,p[2]));}
  if(path.equals("/deployments")){if(method.equals("POST"))return new Result(201,resources.deployment(a,null,PlatformServer.body(x)));}
  if(path.equals("/deployments/check")&&method.equals("POST"))return ok(resources.checkDeployment(a,PlatformServer.body(x)));
  if(p.length==3&&p[1].equals("deployments")&&method.equals("PUT"))return ok(resources.deployment(a,p[2],PlatformServer.body(x)));
  if(p.length==4&&p[1].equals("deployments")&&p[3].equals("parameter-settings")&&method.equals("GET"))return ok(resources.parameterSettings(a,p[2],query.getOrDefault("operation","chat")));
  if(p.length==4&&p[1].equals("deployments")&&p[3].equals("parameter-defaults")&&method.equals("PUT"))return ok(resources.parameterDefaults(a,p[2],PlatformServer.body(x)));
  if(path.equals("/agent-resources")){if(method.equals("POST"))return new Result(201,resources.agentResource(a,PlatformServer.body(x)));}
  if(path.equals("/prompt-templates")){if(method.equals("POST"))return new Result(201,resources.prompt(a,null,PlatformServer.body(x)));if(method.equals("GET"))return ok(PromptListing.list(resources,a,query));}
  if(p.length>=3&&p[1].equals("prompt-templates")){if(p.length==4&&p[3].equals("versions")&&method.equals("GET"))return ok(resources.versions(a,"prompt",p[2]));if(p.length==3){if(method.equals("GET"))return ok(resources.get(a,"prompt",p[2]));if(method.equals("PATCH"))return ok(resources.prompt(a,p[2],PlatformServer.body(x)));if(method.equals("DELETE"))return ok(resources.delete(a,"prompt",p[2]));}}
  if(studioDirectory!=null){var result=studioDirectory.handle(x,a);if(result!=null)return result;}
  if(designDocuments!=null){var result=designDocuments.handle(x,a);if(result!=null)return result;}
  if(mobileExperience!=null){var result=mobileExperience.handle(x,a);if(result!=null)return result;}
  if(publications!=null){var result=publications.handle(x,a);if(result!=null)return result;}
  if(agentApplications!=null){var result=agentApplications.handle(x,a);if(result!=null)return publications==null?result:new Result(result.status(),publications.decorate(a,result.body()));}
  throw fail(501,"API_NOT_MIGRATED");
 }
 static Result ok(Object body){return new Result(200,body);}
 static Map<String,String> query(String query){var out=new LinkedHashMap<String,String>();if(query!=null)for(String item:query.split("&")){String[] pair=item.split("=",2);String key=URLDecoder.decode(pair[0],StandardCharsets.UTF_8),value=pair.length==2?URLDecoder.decode(pair[1],StandardCharsets.UTF_8):"";if(out.put(key,value)!=null)throw fail(400,"DUPLICATE_QUERY_PARAMETER");}return out;}
}
