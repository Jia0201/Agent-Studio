package io.agentstudio.platform;

import com.sun.net.httpserver.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;

/** Loopback service credential broker. Browser credentials are never accepted. */
final class InternalModelAccess implements HttpHandler {
    private final ExecutionResources resources;private final Path directory;private final byte[] authorization;
    InternalModelAccess(Resources resources,Path directory,String token){
        if(token==null||token.length()<32)throw new IllegalArgumentException("Model resolver service token required");
        this.resources=new ExecutionResources(resources);this.directory=directory;authorization=("Bearer "+token).getBytes(StandardCharsets.UTF_8);
    }
    @Override public void handle(HttpExchange exchange)throws java.io.IOException {
        int status=200;Object response;
        try {
            String received=exchange.getRequestHeaders().getFirst("Authorization");
            if(!exchange.getRemoteAddress().getAddress().isLoopbackAddress()||received==null||!MessageDigest.isEqual(authorization,received.getBytes(StandardCharsets.UTF_8)))throw new ConfigurationStore.Failure(401,"UNAUTHENTICATED");
            String path=exchange.getRequestURI().getPath();
            if(!exchange.getRequestMethod().equals("GET")||!path.matches("/internal/agent-models/[a-f0-9]{64}"))throw new ConfigurationStore.Failure(404,"NOT_FOUND");
            String fingerprint=path.substring(path.lastIndexOf('/')+1);Path file=directory.resolve(fingerprint+".json");
            if(Files.isSymbolicLink(file)||!Files.isRegularFile(file)||Files.size(file)>65536)throw new ConfigurationStore.Failure(404,"MODEL_PIN_NOT_FOUND");
            String encoded=Files.readString(file);if(!ConfigurationStore.hash(encoded).equals(fingerprint))throw new ConfigurationStore.Failure(409,"MODEL_PIN_CORRUPT");
            var pin=ConfigurationStore.JSON.readTree(encoded);if(!pin.path("credentialRef").asText().equals("platform-version"))throw new ConfigurationStore.Failure(404,"MODEL_PIN_NOT_FOUND");
            response=java.util.Map.of("apiKey",resources.credential(pin),"fingerprint",fingerprint);
        }catch(ConfigurationStore.Failure failure){status=failure.status;response=java.util.Map.of("error",failure.getMessage());}
        catch(Exception failure){status=503;response=java.util.Map.of("error","MODEL_CREDENTIAL_UNAVAILABLE");}
        byte[] bytes=ConfigurationStore.JSON.writeValueAsBytes(response);exchange.getResponseHeaders().set("Cache-Control","no-store");exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
    }
}
