package io.agentstudio.mcp;

import java.nio.file.*;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;

public final class Main {
    public static void main(String[] args) throws Exception {
        String configPath=System.getenv("STUDIO_MCP_CONFIG_FILE");
        if(configPath==null)throw new IllegalArgumentException("STUDIO_MCP_CONFIG_FILE required");
        var config=new ObjectMapper().readTree(Files.readAllBytes(Path.of(configPath)));
        Set<URI> endpoints=new HashSet<>();config.path("allowedEndpoints").forEach(node->endpoints.add(URI.create(node.asText())));
        List<McpService.Principal> principals=new ArrayList<>();
        for(var item:config.path("principals")) principals.add(new McpService.Principal(item.path("token").asText(),item.path("role").asText(),new Gateway.Scope(item.path("tenantId").asText(),item.path("workspaceId").asText(),item.path("applicationId").asText())));
        Path storage=Path.of(config.path("storageDirectory").asText()).toAbsolutePath();
        var gateway=new Gateway(endpoints,Duration.ofMillis(config.path("timeoutMs").asInt(10000)),storage.resolve("operations"));
        var server=new McpService(config.path("port").asInt(18105),gateway,principals,storage);
        if(config.hasNonNull("platformServiceToken")){var policies=new HashMap<URI,Set<String>>();config.path("approvedReadOnlyPolicies").fields().forEachRemaining(e->{var names=new HashSet<String>();e.getValue().forEach(n->names.add(n.asText()));policies.put(URI.create(e.getKey()),names);});server.platformIdentity(config.path("platformServiceToken").asText(),policies);}
        var httpApprovals=new HashSet<String>();for(var digest:config.path("approvedHttpToolDigests")){if(!digest.isTextual()||!digest.asText().matches("[a-f0-9]{64}"))throw new IllegalArgumentException("Invalid HTTP tool approval digest");httpApprovals.add(digest.asText());}server.httpToolPolicies(httpApprovals);
        Runtime.getRuntime().addShutdownHook(new Thread(()->{try{server.close();}catch(Exception e){System.err.println("MCP shutdown failed");}}));
        server.start();System.out.println("studio-mcp listening on 127.0.0.1:"+server.port());
    }
}
