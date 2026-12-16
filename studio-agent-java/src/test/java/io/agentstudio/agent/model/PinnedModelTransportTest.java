package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class PinnedModelTransportTest {
    @Test
    void checksOnceAndActualClientDnsRemainsPinnedAgainstRebinding() throws Exception {
        var queries = new AtomicInteger();
        var publicIp = InetAddress.getByAddress(new byte[] {8, 8, 8, 8});
        var privateIp = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        var client =
                PinnedModelTransport.client(
                        "https://models.example/v1",
                        Set.of(),
                        Duration.ofSeconds(2),
                        host -> List.of(queries.getAndIncrement() == 0 ? publicIp : privateIp));
        assertEquals(List.of(publicIp), client.dns().lookup("models.example"));
        assertEquals(List.of(publicIp), client.dns().lookup("models.example"));
        assertEquals(1, queries.get());
        assertThrows(UnknownHostException.class, () -> client.dns().lookup("elsewhere.example"));
        assertFalse(client.followRedirects());
        assertFalse(client.followSslRedirects());
        assertFalse(client.retryOnConnectionFailure());
        assertEquals(2000, client.callTimeoutMillis());
        assertEquals(Proxy.NO_PROXY, client.proxy());
    }

    @Test
    void privateAndMetadataAddressesRequireExactOperatorApproval() throws Exception {
        for (String ip :
                List.of(
                        "127.0.0.1",
                        "10.0.0.1",
                        "169.254.169.254",
                        "100.100.100.200",
                        "198.18.0.1",
                        "::1",
                        "fc00::1")) {
            assertThrows(
                    UnknownHostException.class,
                    () ->
                            PinnedModelTransport.client(
                                    "https://models.example/v1",
                                    Set.of(),
                                    Duration.ofSeconds(2),
                                    host -> List.of(InetAddress.getByName(ip))));
        }
        assertNotNull(
                PinnedModelTransport.client(
                        "http://127.0.0.1:18107/v1",
                        Set.of("http://127.0.0.1:18107/v1"),
                        Duration.ofSeconds(2),
                        host -> List.of(InetAddress.getLoopbackAddress())));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        PinnedModelTransport.client(
                                "http://127.0.0.1:18107/private",
                                Set.of("http://127.0.0.1:18107/v1"),
                                Duration.ofSeconds(2),
                                host -> List.of(InetAddress.getLoopbackAddress())));
    }

    @Test
    void actualHttpClientKeepsRedirectAndSlowResponsesBounded() throws Exception {
        var upstream =
                com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(
                "/redirect",
                exchange -> {
                    exchange.getResponseHeaders()
                            .set("Location", "http://unapproved.example/secret");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        upstream.createContext(
                "/slow",
                exchange -> {
                    try {
                        Thread.sleep(400);
                        exchange.sendResponseHeaders(200, 0);
                        exchange.close();
                    } catch (Exception ignored) {
                        exchange.close();
                    }
                });
        upstream.start();
        String endpoint = "http://controlled.test:" + upstream.getAddress().getPort();
        // Redirect verification includes the first connection and class initialization.
        // It must not use the deadline that intentionally cancels the slow request.
        var redirectClient =
                PinnedModelTransport.client(
                        endpoint,
                        Set.of(endpoint),
                        Duration.ofSeconds(5),
                        host -> List.of(InetAddress.getByName("127.0.0.1")));
        var client =
                PinnedModelTransport.client(
                        endpoint,
                        Set.of(endpoint),
                        Duration.ofMillis(150),
                        host -> List.of(InetAddress.getByName("127.0.0.1")));
        try {
            try (var response =
                    redirectClient.newCall(
                                    new okhttp3.Request.Builder()
                                            .url(endpoint + "/redirect")
                                            .build())
                            .execute()) {
                assertEquals(302, response.code());
            }
            assertThrows(
                    java.io.IOException.class,
                    () -> {
                        try (var response =
                                client.newCall(
                                                new okhttp3.Request.Builder()
                                                        .url(endpoint + "/slow")
                                                        .build())
                                        .execute()) {
                            response.body().string();
                        }
                    });
        } finally {
            redirectClient.connectionPool().evictAll();
            redirectClient.dispatcher().executorService().shutdownNow();
            client.connectionPool().evictAll();
            client.dispatcher().executorService().shutdownNow();
            upstream.stop(0);
        }
    }
}
