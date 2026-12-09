package io.agentstudio.platform;
import static io.agentstudio.platform.Jdbc.*;
import com.sun.net.httpserver.HttpExchange;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Existing workbench authentication is enforced before this management-only route. */
final class McpWorkspaceApi {
    final McpWorkspace workspaces;
    McpWorkspaceApi(McpWorkspace workspaces){this.workspaces=workspaces;}
    AccountApi.Result directory(HttpExchange x,WorkspaceDirectory.Scope scope)throws Exception {
        var query=AccountApi.query(x.getRequestURI().getRawQuery());
        x.getResponseHeaders().set("Cache-Control","private, no-store");
        if(!Set.of("search","sourceType","status","page","pageSize").containsAll(query.keySet()))throw fail(400,"INVALID_QUERY");return AccountApi.ok(workspaces.list(scope,query.getOrDefault("search",""),query.getOrDefault("sourceType",""),query.getOrDefault("status",""),integer(query,"page",1),integer(query,"pageSize",12)));
    }
    AccountApi.Result handle(HttpExchange x,Accounts.Actor actor)throws Exception {
        String path=x.getRequestURI().getPath();if(!path.equals("/api/studio/mcp-workspaces")&&!path.startsWith("/api/studio/mcp-workspaces/"))return null;
        String method=x.getRequestMethod();var query=AccountApi.query(x.getRequestURI().getRawQuery());String[] p=path.split("/");String key=x.getRequestHeaders().getFirst("Idempotency-Key");x.getResponseHeaders().set("Cache-Control","no-store");
        if(!method.equals("GET")&&!query.isEmpty())throw fail(400,"INVALID_QUERY");
        if(p.length==4){if(method.equals("GET")){return directory(x,WorkspaceDirectory.Scope.member(actor));}if(method.equals("POST"))return new AccountApi.Result(201,workspaces.save(actor,null,null,PlatformServer.body(x),key));}
        if(p.length<5)throw fail(404,"MCP_WORKSPACE_ROUTE_NOT_FOUND");String id=LegacyDefinitions.uuid(p[4]);
        if(p.length==5){if(method.equals("GET")){empty(query);return AccountApi.ok(workspaces.detail(actor,id));}if(method.equals("PATCH")){String revision=x.getRequestHeaders().getFirst("If-Match");if(revision==null)throw fail(428,"IF_MATCH_REQUIRED");revision=revision.replaceAll("^\"|\"$","");return AccountApi.ok(workspaces.save(actor,id,McpWorkspace.revision(node(Map.of("expectedRevision",revision))),PlatformServer.body(x),key));}}
        if(p.length==6&&method.equals("POST")){var input=PlatformServer.body(x);return switch(p[5]){case "discover"->AccountApi.ok(workspaces.discover(actor,id,input,key));case "publish"->AccountApi.ok(workspaces.publish(actor,id,input,key));case "test-calls"->{var receipt=workspaces.test(actor,id,input,key);if(receipt.path("state").asText().equals("unknown")){var unknown=(com.fasterxml.jackson.databind.node.ObjectNode)receipt.deepCopy();unknown.put("error","TOOL_RESULT_UNKNOWN");yield new AccountApi.Result(409,unknown);}yield AccountApi.ok(receipt);}case "examples"->new AccountApi.Result(201,workspaces.example(actor,id,input,key));case "output-candidates"->new AccountApi.Result(201,workspaces.candidate(actor,id,input,key));case "apply-output"->AccountApi.ok(workspaces.apply(actor,id,input,key));default->throw fail(404,"MCP_WORKSPACE_ROUTE_NOT_FOUND");};}
        if(method.equals("GET")&&p.length>=6&&p[5].equals("versions")){empty(query);if(p.length==6)return AccountApi.ok(workspaces.versions(actor,id));if(p.length==7)return AccountApi.ok(workspaces.version(actor,id,p[6]));}
        if(method.equals("GET")&&p.length==6&&p[5].equals("export")){empty(query);return AccountApi.ok(workspaces.export(actor,id));}
        if(method.equals("GET")&&p.length>=6&&p[5].equals("test-calls")){if(p.length==7){empty(query);return AccountApi.ok(workspaces.operation(actor,id,p[6]));}if(p.length==6){if(query.containsKey("requestKey")){if(query.size()!=1)throw fail(400,"INVALID_QUERY");return AccountApi.ok(workspaces.operationByKey(actor,id,query.get("requestKey")));}if(!Set.of("cursor","limit").containsAll(query.keySet()))throw fail(400,"INVALID_QUERY");return AccountApi.ok(workspaces.operations(actor,id,query.getOrDefault("cursor","0"),integer(query,"limit",20)));}}
        throw fail(405,"METHOD_NOT_ALLOWED");
    }
    static void empty(Map<String,String> query){if(!query.isEmpty())throw fail(400,"INVALID_QUERY");}
    static int integer(Map<String,String> query,String name,int fallback){try{String value=query.get(name);if(value==null)return fallback;if(!value.matches("[0-9]{1,8}"))throw new IllegalArgumentException();return Integer.parseInt(value);}catch(Exception invalid){throw fail(400,"INVALID_PAGINATION");}}
}
