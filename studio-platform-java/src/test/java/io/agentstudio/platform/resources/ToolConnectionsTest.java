package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ToolConnectionsTest {
    private final WorkspacePrincipal owner = new WorkspacePrincipal("t","s","u");
    @TempDir Path tmp;

    private record Seen(String method, String path, String query, String contentType, byte[] bytes) {
        String body() { return new String(bytes, UTF_8); }
    }

    private final class Endpoint implements AutoCloseable {
        final List<Seen> requests = new CopyOnWriteArrayList<>();
        final HttpServer server;
        final String url;
        final Path file;

        Endpoint(int status) throws Exception {
            this(status, "");
        }

        Endpoint(int status, String pathTemplate) throws Exception {
            file = Files.createFile(tmp.resolve("endpoint.json"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            url = "http://127.0.0.1:" + server.getAddress().getPort() + "/target" + pathTemplate;
            var policy = JSON.createObjectNode();
            var rules = policy.putArray("connections");
            for (String method : List.of("GET", "DELETE", "PUT", "POST"))
                rules.add(config(method).put("address", "127.0.0.1")
                        .put("tenantId", "t").put("workspaceId", "s").put("userId", "u"));
            Files.writeString(file, policy.toString());
            server.createContext("/target", exchange -> {
                try (exchange) {
                    requests.add(new Seen(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                            exchange.getRequestURI().getRawQuery(),
                            exchange.getRequestHeaders().getFirst("Content-Type"),
                            exchange.getRequestBody().readAllBytes()));
                    if (status == 503) exchange.getResponseHeaders().set("Retry-After", "0");
                    if (status == 200) {
                        byte[] bytes = "{\"ok\":true}".getBytes(UTF_8);
                        exchange.sendResponseHeaders(status, bytes.length);
                        exchange.getResponseBody().write(bytes);
                        return;
                    }
                    exchange.sendResponseHeaders(status, -1);
                }
            });
            server.start();
        }

        ObjectNode config(String method) {
            return JSON.createObjectNode().put("kind", "http").put("url", url).put("method", method);
        }

        JsonNode send(ObjectNode config, JsonNode args) {
            return ToolConnections.execute(owner, config, args, file.toString());
        }

        @Override public void close() { server.stop(0); }
    }

    @Test void pathFieldsAreEncodedOnceAndRemovedFromEveryRequestPayload() throws Exception {
        try (var endpoint = new Endpoint(200, "/{order-id}/{_active}/{order-id}/ref/{count}")) {
            assertEquals(List.of("order-id", "_active", "count"), List.copyOf(ToolConnections.pathFields(endpoint.url)));
            var args = JSON.createObjectNode().put("order-id", "杭 A?#&+").put("_active", false)
                    .put("count", 0).put("detail", "brief");
            String value = "%E6%9D%AD%20A%3F%23%26%2B";
            String path = "/target/" + value + "/false/" + value + "/ref/0";
            for (String method : List.of("GET", "DELETE", "PUT", "POST")) {
                assertTrue(endpoint.send(endpoint.config(method), args).path("ok").asBoolean());
                var seen = endpoint.requests.get(endpoint.requests.size() - 1);
                assertEquals(path, seen.path());
                if (method.equals("GET") || method.equals("DELETE")) {
                    assertEquals("detail=brief", seen.query());
                    assertEquals("", seen.body());
                } else {
                    assertNull(seen.query());
                    assertEquals(JSON.createObjectNode().put("detail", "brief"), JSON.readTree(seen.body()));
                }
            }
            endpoint.send(endpoint.config("POST").put("contentType", "application/x-www-form-urlencoded"), args);
            endpoint.send(endpoint.config("POST").put("contentType", "multipart/form-data"), args);
            assertEquals(6, endpoint.requests.size());
            assertEquals("detail=brief", endpoint.requests.get(4).body());
            var multipart = endpoint.requests.get(5);
            assertEquals(path, multipart.path());
            assertTrue(multipart.body().contains("name=\"detail\""));
            assertFalse(multipart.body().contains("name=\"order-id\""));
            assertEquals(4, args.size());
        }
    }

    @Test void invalidTemplatesAndUnsafePathArgumentsNeverReachTheEndpoint() throws Exception {
        for (String template : List.of("https://{host}/items", "https://example.org:{port}/items",
                "https://example.org/x/{id}.json", "https://example.org/{1id}", "https://example.org/{}",
                "https://example.org/{id}/../x", "https://example.org/x?key={id}", "https://example.org/x#{id}",
                "https://example.org/x/%7Bid%7D", "https://example.org/{" + "a".repeat(65) + "}"))
            assertEquals("INVALID_TOOL_HTTP", assertThrows(Failure.class,
                    () -> ToolConnections.pathFields(template)).getMessage());
        try (var endpoint = new Endpoint(200, "/{id}")) {
            var config = endpoint.config("POST");
            for (String value : List.of("", " ", ".", "..", "a/b", "a\\b", "%2f", "a\nb", "a\tb", "xx%"))
                assertEquals("INVALID_TOOL_ARGUMENTS", assertThrows(Failure.class, () ->
                        endpoint.send(config, JSON.createObjectNode().put("id", value))).getMessage());
            for (String input : List.of("{}", "{\"id\":null}", "{\"id\":[]}", "{\"id\":{}}"))
                assertEquals("INVALID_TOOL_ARGUMENTS", assertThrows(Failure.class, () ->
                        endpoint.send(config, JSON.readTree(input))).getMessage());
            assertEquals("INVALID_TOOL_FILE_FIELD", assertThrows(Failure.class, () -> ToolConnections.validate(
                    config.deepCopy().put("contentType", "multipart/form-data").put("fileField", "id"))).getMessage());
            var other = config.deepCopy().put("url", endpoint.url.replace("{id}", "{key}"));
            assertEquals("TOOL_CONNECTION_DENIED", assertThrows(Failure.class, () ->
                    endpoint.send(other, JSON.createObjectNode().put("key", "valid"))).getMessage());
            assertTrue(endpoint.requests.isEmpty());
        }
    }

    @Test void putAndDefaultPostUseJsonWhileDeleteUsesOnlyQueryParameters() throws Exception {
        try (var endpoint = new Endpoint(204)) {
            var args = JSON.createObjectNode().put("id", "A&B").put("active", false).put("number", 0);
            for (String method : List.of("PUT", "POST", "DELETE")) {
                assertEquals(JSON.createObjectNode().put("status", 204), endpoint.send(endpoint.config(method), args));
                var seen = endpoint.requests.get(endpoint.requests.size() - 1);
                assertEquals(method, seen.method());
                if (method.equals("DELETE")) {
                    assertEquals("id=A%26B&active=false&number=0", seen.query());
                    assertEquals("", seen.body());
                    assertNull(seen.contentType());
                } else {
                    assertNull(seen.query());
                    assertEquals("application/json", seen.contentType());
                    assertEquals(args, JSON.readTree(seen.body()));
                }
            }
            assertEquals(3, endpoint.requests.size());
        }
    }

    @Test void bothPostFormsRepeatFieldsInOrderAndOmitEmptyArrays() throws Exception {
        try (var endpoint = new Endpoint(201)) {
            var config = endpoint.config("POST");
            var args = JSON.createObjectNode().put("city", "杭州 &+").put("enabled", false);
            args.putArray("tag").add("a").add(2).add(true);
            args.putArray("omitted");
            config.put("contentType", "application/x-www-form-urlencoded");
            assertEquals(201, endpoint.send(config, args).path("status").intValue());
            var form = endpoint.requests.get(0);
            assertEquals(config.path("contentType").textValue(), form.contentType());
            assertEquals("city=杭州 &+&enabled=false&tag=a&tag=2&tag=true", URLDecoder.decode(form.body(), UTF_8));
            assertTrue(form.body().contains("%26%2B"));
            config.put("contentType", "multipart/form-data");
            endpoint.send(config, args);
            var multi = endpoint.requests.get(1);
            assertTrue(multi.contentType().startsWith("multipart/form-data; boundary="));
            String boundary = multi.contentType().split("boundary=")[1];
            assertTrue(multi.body().startsWith("--" + boundary + "\r\n"));
            assertTrue(multi.body().endsWith("--" + boundary + "--\r\n"));
            assertEquals(3, multi.body().split("name=\"tag\"", -1).length - 1);
            for (String value : List.of("杭州 &+", "false", "a", "2", "true"))
                assertTrue(multi.body().contains("\r\n\r\n" + value + "\r\n"));
            assertFalse(multi.body().contains("omitted"));
            var empty = JSON.createObjectNode();
            empty.putArray("omitted");
            endpoint.send(config, empty);
            var finalPart = endpoint.requests.get(2);
            assertEquals("--" + finalPart.contentType().split("boundary=")[1] + "--\r\n", finalPart.body());
        }
    }

    @Test void invalidArgumentsAndEncodingRestrictionsFailBeforeDispatch() throws Exception {
        try (var endpoint = new Endpoint(204)) {
            for (String method : List.of("GET", "PUT", "DELETE", "PATCH"))
                assertEquals("INVALID_TOOL_HTTP", assertThrows(Failure.class, () ->
                        endpoint.send(endpoint.config(method).put("contentType", "application/json"),
                                JSON.createObjectNode())).getMessage());
            var post = endpoint.config("POST");
            assertEquals("INVALID_TOOL_FILE_FIELD", assertThrows(Failure.class, () ->
                    ToolConnections.validate(post.deepCopy().put("contentType", "multipart/form-data")
                            .put("fileField", " "))).getMessage());
            assertEquals("INVALID_TOOL_ARGUMENTS", assertThrows(Failure.class, () ->
                    endpoint.send(post.deepCopy().put("contentType", "multipart/form-data"),
                            JSON.createObjectNode().put("bad\nfield", "value"))).getMessage());
            for (String type : List.of("text/plain", "multipart/form-data; boundary=user"))
                assertThrows(Failure.class, () -> endpoint.send(post.put("contentType", type), JSON.createObjectNode()));
            for (String method : List.of("GET", "DELETE"))
                assertEquals("INVALID_TOOL_ARGUMENTS", assertThrows(Failure.class, () ->
                        endpoint.send(endpoint.config(method), JSON.readTree("{\"key\":[1]}"))).getMessage());
            for (String type : List.of("application/x-www-form-urlencoded", "multipart/form-data"))
                for (String value : List.of("null", "{}", "[1,null]", "[{}]", "[[1]]"))
                    assertEquals("INVALID_TOOL_ARGUMENTS", assertThrows(Failure.class, () ->
                            endpoint.send(post.put("contentType", type),
                                    JSON.readTree("{\"key\":" + value + "}"))).getMessage());
            var rules = JSON.readTree(Files.readString(endpoint.file));
            for (var rule : rules.get("connections"))
                if (rule.path("method").asText().equals("POST"))
                    ((ObjectNode) rule).put("contentType", "application/json");
            Files.writeString(endpoint.file, rules.toString());
            assertEquals("TOOL_CONNECTION_DENIED", assertThrows(Failure.class, () ->
                    endpoint.send(post.put("contentType", "multipart/form-data"), JSON.createObjectNode())).getMessage());
            assertTrue(endpoint.requests.isEmpty());
            endpoint.send(endpoint.config("POST"), JSON.createObjectNode());
            assertEquals(1, endpoint.requests.size());
        }
    }

    @Test void retryAfterZeroNeverResendsAWriteEvenWhenDeleteHasNoBody() throws Exception {
        try (var endpoint = new Endpoint(503)) {
            for (String method : List.of("DELETE", "PUT", "POST", "GET"))
                assertEquals(method.equals("GET") ? "TOOL_HTTP_FAILED" : "TOOL_RESULT_UNKNOWN",
                        assertThrows(Failure.class, () ->
                                endpoint.send(endpoint.config(method), JSON.createObjectNode())).getMessage());
            assertEquals(List.of("DELETE", "PUT", "POST", "GET"),
                    endpoint.requests.stream().map(Seen::method).toList());
        }
    }

    @Test void multipartRequiresTheConfiguredFileFieldAndPreservesOrderAndBytes() throws Exception {
        try (var endpoint = new Endpoint(204)) {
            var multipart = endpoint.config("POST").put("contentType", "multipart/form-data");
            var config = multipart.deepCopy().put("fileField", "attachments");
            var args = JSON.createObjectNode().put("comment", "ready");
            var uploads = List.of(new ToolUpload("first.txt", "text/plain", "hello".getBytes(UTF_8)),
                    new ToolUpload("second.bin", "application/octet-stream", new byte[] {0, -1, 1}));
            String file = endpoint.file.toString();
            assertEquals("INVALID_TOOL_FILES", assertThrows(Failure.class, () ->
                    endpoint.send(config, args)).getMessage());
            assertEquals("INVALID_TOOL_FILES", assertThrows(Failure.class, () ->
                    ToolConnections.execute(owner, multipart, args, file, uploads)).getMessage());
            assertEquals("INVALID_TOOL_FILES", assertThrows(Failure.class, () ->
                    ToolConnections.execute(owner, config, args.deepCopy().put("attachments", "collision"),
                            file, uploads)).getMessage());
            for (var invalid : List.of(config.deepCopy().put("contentType", "application/json"),
                    config.deepCopy().put("fileField", "files[]"), config.deepCopy().put("fileField", false)))
                assertEquals("INVALID_TOOL_FILE_FIELD",
                        assertThrows(Failure.class, () -> ToolConnections.validate(invalid)).getMessage());
            assertTrue(endpoint.requests.isEmpty());

            ToolConnections.execute(owner, config, args, file, uploads);
            assertEquals(1, endpoint.requests.size());
            var seen = endpoint.requests.get(0);
            assertTrue(seen.contentType().startsWith("multipart/form-data; boundary="));
            String raw = new String(seen.bytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
            String first = "name=\"attachments\"; filename=\"first.txt\"";
            String second = "name=\"attachments\"; filename=\"second.bin\"";
            assertTrue(raw.contains(first) && raw.indexOf(first) < raw.indexOf(second));
            assertTrue(raw.contains("Content-Type: text/plain") && raw.contains("Content-Type: application/octet-stream"));
            assertTrue(raw.contains("\r\n\r\nready\r\n") && raw.contains("\r\n\r\nhello\r\n"));
            assertTrue(raw.contains("\r\n\r\n" + new String(uploads.get(1).bytes(),
                    java.nio.charset.StandardCharsets.ISO_8859_1) + "\r\n"));
        }
    }

    @Test void approvedCallsUseBoundArgumentsAndNeverFollowRedirects() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/orders";
        server.createContext("/orders", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                if (exchange.getRequestMethod().equals("GET")) {
                    if (!"id=A%26B".equals(exchange.getRequestURI().getRawQuery())) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                    exchange.getResponseHeaders().set("Location", url + "/other");
                    exchange.sendResponseHeaders(302, -1);
                    return;
                }
                byte[] bytes = exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var cfg = JSON.createObjectNode().put("kind","http").put("method","POST").put("url",url);
            var args = JSON.createObjectNode().put("id","A&B");
            var policy = JSON.createObjectNode();
            var rules = policy.putArray("connections");
            var rule = cfg.deepCopy().put("address","127.0.0.1")
                    .put("tenantId","t").put("workspaceId","s").put("userId","u");
            rules.add(rule).add(rule.deepCopy().put("method","GET"));
            var file = Files.createFile(tmp.resolve("test.json"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(file, policy.toString());
            assertEquals(args, ToolConnections.execute(owner,cfg,args,file.toString()));
            assertThrows(Failure.class, () -> ToolConnections.execute(new WorkspacePrincipal("t","s","v"),cfg,args,file.toString()));
            assertThrows(Failure.class, () -> ToolConnections.execute(owner,cfg.deepCopy().put("url",url+"/x"),args,file.toString()));
            assertEquals("TOOL_HTTP_FAILED", assertThrows(Failure.class, () ->
                    ToolConnections.execute(owner,cfg.put("method","GET"),args,file.toString())).getMessage());
            Files.writeString(file, "{\"connections\":[]}");
            assertThrows(Failure.class, () -> ToolConnections.execute(owner,cfg,args,file.toString()));
            assertEquals(2,calls.get());
        } finally { server.stop(0); }
    }

    @Test void denyPrivateTargetsBeforeDispatchAndRejectEmbeddedCredentials() throws Exception {
        for (String host : java.util.List.of("127.0.0.1","10.1.2.3","100.64.0.3","169.254.169.254",
                "192.168.0.1","172.20.0.1","198.18.1.2","::1","0.0.0.0","224.0.0.1"))
            assertFalse(ToolConnections.publicAddress(java.net.InetAddress.getByName(host)));
        assertTrue(ToolConnections.publicAddress(java.net.InetAddress.getByName("1.1.1.1")));
        var cfg = JSON.createObjectNode().put("kind","http").put("method","GET").put("url","http://127.0.0.1/");
        assertThrows(Failure.class, () -> ToolConnections.execute(owner,cfg,JSON.createObjectNode(),null));
        for (String url : java.util.List.of("https://example.invalid/?query=1","https://foo@example.invalid/","file:///tmp"))
            assertThrows(Failure.class, () -> ToolConnections.validate(cfg.put("url",url)));
    }
}
