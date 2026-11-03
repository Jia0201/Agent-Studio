package io.agentstudio.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;

/** SDK protocol adapter. No Agent loop and no direct access to platform tables. */
public final class Gateway {
    public record Scope(String tenantId, String workspaceId, String applicationId) {
        public Scope {
            if (tenantId == null || workspaceId == null || applicationId == null ||
                tenantId.isBlank() || workspaceId.isBlank() || applicationId.isBlank()) throw new Failure("INVALID_SCOPE");
        }
    }
    /** Operator digest includes effective inherited authentication references, never secret values. */
    public static String httpToolApprovalDigest(com.fasterxml.jackson.databind.JsonNode source,String toolName){var descriptor=new ToolSources.Source(source);for(var tool:source.path("tools"))if(tool.path("name").asText().equals(toolName))return HttpToolAdapter.digest(ToolSources.effective(descriptor,tool));throw new Failure("TOOL_NOT_IN_CATALOG");}
    public record Catalog(List<McpSchema.Tool> tools, String hash) {}
    public record Binding(Scope scope, String connectionId, String revision, URI endpoint,
                          String credentialRef, Catalog catalog, Set<String> approvedTools,ToolSources.Source source) {
        public Binding(Scope scope,String connectionId,String revision,URI endpoint,String credentialRef,Catalog catalog,Set<String> approvedTools){this(scope,connectionId,revision,endpoint,credentialRef,catalog,approvedTools,null);}
    }
    public static final class Failure extends RuntimeException {
        public final String code;
        public Failure(String code) { super(code); this.code = code; }
    }
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final Set<URI> allowedEndpoints;
    private final Duration timeout;
    private final Function<String, String> credentials;
    private final OperationJournal journal;
    final ToolSources sources;

    public Gateway(Set<URI> allowedEndpoints, Duration timeout, java.nio.file.Path journal) { this(allowedEndpoints, timeout, System::getenv, journal); }
    public Gateway(Set<URI> allowedEndpoints, Duration timeout, Function<String, String> credentials, java.nio.file.Path journal) {
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(30)) > 0) throw new Failure("INVALID_TIMEOUT");
        this.allowedEndpoints = Set.copyOf(allowedEndpoints); this.timeout = timeout; this.credentials = credentials;
        this.journal = new OperationJournal(journal);
        this.sources=new ToolSources(this,this.allowedEndpoints);
        for (URI endpoint : allowedEndpoints) {
            if (endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getFragment() != null || endpoint.getQuery() != null ||
                !(endpoint.getScheme().equals("https") || endpoint.getScheme().equals("http") && endpoint.getHost().equals("127.0.0.1"))) throw new Failure("UNSAFE_ENDPOINT");
        }
    }
    private McpSyncClient connect(URI endpoint, String credentialRef) {return connect(endpoint,credentialRef,null);}
    McpSyncClient connectSource(URI endpoint,HttpToolAdapter.SecretHeader secret){return connect(endpoint,null,secret);}
    private McpSyncClient connect(URI endpoint,String credentialRef,HttpToolAdapter.SecretHeader override) {
        if (!allowedEndpoints.contains(endpoint)) throw new Failure("ENDPOINT_NOT_ALLOWED");
        var request = HttpRequest.newBuilder().timeout(timeout);
        if (credentialRef != null) {
            if (!credentialRef.matches("[A-Z][A-Z0-9_]{0,63}")) throw new Failure("INVALID_CREDENTIAL_REFERENCE");
            String secret = credentials.apply(credentialRef);
            if (secret == null || secret.isBlank()) throw new Failure("CREDENTIAL_UNAVAILABLE");
            request.header("Authorization", "Bearer " + secret);
        }
        if(override!=null)request.header(override.name(),override.value());
        var transport = HttpClientStreamableHttpTransport.builder(endpoint.resolve("/").toString())
            .endpoint(endpoint.getRawPath()).resumableStreams(false).openConnectionOnStartup(false)
            .clientBuilder(HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).proxy(new DirectProxy()))
            .requestBuilder(request).connectTimeout(timeout).maxResponseSize(1024 * 1024).build();
        var client = McpClient.sync(transport).requestTimeout(timeout).build();
        try { client.initialize(); return client; }
        catch (RuntimeException e) { client.close(); throw new Failure("MCP_CONNECT_FAILED"); }
    }
    public Catalog discover(URI endpoint, String credentialRef) {
        var client = connect(endpoint, credentialRef);
        try { return catalog(client); } finally { client.close(); }
    }
    Catalog catalog(McpSyncClient client) {
        var tools = new ArrayList<McpSchema.Tool>();
        var cursors = new HashSet<String>();
        String cursor = null;
        do {
            var page = cursor == null ? client.listTools() : client.listTools(cursor);
            tools.addAll(page.tools()); cursor = page.nextCursor();
            if (tools.size() > 128 || cursor != null && !cursors.add(cursor)) throw new Failure("CATALOG_LIMIT");
        } while (cursor != null);
        tools.sort(Comparator.comparing(McpSchema.Tool::name));
        if (tools.stream().map(McpSchema.Tool::name).distinct().count() != tools.size()) throw new Failure("DUPLICATE_TOOL");
        return new Catalog(List.copyOf(tools), hash(tools));
    }
    public Binding approve(Scope scope, String id, String revision, URI endpoint, String credentialRef,
                           Catalog catalog, Set<String> approvedTools) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}") || revision == null || !revision.matches("[1-9][0-9]{0,19}")) throw new Failure("INVALID_BINDING");
        if (!allowedEndpoints.contains(endpoint)) throw new Failure("ENDPOINT_NOT_ALLOWED");
        var names = catalog.tools().stream().map(McpSchema.Tool::name).collect(java.util.stream.Collectors.toSet());
        if (approvedTools.isEmpty() || !names.containsAll(approvedTools)) throw new Failure("TOOL_NOT_IN_CATALOG");
        return new Binding(scope, id, revision, endpoint, credentialRef, catalog, Set.copyOf(approvedTools));
    }
    public McpSchema.CallToolResult call(Scope caller, Binding binding, String operationId, String tool, Map<String,Object> arguments) {
        if (!caller.equals(binding.scope())) throw new Failure("FORBIDDEN_SCOPE");
        if (!binding.approvedTools().contains(tool)) throw new Failure("TOOL_NOT_AUTHORIZED");
        if (operationId == null || !operationId.matches("[A-Za-z0-9_-]{1,128}")) throw new Failure("INVALID_OPERATION_ID");
        var selected = binding.catalog().tools().stream().filter(t -> t.name().equals(tool)).findFirst().orElseThrow(() -> new Failure("TOOL_NOT_IN_CATALOG"));
        var schema = com.networknt.schema.SchemaRegistry.withDefaultDialect(com.networknt.schema.SpecificationVersion.DRAFT_2020_12).getSchema(JSON.valueToTree(selected.inputSchema()));
        if (!schema.validate(JSON.valueToTree(arguments)).isEmpty()) throw new Failure("INVALID_TOOL_ARGUMENTS");
        if(binding.source()!=null){
            String key=hash(List.of(caller,binding.connectionId(),binding.revision(),operationId)),fingerprint=hash(List.of(binding.source(),binding.catalog().hash(),binding.approvedTools().stream().sorted().toList(),tool,arguments));
            var replay=journal.replay(key,fingerprint);if(replay!=null)return replay;
            if(!sources.discover(binding.source()).hash().equals(binding.catalog().hash()))throw new Failure("CATALOG_DRIFT");
            return journal.execute(key,fingerprint,()->sources.call(binding.source(),binding.catalog().hash(),tool,arguments));
        }
        var client = connect(binding.endpoint(), binding.credentialRef());
        try {
            if (!catalog(client).hash().equals(binding.catalog().hash())) throw new Failure("CATALOG_DRIFT");
            return journal.execute(hash(List.of(caller,binding.connectionId(),binding.revision(),operationId)),hash(List.of(binding,tool,arguments)),
                () -> client.callTool(McpSchema.CallToolRequest.builder(tool).arguments(arguments).build()));
        } finally { client.close(); }
    }
    /** Reuses the SDK and durable journal, with a separate non-application identity. */
    McpSchema.CallToolResult testCall(ResourceTestScope scope,ManagementTests.Binding binding,String operationId,String tool,
                                    Map<String,Object> arguments,OperationJournal tests,Runnable onStart) {
        if(!scope.equals(binding.scope()))throw new Failure("FORBIDDEN_SCOPE");
        if(!binding.approvedTools().contains(tool))throw new Failure("TOOL_NOT_AUTHORIZED");
        if(operationId==null||!operationId.matches("[A-Za-z0-9_-]{1,128}"))throw new Failure("INVALID_OPERATION_ID");
        var selected=binding.catalog().tools().stream().filter(t->t.name().equals(tool)).findFirst().orElseThrow(()->new Failure("TOOL_NOT_IN_CATALOG"));
        var schema=com.networknt.schema.SchemaRegistry.withDefaultDialect(com.networknt.schema.SpecificationVersion.DRAFT_2020_12).getSchema(JSON.valueToTree(selected.inputSchema()));
        if(arguments==null||!schema.validate(JSON.valueToTree(arguments)).isEmpty())throw new Failure("INVALID_TOOL_ARGUMENTS");
        String key=hash(operationId),fingerprint=hash(List.of(scope,binding.endpoint().toString(),binding.catalog().hash(),binding.approvedTools().stream().sorted().toList(),binding.source()==null?"legacy":binding.source(),tool,arguments));
        // A retry reads the original receipt before any upstream connection or discovery.
        var prior=tests.replay(key,fingerprint);if(prior!=null)return prior;
        if(binding.source()!=null){
            if(!sources.discover(binding.source()).hash().equals(binding.catalog().hash()))throw new Failure("CATALOG_DRIFT");
            return tests.execute(key,fingerprint,Map.of("scope",scope,"operationId",operationId,"tool",tool,"catalogHash",binding.catalog().hash(),"arguments",arguments),onStart,
                ()->sources.call(binding.source(),binding.catalog().hash(),tool,arguments));
        }
        var client=connect(binding.endpoint(),null);
        try {
            if(!catalog(client).hash().equals(binding.catalog().hash()))throw new Failure("CATALOG_DRIFT");
            return tests.execute(key,fingerprint,Map.of("scope",scope,"operationId",operationId,"tool",tool,
                "catalogHash",binding.catalog().hash(),"arguments",arguments),onStart,
                ()->client.callTool(McpSchema.CallToolRequest.builder(tool).arguments(arguments).build()));
        } finally {client.close();}
    }
    static String hash(Object value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(JSON.convertValue(value,Object.class)))); }
        catch (Exception e) { throw new Failure("INVALID_JSON"); }
    }
    private static final class DirectProxy extends java.net.ProxySelector {
        @Override public List<java.net.Proxy> select(URI uri) { return List.of(java.net.Proxy.NO_PROXY); }
        @Override public void connectFailed(URI uri, java.net.SocketAddress address, java.io.IOException e) { }
    }
}
