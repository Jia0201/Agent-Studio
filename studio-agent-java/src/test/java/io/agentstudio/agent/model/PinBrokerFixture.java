package io.agentstudio.agent.model;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/** Isolated authenticated platform pin endpoint. Never consults process credentials. */
public final class PinBrokerFixture implements AfterEachCallback {
    private static final String TOKEN = "controlled-model-resolver-test-only";
    private final Map<String, byte[]> replies = new ConcurrentHashMap<>();
    private final Map<String, byte[]> credentials = new ConcurrentHashMap<>();
    private HttpServer server;

    public String register(byte[] data) throws Exception {
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        replies.put(hash, data);
        return "studio:" + hash;
    }

    public void corrupt(String hash) {
        replies.put(hash, new byte[]{'{', '}'});
    }

    /** A platform-version pin uses a separate credential endpoint, just like the live broker. */
    public String registerWithCredential(byte[] data, String fixtureKey) throws Exception {
        String pin = register(data);
        String fingerprint = pin.substring("studio:".length());
        credentials.put(fingerprint, new com.fasterxml.jackson.databind.ObjectMapper()
                .writeValueAsBytes(Map.of("fingerprint", fingerprint, "apiKey", fixtureKey)));
        return pin;
    }

    public Function<String, String> environment(Function<String, String> base) throws IOException {
        if (server == null) {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/internal/agent-models/", exchange -> {
                try (exchange) {
                    if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                        exchange.sendResponseHeaders(401, -1);
                        return;
                    }
                    String path = exchange.getRequestURI().getPath();
                    byte[] response = path.matches("/internal/agent-models/[a-f0-9]{64}/pin")
                            ? replies.get(path.split("/")[3]) : null;
                    if (path.matches("/internal/agent-models/[a-f0-9]{64}"))
                        response = credentials.get(path.split("/")[3]);
                    if (response == null) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                }
            });
            server.start();
        }
        return key -> switch (key) {
            case "STUDIO_PLATFORM_RESOURCE_TOKEN" -> TOKEN;
            case "STUDIO_PLATFORM_RESOURCE_URL" -> "http://127.0.0.1:" + server.getAddress().getPort();
            default -> base.apply(key);
        };
    }

    @Override
    public void afterEach(ExtensionContext context) {
        if (server != null) server.stop(0);
    }
}
