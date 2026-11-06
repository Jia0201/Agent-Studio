package io.agentstudio.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.security.MessageDigest;
import static org.junit.jupiter.api.Assertions.*;

class PinnedModelProviderTest {
    @TempDir Path directory;
    @Test void modelRequestTimeoutAcceptsTenMinutesAndKeepsItsBounds() throws Exception {
        var provider=new PinnedModelProvider(directory,Set.of("http://127.0.0.1:18107/v1"),name->"controlled-test-only");
        for(long timeoutMs:new long[]{999,1000,300001,301000,600000,600001}) {
            byte[] json="""
              {"baseUrl":"http://127.0.0.1:18107/v1","modelName":"controlled","credentialRef":"CONTROLLED_MODEL_KEY","parameters":{},"requestTimeoutMs":%d}
              """.formatted(timeoutMs).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
            Files.write(directory.resolve(hash+".json"),json);
            if(timeoutMs==999||timeoutMs==600001) {
                var failure=assertThrows(IllegalArgumentException.class,()->provider.create("studio:"+hash));
                assertEquals("Invalid model request timeout",failure.getMessage());
            } else {
                assertNotNull(provider.create("studio:"+hash));
            }
        }
    }
    @Test void loadsOnlyFingerprintedModelAndPreservesZeroParameters() throws Exception {
        byte[] json="""
          {"baseUrl":"http://127.0.0.1:18107/v1","modelName":"controlled","credentialRef":"CONTROLLED_MODEL_KEY","parameters":{"temperature":0,"top_p":0,"max_tokens":0}}
          """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
        Files.write(directory.resolve(hash+".json"),json);
        var provider=new PinnedModelProvider(directory,Set.of("http://127.0.0.1:18107/v1"),name->"controlled-test-only");
        assertNotNull(provider.create("studio:"+hash));
        assertFalse(provider.supports("studio:../secret"));
        Files.writeString(directory.resolve(hash+".json"),"{}");
        assertThrows(IllegalArgumentException.class,()->provider.create("studio:"+hash));
    }
    @Test void platformPinNeedsAuthenticatedBrokerAndNeverUsesAnEnvironmentCredentialFallback()throws Exception {
        byte[] json="""
          {"baseUrl":"http://127.0.0.1:18107/v1","modelName":"controlled","credentialRef":"platform-version","parameters":{"temperature":0},"source":{"deploymentId":"fixture"}}
          """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));Files.write(directory.resolve(hash+".json"),json);
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        String token="controlled-internal-resource-token-12345";var calls=new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/internal/agent-models/",exchange->{calls.incrementAndGet();boolean valid=("Bearer "+token).equals(exchange.getRequestHeaders().getFirst("Authorization"));byte[] body=(valid?"{\"apiKey\":\"controlled-key\",\"fingerprint\":\""+hash+"\"}":"{}").getBytes(java.nio.charset.StandardCharsets.UTF_8);exchange.sendResponseHeaders(valid?200:401,body.length);exchange.getResponseBody().write(body);exchange.close();});server.start();
        try{
            var values=Map.of("STUDIO_PLATFORM_RESOURCE_URL","http://127.0.0.1:"+server.getAddress().getPort(),"STUDIO_PLATFORM_RESOURCE_TOKEN",token);
            var provider=new PinnedModelProvider(directory,Set.of("http://127.0.0.1:18107/v1"),values::get);assertNotNull(provider.create("studio:"+hash));assertEquals(1,calls.get());
            var denied=new PinnedModelProvider(directory,Set.of("http://127.0.0.1:18107/v1"),name->name.equals("STUDIO_PLATFORM_RESOURCE_URL")?values.get(name):"wrong-internal-resource-token-123456");
            assertThrows(IllegalArgumentException.class,()->denied.create("studio:"+hash));assertEquals(2,calls.get());
        }finally{server.stop(0);}
    }
}
