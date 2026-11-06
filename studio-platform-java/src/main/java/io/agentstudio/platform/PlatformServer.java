package io.agentstudio.platform;

import com.sun.net.httpserver.*;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Independently executable platform API. No model execution or ReAct implementation. */
public final class PlatformServer implements AutoCloseable {
    public record Principal(String tenantId, String workspaceId, String userId) {
        public Principal {
            for (String id : List.of(tenantId,workspaceId,userId)) if (!id.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid identity");
        }
    }
    private final HttpServer server;
    private final ExecutorService executor;
    private final ScheduledExecutorService streamChecks=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"studio-stream-authorization");t.setDaemon(true);return t;});
    private final ConfigurationStore store;
    private final Map<String, Principal> principals;
    private final ExecutionLinks execution;
    private final AccountApi accounts;
    public PlatformServer(int port, ConfigurationStore store, Map<String,Principal> principals) throws Exception {
        this(port,store,principals,null);
    }
    public PlatformServer(int port, ConfigurationStore store, Map<String,Principal> principals,ExecutionLinks execution) throws Exception {
        this(port,store,principals,execution,null);
    }
    PlatformServer(int port, ConfigurationStore store, Map<String,Principal> principals,ExecutionLinks execution,AccountApi accounts) throws Exception {
        this.store = store; this.principals = Map.copyOf(principals);
        this.execution=execution;
        this.accounts=accounts;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",port),64);
        executor = new ThreadPoolExecutor(4,16,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(64),new ThreadPoolExecutor.AbortPolicy());
        server.setExecutor(executor); server.createContext("/",this::handle);
    }
    public void start() { server.start(); }
    public int port() { return server.getAddress().getPort(); }
    void modelCredentials(InternalModelAccess handler){server.createContext("/internal/agent-models/",handler);}
    private void handle(HttpExchange exchange) {
        String requestId = UUID.randomUUID().toString(); long started = System.nanoTime(); int status = 500;
        try {
            String path = exchange.getRequestURI().getPath(); String method = exchange.getRequestMethod();
            Object response;
            if(ExternalAgentApi.owns(path)){if(accounts==null||accounts.externalAgents==null)throw new ConfigurationStore.Failure(503,"AGENT_RUNTIME_UNAVAILABLE");accounts.externalAgents.stream(exchange);status=200;return;}
            if (path.equals("/healthz") && method.equals("GET")) { status = 200; response = Map.of("status","up","service","studio-platform-java"); }
            else if(path.startsWith("/api/")){if(accounts==null)throw new ConfigurationStore.Failure(503,"ACCOUNT_SERVICE_NOT_CONFIGURED");
                if(accounts.modelApi!=null&&path.matches("/api/runs/[A-Za-z0-9_-]{1,64}/events")&&method.equals("GET")){accounts.csrf(exchange);var actor=accounts.actor(exchange);status=200;accounts.modelApi.events(exchange,actor,path.split("/")[3]);return;}
                var result=accounts.handle(exchange);status=result.status();response=result.body();}
            else {
                Principal principal = authenticate(exchange.getRequestHeaders().getFirst("Authorization"));
                boolean accountAuthentication=principal==null;
                if(principal==null&&accounts!=null){accounts.csrf(exchange);principal=accounts.actor(exchange).principal();}
                if (principal == null) throw new ConfigurationStore.Failure(401,"UNAUTHENTICATED");
                if(path.matches("/v2/sessions/[A-Za-z0-9_-]{1,64}/events/stream") && method.equals("GET")) {
                    requireExecution();String query=exchange.getRequestURI().getRawQuery();
                    if(query!=null && !query.matches("after=[0-9]{1,18}"))throw new ConfigurationStore.Failure(400,"INVALID_CURSOR");
                    long after=Long.parseLong(query==null?"0":query.substring(6));String last=exchange.getRequestHeaders().getFirst("Last-Event-ID");
                    if(last!=null){if(!last.matches("[0-9]{1,18}"))throw new ConfigurationStore.Failure(400,"INVALID_CURSOR");after=Math.max(after,Long.parseLong(last));}
                    Principal initialPrincipal=principal;
                    AuthorizedStreamRelay.Authorization authorization=accountAuthentication?()->accounts.actor(exchange).principal().equals(initialPrincipal):null;
                    try(var stream=execution.stream(principal,path.split("/")[3],Long.toString(after))){
                        if(authorization!=null&&!authorization.valid())throw new ConfigurationStore.Failure(401,"UNAUTHENTICATED");
                        status=200;exchange.getResponseHeaders().set("Content-Type","text/event-stream");exchange.getResponseHeaders().set("Cache-Control","no-store");exchange.sendResponseHeaders(200,0);
                        try {AuthorizedStreamRelay.copy(stream,exchange.getResponseBody(),authorization,streamChecks,15000);}
                        catch(java.io.IOException disconnected){/* Never re-dispatch a run after disconnect. */}
                    }
                    return;
                }
                if (path.equals("/v2/agents") && method.equals("POST")) { response = store.save(principal,null,null,exchange.getRequestHeaders().getFirst("Idempotency-Key"),body(exchange)); status = 201; }
                else if(path.equals("/v2/agents") && method.equals("GET")){response=store.list(principal);status=200;}
                else if(path.equals("/v2/resources") && method.equals("GET")){
                    requireExecution();String query=exchange.getRequestURI().getRawQuery();
                    if(query!=null && !query.matches("agentId=[A-Za-z0-9_-]{1,64}"))throw new ConfigurationStore.Failure(400,"INVALID_AGENT_ID");
                    response=execution.resources(principal,query==null?null:query.substring(8));status=200;
                }
                else if (path.matches("/v2/agents/[A-Za-z0-9_-]{1,64}(/revisions/[1-9][0-9]{0,18})?")) {
                    String[] segments = path.split("/"); String id = segments[3];
                    if (method.equals("GET")) { response = store.get(principal,id,segments.length == 6 ? Long.valueOf(segments[5]) : null); status = 200; }
                    else if (method.equals("PUT") && segments.length == 4) {
                        String query = exchange.getRequestURI().getRawQuery();
                        if (query == null || !query.matches("expectedRevision=[1-9][0-9]{0,17}")) throw new ConfigurationStore.Failure(400,"EXPECTED_REVISION_REQUIRED");
                        response = store.save(principal,id,Long.valueOf(query.substring(17)),exchange.getRequestHeaders().getFirst("Idempotency-Key"),body(exchange)); status = 200;
                    } else throw new ConfigurationStore.Failure(405,"METHOD_NOT_ALLOWED");
                } else if(path.equals("/v2/sessions") && method.equals("POST")) {
                    requireExecution();var input=body(exchange);String revision=input.path("configurationRevision").asText();
                    if(!revision.matches("[1-9][0-9]{0,17}") || !input.path("agentId").asText().matches("[A-Za-z0-9_-]{1,64}"))throw new ConfigurationStore.Failure(400,"INVALID_SESSION_CONFIGURATION");
                    response=execution.createSession(principal,input.path("agentId").asText(),Long.parseLong(revision),exchange.getRequestHeaders().getFirst("Idempotency-Key"));status=201;
                } else if(path.matches("/v2/sessions/[A-Za-z0-9_-]{1,64}(/(events|messages|cancel|evidence))?")) {
                    requireExecution();String[] segments=path.split("/");String id=segments[3];
                    if(segments.length==4 && method.equals("GET")){response=execution.session(principal,id);status=200;}
                    else if(segments.length==5 && segments[4].equals("evidence") && method.equals("GET")){response=execution.evidence(principal,id);status=200;}
                    else if(segments.length==5 && segments[4].equals("events") && method.equals("GET")) {
                        String query=exchange.getRequestURI().getRawQuery();
                        if(query!=null && !query.matches("after=[0-9]{1,18}"))throw new ConfigurationStore.Failure(400,"INVALID_CURSOR");
                        response=execution.events(principal,id,query==null?null:query.substring(6));status=200;
                    } else if(segments.length==5 && segments[4].equals("messages") && method.equals("POST")) {
                        response=execution.send(principal,id,exchange.getRequestHeaders().getFirst("Idempotency-Key"),body(exchange).path("text").asText());status=202;
                    } else if(segments.length==5 && segments[4].equals("cancel") && method.equals("POST")) {
                        response=execution.cancel(principal,id,body(exchange).path("runId").asText());status=202;
                    } else throw new ConfigurationStore.Failure(405,"METHOD_NOT_ALLOWED");
                } else throw new ConfigurationStore.Failure(404,"NOT_FOUND");
            }
            if(response instanceof AccountApi.StreamBinary stream){writeStream(exchange,status,stream);}else if(response instanceof AccountApi.Binary binary){exchange.getResponseHeaders().set("Content-Type",binary.type());exchange.getResponseHeaders().set("Cache-Control","private, no-store");exchange.getResponseHeaders().set("X-Content-Type-Options","nosniff");exchange.sendResponseHeaders(status,binary.bytes().length);exchange.getResponseBody().write(binary.bytes());}else reply(exchange,status,response,requestId);
        } catch (ConfigurationStore.Failure e) { status = e.status; if(status==413)exchange.getResponseHeaders().set("Connection","close"); reply(exchange,status,Map.of("error",e.getMessage(),"code",e.getMessage(),"message",errorMessage(e.getMessage())),requestId); }
        catch (Exception e) { status=500; reply(exchange,status,Map.of("error","PLATFORM_UNAVAILABLE"),requestId); System.err.println("platform_error requestId=" + requestId + " type=" + e.getClass().getSimpleName()); }
        finally { exchange.close(); System.out.println("platform_request requestId=" + requestId + " path=" + exchange.getRequestURI().getPath().replaceAll("[\\r\\n]", "") + " method=" + exchange.getRequestMethod() + " status=" + status + " durationMs=" + (System.nanoTime()-started)/1_000_000); }
    }
    private static void writeStream(HttpExchange exchange,int status,AccountApi.StreamBinary response)throws Exception{
        try(response){
            exchange.getResponseHeaders().set("Content-Type",response.type());exchange.getResponseHeaders().set("Cache-Control","private, no-store");exchange.getResponseHeaders().set("X-Content-Type-Options","nosniff");
            exchange.sendResponseHeaders(status,response.length());long remaining=response.length();byte[] buffer=new byte[65536];
            while(remaining>0){int count=response.stream().read(buffer,0,(int)Math.min(buffer.length,remaining));if(count<0)throw new java.io.EOFException("ASSET_READ_INCOMPLETE");if(count==0)continue;exchange.getResponseBody().write(buffer,0,count);remaining-=count;}
        }
    }
    private void requireExecution(){if(execution==null)throw new ConfigurationStore.Failure(503,"OFFICIAL_SERVICE_NOT_CONFIGURED");}
    private Principal authenticate(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) return null;
        byte[] candidate = authorization.substring(7).getBytes(StandardCharsets.UTF_8);
        for (var entry : principals.entrySet()) if (MessageDigest.isEqual(candidate,entry.getKey().getBytes(StandardCharsets.UTF_8))) return entry.getValue();
        return null;
    }
    static String errorMessage(String code){return switch(code){case "ANTHROPIC_MAX_TOKENS_REQUIRED"->"Anthropic 成员模型需要设置大于 0 的 max_tokens，请在模型参数中配置输出上限";case "AGENT_PARAMETER_UNSUPPORTED"->"当前成员模型协议不支持已选参数，请检查成员的模型参数";case "INVALID_MODEL_REQUEST_TIMEOUT"->"模型请求超时不能小于 1000 毫秒；超过 600000 毫秒（600 秒）的旧配置会自动收敛到 600000 毫秒，不报 422";case "CANCEL_RESULT_UNKNOWN"->"取消请求结果未知，请查看运行状态；不会重复发送取消指令";case "DELIVERY_RESULT_UNKNOWN"->"提交结果未知，请核对原请求；不会自动重复执行";case "UNAUTHENTICATED"->"请登录后继续";case "LOGIN_FAILED"->"手机号或密码错误";case "CAPTCHA_INVALID"->"验证码错误、已使用或已过期，请刷新后重试";case "API_NOT_MIGRATED"->"此功能服务尚未接入";case "RATE_LIMITED"->"请求过于频繁，请稍后重试";case "LAST_ADMIN_REQUIRED"->"必须保留至少一名启用的管理员";case "RESOURCE_NOT_FOUND"->"资源不存在或无权访问";case "RESOURCE_VERSION_CONFLICT"->"内容已被修改，请刷新后重试";case "ACCOUNT_EXISTS"->"账号已存在，不会覆盖密码";case "CROSS_ORIGIN_DENIED"->"跨源请求已拒绝";default->"操作未完成（"+code+"）";};}
    static com.fasterxml.jackson.databind.JsonNode body(HttpExchange exchange) throws Exception {
        return body(exchange,1_048_576);
    }
    static com.fasterxml.jackson.databind.JsonNode body(HttpExchange exchange,int maximumBytes) throws Exception {
        if (!Optional.ofNullable(exchange.getRequestHeaders().getFirst("Content-Type")).orElse("").startsWith("application/json")) throw new ConfigurationStore.Failure(415,"JSON_REQUIRED");
        byte[] bytes = exchange.getRequestBody().readNBytes(maximumBytes+1);
        if (bytes.length > maximumBytes) throw new ConfigurationStore.Failure(413,"BODY_TOO_LARGE");
        try { var value=ConfigurationStore.JSON.readTree(bytes);if(value==null || !value.isObject())throw new ConfigurationStore.Failure(400,"JSON_OBJECT_REQUIRED");return value; } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new ConfigurationStore.Failure(400,"INVALID_JSON"); }
    }
    private static void reply(HttpExchange exchange, int status, Object response, String requestId) {
        try {
            byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("Content-Type","application/json; charset=utf-8"); exchange.getResponseHeaders().set("Cache-Control","no-store"); exchange.getResponseHeaders().set("X-Request-ID",requestId);
            exchange.sendResponseHeaders(status,bytes.length); exchange.getResponseBody().write(bytes);
        } catch (java.io.IOException ignored) { /* Client disconnect is not a reason to repeat a mutation. */ }
    }
    @Override public void close() { server.stop(0); executor.shutdownNow(); streamChecks.shutdownNow(); }
}
