package io.agentstudio.mcp.gateway;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.mcp.protocol.McpFailure;
import io.agentstudio.mcp.protocol.ToolPayloads;
import io.modelcontextprotocol.spec.McpSchema;

import java.net.*;
import java.net.http.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Explicit, independently approved synchronous JSON HTTP operations exposed as real MCP tools. */
final class HttpToolAdapter {
    static final ObjectMapper JSON = new ObjectMapper();

    record SecretHeader(String name, String value) {
        @Override
        public String toString() {
            return "SecretHeader[REDACTED]";
        }

        void rejectEcho(JsonNode payload) {
            String raw = value.startsWith("Bearer ") ? value.substring(7) : value;
            // Compare escaped JSON fragments as well as ordinary credentials in field names.
            String encoded = TextNode.valueOf(raw).toString();
            if (payload.toString().contains(encoded.substring(1, encoded.length() - 1)))
                throw new McpFailure("CREDENTIAL_ECHO_BLOCKED");
        }
    }

    private final Set<URI> endpoints;
    private volatile Set<String> approvals;
    private final HttpClient http;

    HttpToolAdapter(Set<URI> endpoints, Set<String> approvedDigests) {
        this(endpoints, approvedDigests, Duration.ofSeconds(3));
    }

    HttpToolAdapter(Set<URI> endpoints, Set<String> approvedDigests, Duration connectTimeout) {
        this.endpoints = Set.copyOf(endpoints);
        this.approvals = Set.copyOf(approvedDigests);
        this.http = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(
                        new java.net.ProxySelector() {
                            public List<java.net.Proxy> select(URI u) {
                                return List.of(java.net.Proxy.NO_PROXY);
                            }

                            public void connectFailed(
                                    URI u, java.net.SocketAddress a, java.io.IOException e) {}
                        })
                .build();
    }

    void updateApprovals(Set<String> digests) {
        this.approvals = Set.copyOf(digests);
    }

    int approvalCount() {
        return approvals.size();
    }

    static String digest(JsonNode definition) {
        return Gateway.hash(JSON.convertValue(definition, Object.class));
    }

    static void schema(JsonNode value) {
        if (!value.isObject() || value.toString().length() > 65536)
            throw new McpFailure("INVALID_HTTP_SCHEMA");
        walkSchema(value, 0);
        try {
            com.networknt.schema.SchemaRegistry.withDefaultDialect(
                            com.networknt.schema.SpecificationVersion.DRAFT_2020_12)
                    .getSchema(value);
        } catch (RuntimeException e) {
            throw new McpFailure("INVALID_HTTP_SCHEMA");
        }
    }

    private static void walkSchema(JsonNode node, int depth) {
        if (depth > 32) throw new McpFailure("INVALID_HTTP_SCHEMA");
        if (node.isObject())
            node.fields()
                    .forEachRemaining(
                            e -> {
                                if (Set.of("$ref", "$dynamicRef", "$recursiveRef")
                                                .contains(e.getKey())
                                        && (!e.getValue().isTextual()
                                                || !e.getValue().asText().startsWith("#")))
                                    throw new McpFailure("EXTERNAL_SCHEMA_REFERENCE_DENIED");
                                walkSchema(e.getValue(), depth + 1);
                            });
        else if (node.isArray()) node.forEach(n -> walkSchema(n, depth + 1));
    }

    static void pointer(String pointer) {
        if (!pointer.isEmpty() && !pointer.startsWith("/")
                || pointer.length() > 512
                || pointer.matches(".*~(?![01]).*")) throw new McpFailure("INVALID_HTTP_MAPPING");
        for (String segment : pointer.split("/"))
            if (Set.of("__proto__", "prototype", "constructor")
                    .contains(segment.replace("~1", "/").replace("~0", "~")))
                throw new McpFailure("INVALID_HTTP_MAPPING");
    }

    static void validate(JsonNode tool) {
        ToolPayloads.fields(
                tool,
                "name",
                "title",
                "description",
                "enabled",
                "inputSchema",
                "outputSchema",
                "request",
                "mappings",
                "response",
                "authentication");
        if (!ToolPayloads.validToolName(tool.path("name").asText())
                || !tool.path("enabled").isBoolean()) throw new McpFailure("INVALID_HTTP_TOOL");
        schema(tool.path("inputSchema"));
        if (!tool.at("/inputSchema/type").asText().equals("object"))
            throw new McpFailure("INVALID_HTTP_SCHEMA");
        if (tool.hasNonNull("outputSchema")) schema(tool.path("outputSchema"));
        var request = tool.path("request");
        ToolPayloads.fields(request, "method", "url", "timeoutMs");
        if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")
                        .contains(request.path("method").asText())
                || !request.path("url").isTextual()
                || request.path("url").asText().length() > 2048)
            throw new McpFailure("INVALID_HTTP_REQUEST");
        if (request.has("timeoutMs")
                && (!request.path("timeoutMs").isIntegralNumber()
                        || !request.path("timeoutMs").canConvertToInt()
                        || request.path("timeoutMs").asInt() < 100
                        || request.path("timeoutMs").asInt() > 30000))
            throw new McpFailure("INVALID_TIMEOUT");
        String template = request.path("url").asText();
        URI uri;
        try {
            uri = URI.create(template.replaceAll("\\{[A-Za-z_][A-Za-z0-9_]*}", "placeholder"));
        } catch (Exception e) {
            throw new McpFailure("INVALID_HTTP_URL");
        }
        safe(uri);
        if (uri.getQuery() != null) throw new McpFailure("INVALID_HTTP_URL");
        if (!tool.path("mappings").isArray() || tool.path("mappings").size() > 100)
            throw new McpFailure("INVALID_HTTP_MAPPING");
        Set<String> destinations = new HashSet<>(), pathParameters = new HashSet<>();
        for (var mapping : tool.path("mappings")) {
            ToolPayloads.fields(mapping, "from", "in", "target");
            if (!mapping.path("from").isTextual() || !mapping.path("target").isTextual())
                throw new McpFailure("INVALID_HTTP_MAPPING");
            pointer(mapping.path("from").asText());
            String kind = mapping.path("in").asText(), target = mapping.path("target").asText();
            if (!Set.of("path", "query", "header", "body").contains(kind)
                    || !destinations.add(kind + ":" + target))
                throw new McpFailure("INVALID_HTTP_MAPPING");
            switch (kind) {
                case "path" -> {
                    if (!target.matches("[A-Za-z_][A-Za-z0-9_]*")
                            || !template.contains("{" + target + "}"))
                        throw new McpFailure("INVALID_HTTP_MAPPING");
                    pathParameters.add(target);
                }
                case "query" -> {
                    if (target.isBlank() || target.length() > 200)
                        throw new McpFailure("INVALID_HTTP_MAPPING");
                }
                case "header" -> header(target);
                case "body" -> {
                    pointer(target);
                    if (Set.of("GET", "HEAD").contains(request.path("method").asText()))
                        throw new McpFailure("INVALID_HTTP_MAPPING");
                }
            }
        }
        var matcher =
                java.util.regex.Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]*)}").matcher(template);
        while (matcher.find())
            if (!pathParameters.contains(matcher.group(1)))
                throw new McpFailure("UNMAPPED_PATH_PARAMETER");
        var response = tool.path("response");
        ToolPayloads.fields(response, "fields", "success");
        if (response.has("fields")) {
            if (!response.path("fields").isArray() || response.path("fields").size() > 100)
                throw new McpFailure("INVALID_HTTP_RESPONSE");
            var names = new HashSet<String>();
            for (var field : response.path("fields")) {
                ToolPayloads.fields(field, "name", "from");
                if (!field.path("name").asText().matches("[A-Za-z_][A-Za-z0-9_]{0,79}")
                        || !names.add(field.path("name").asText())
                        || !field.path("from").isTextual())
                    throw new McpFailure("INVALID_HTTP_RESPONSE");
                pointer(field.path("from").asText());
            }
        }
        var success = response.path("success");
        ToolPayloads.fields(success, "statusCodes", "assertions");
        if (!success.path("statusCodes").isArray()
                || success.path("statusCodes").isEmpty()
                || success.path("statusCodes").size() > 20
                || !success.path("assertions").isArray()
                || success.path("assertions").isEmpty()
                || success.path("assertions").size() > 20)
            throw new McpFailure("HTTP_SUCCESS_POLICY_REQUIRED");
        for (var code : success.path("statusCodes"))
            if (!code.isInt() || code.asInt() < 200 || code.asInt() > 299)
                throw new McpFailure("INVALID_HTTP_RESPONSE");
        for (var assertion : success.path("assertions")) {
            ToolPayloads.fields(assertion, "from", "operator", "value");
            if (!assertion.path("from").isTextual()) throw new McpFailure("INVALID_HTTP_RESPONSE");
            pointer(assertion.path("from").asText());
            if (!Set.of("equals", "exists").contains(assertion.path("operator").asText())
                    || assertion.path("operator").asText().equals("equals")
                            && !assertion.has("value"))
                throw new McpFailure("INVALID_HTTP_RESPONSE");
        }
    }

    static void safe(URI uri) {
        if (uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getFragment() != null
                || !("https".equals(uri.getScheme())
                        || "http".equals(uri.getScheme()) && uri.getHost().equals("127.0.0.1")))
            throw new McpFailure("UNSAFE_ENDPOINT");
    }

    static void header(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (!name.matches("[!#$%&'*+.^_`|~0-9a-zA-Z-]+")
                || Set.of(
                                "authorization",
                                "proxy-authorization",
                                "cookie",
                                "host",
                                "content-length",
                                "connection",
                                "transfer-encoding",
                                "upgrade",
                                "expect",
                                "content-type")
                        .contains(lower)
                || lower.startsWith("sec-")
                || lower.startsWith("proxy-")) throw new McpFailure("INVALID_HTTP_HEADER");
    }

    McpSchema.Tool describe(JsonNode tool) {
        validate(tool);
        var b =
                McpSchema.Tool.builder()
                        .name(tool.path("name").asText())
                        .title(tool.path("title").asText(tool.path("name").asText()))
                        .description(tool.path("description").asText())
                        .inputSchema(
                                JSON.convertValue(
                                        tool.path("inputSchema"),
                                        new com.fasterxml.jackson.core.type.TypeReference<
                                                Map<String, Object>>() {}));
        if (tool.hasNonNull("outputSchema"))
            b.outputSchema(
                    JSON.convertValue(
                            tool.path("outputSchema"),
                            new com.fasterxml.jackson.core.type.TypeReference<
                                    Map<String, Object>>() {}));
        return b.build();
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String scalar(JsonNode value) {
        return value.isTextual() ? value.asText() : value.toString();
    }

    void authorize(JsonNode tool) {
        approved(tool);
    }

    private URI approved(JsonNode tool) {
        validate(tool);
        if (!approvals.contains(digest(tool))) throw new McpFailure("HTTP_TOOL_APPROVAL_REQUIRED");
        URI template =
                URI.create(
                        tool.at("/request/url")
                                .asText()
                                .replaceAll("\\{[A-Za-z_][A-Za-z0-9_]*}", "placeholder"));
        URI origin = URI.create(template.getScheme() + "://" + template.getRawAuthority());
        if (!endpoints.contains(origin) && !endpoints.contains(template))
            throw new McpFailure("ENDPOINT_NOT_ALLOWED");
        return template;
    }

    McpSchema.CallToolResult call(
            JsonNode tool, Map<String, Object> arguments, SecretHeader secret) {
        return call(tool, arguments, secret, false);
    }

    McpSchema.CallToolResult callPrevalidated(
            JsonNode tool, Map<String, Object> arguments, SecretHeader secret) {
        return call(tool, arguments, secret, true);
    }

    private McpSchema.CallToolResult call(
            JsonNode tool, Map<String, Object> arguments, SecretHeader secret, boolean argumentsValidated) {
        URI template = approved(tool);
        JsonNode input = JSON.valueToTree(arguments);
        if (!argumentsValidated
                && !com.networknt.schema.SchemaRegistry.withDefaultDialect(
                                com.networknt.schema.SpecificationVersion.DRAFT_2020_12)
                        .getSchema(tool.path("inputSchema"))
                        .validate(input)
                        .isEmpty()) throw new McpFailure("INVALID_TOOL_ARGUMENTS");
        String url = tool.at("/request/url").asText(), method = tool.at("/request/method").asText();
        var query = new ArrayList<String>();
        var headers = new LinkedHashMap<String, String>();
        JsonNode body = JSON.createObjectNode();
        for (var mapping : tool.path("mappings")) {
            JsonNode value = input.at(mapping.path("from").asText());
            String kind = mapping.path("in").asText(), target = mapping.path("target").asText();
            if (value.isMissingNode()) {
                if (kind.equals("path")) throw new McpFailure("MISSING_PATH_PARAMETER");
                continue;
            }
            switch (kind) {
                case "path" -> {
                    if (value.isNull()
                            || value.isContainerNode()
                            || Set.of(".", "..").contains(scalar(value))
                            || scalar(value).contains("/")
                            || scalar(value).contains("\\")
                            || scalar(value).contains("%"))
                        throw new McpFailure("INVALID_PATH_PARAMETER");
                    url = url.replace("{" + target + "}", encoded(scalar(value)));
                }
                case "query" -> query.add(encoded(target) + "=" + encoded(scalar(value)));
                case "header" -> {
                    String text = scalar(value);
                    if (text.contains("\r") || text.contains("\n"))
                        throw new McpFailure("INVALID_HTTP_HEADER");
                    headers.put(target, text);
                }
                case "body" -> body = assign(body, target, value);
            }
        }
        if (!query.isEmpty()) url += "?" + String.join("&", query);
        URI target = URI.create(url);
        if (!Objects.equals(template.getRawAuthority(), target.getRawAuthority())
                || !template.getScheme().equals(target.getScheme())
                || target.getRawPath().contains("/../")
                || target.getRawPath().contains("/./")
                || !target.normalize().equals(target)) throw new McpFailure("UNSAFE_ENDPOINT");
        Duration timeout = Duration.ofMillis(tool.at("/request/timeoutMs").asInt(10000));
        var request =
                HttpRequest.newBuilder(target)
                        .timeout(timeout)
                        .header("Accept", "application/json");
        if (secret != null
                && headers.keySet().stream().anyMatch(name -> name.equalsIgnoreCase(secret.name())))
            throw new McpFailure("INVALID_HTTP_HEADER");
        headers.forEach(request::header);
        if (secret != null) {
            if (secret.value() == null
                    || secret.value().isBlank()
                    || secret.value().contains("\r")
                    || secret.value().contains("\n"))
                throw new McpFailure("CREDENTIAL_UNAVAILABLE");
            request.header(secret.name(), secret.value());
        }
        if (Set.of("GET", "HEAD").contains(method))
            request.method(method, HttpRequest.BodyPublishers.noBody());
        else
            request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
        var future = http.sendAsync(request.build(), ignored -> new BoundedBody());
        try {
            var response = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            String contentType =
                    response.headers()
                            .firstValue("Content-Type")
                            .orElse("")
                            .toLowerCase(Locale.ROOT);
            if (!contentType.startsWith("application/json") && !contentType.contains("+json"))
                return error("HTTP_RESPONSE_NOT_JSON", response.statusCode(), NullNode.instance);
            JsonNode raw;
            try {
                raw = JSON.readTree(response.body());
                if (raw == null) throw new IllegalArgumentException();
            } catch (Exception e) {
                return error(
                        "HTTP_RESPONSE_INVALID_JSON", response.statusCode(), NullNode.instance);
            }
            raw = scrub(raw, secret);
            boolean successful = false;
            for (var code : tool.at("/response/success/statusCodes"))
                if (code.asInt() == response.statusCode()) successful = true;
            for (var assertion : tool.at("/response/success/assertions")) {
                var actual = raw.at(assertion.path("from").asText());
                successful &=
                        !actual.isMissingNode()
                                && (assertion.path("operator").asText().equals("exists")
                                        || actual.equals(assertion.path("value")));
            }
            if (!successful) return error("HTTP_BUSINESS_ERROR", response.statusCode(), raw);
            JsonNode output = raw;
            if (!tool.at("/response/fields").isMissingNode()
                    && !tool.at("/response/fields").isEmpty()) {
                var selected = JSON.createObjectNode();
                for (var field : tool.at("/response/fields")) {
                    var value = raw.at(field.path("from").asText());
                    if (!value.isMissingNode()) selected.set(field.path("name").asText(), value);
                }
                output = selected;
            }
            if (!output.isObject())
                return error("HTTP_OUTPUT_OBJECT_REQUIRED", response.statusCode(), output);
            if (tool.hasNonNull("outputSchema")
                    && !com.networknt.schema.SchemaRegistry.withDefaultDialect(
                                    com.networknt.schema.SpecificationVersion.DRAFT_2020_12)
                            .getSchema(tool.path("outputSchema"))
                            .validate(output)
                            .isEmpty())
                return error("HTTP_OUTPUT_SCHEMA_MISMATCH", response.statusCode(), output);
            return McpSchema.CallToolResult.builder()
                    .isError(false)
                    .structuredContent(output)
                    .addTextContent(output.toString())
                    .build();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new McpFailure("TOOL_RESULT_UNKNOWN");
        } catch (ExecutionException | TimeoutException e) {
            future.cancel(true);
            throw new McpFailure("TOOL_RESULT_UNKNOWN");
        }
    }

    static JsonNode assign(JsonNode root, String pointer, JsonNode value) {
        pointer(pointer);
        if (pointer.isEmpty()) return value.deepCopy();
        String[] segments = pointer.substring(1).split("/", -1);
        JsonNode current = root;
        for (int i = 0; i < segments.length; i++) {
            String key = segments[i].replace("~1", "/").replace("~0", "~");
            boolean last = i == segments.length - 1;
            JsonNode next =
                    last
                            ? value.deepCopy()
                            : segments[i + 1].matches("0|[1-9][0-9]{0,3}")
                                    ? JSON.createArrayNode()
                                    : JSON.createObjectNode();
            if (current.isObject()) {
                if (last || !current.has(key)) ((ObjectNode) current).set(key, next);
                current = current.path(key);
            } else if (current.isArray() && key.matches("0|[1-9][0-9]{0,3}")) {
                int index = Integer.parseInt(key);
                if (index > 1024) throw new McpFailure("INVALID_HTTP_MAPPING");
                var array = (ArrayNode) current;
                while (array.size() <= index) array.addNull();
                if (last || array.get(index).isNull()) array.set(index, next);
                current = array.get(index);
            } else throw new McpFailure("INVALID_HTTP_MAPPING");
        }
        return root;
    }

    static JsonNode scrub(JsonNode value, SecretHeader secret) {
        JsonNode clean = scrubNode(ToolPayloads.redact(value), secret, 0);
        if (secret != null) secret.rejectEcho(clean);
        return clean;
    }

    private static JsonNode scrubNode(JsonNode value, SecretHeader secret, int depth) {
        if (depth > 40) return TextNode.valueOf("[REDACTED]");
        if (value.isObject()) {
            var out = JSON.createObjectNode();
            value.fields()
                    .forEachRemaining(
                            e -> out.set(e.getKey(), scrubNode(e.getValue(), secret, depth + 1)));
            return out;
        }
        if (value.isArray()) {
            var out = JSON.createArrayNode();
            value.forEach(v -> out.add(scrubNode(v, secret, depth + 1)));
            return out;
        }
        if (value.isTextual()) {
            String text = value.asText();
            if (secret != null) {
                text = text.replace(secret.value(), "[REDACTED]");
                if (secret.value().startsWith("Bearer "))
                    text = text.replace(secret.value().substring(7), "[REDACTED]");
            }
            if (text.stripLeading().startsWith("{") || text.stripLeading().startsWith("["))
                try {
                    var embedded = JSON.readTree(text);
                    if (embedded != null && embedded.isContainerNode())
                        return TextNode.valueOf(
                                scrubNode(ToolPayloads.redact(embedded), secret, depth + 1)
                                        .toString());
                } catch (Exception ignored) {
                }
            return TextNode.valueOf(text);
        }
        return value;
    }

    static McpSchema.CallToolResult error(String code, int status, JsonNode response) {
        return McpSchema.CallToolResult.builder()
                .isError(true)
                .addTextContent(
                        JSON.valueToTree(
                                        Map.of(
                                                "error",
                                                code,
                                                "httpStatus",
                                                status,
                                                "response",
                                                response))
                                .toString())
                .build();
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        final CompletableFuture<byte[]> result = new CompletableFuture<>();
        final java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        Flow.Subscription subscription;

        public CompletionStage<byte[]> getBody() {
            return result;
        }

        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(1);
        }

        public void onNext(List<ByteBuffer> parts) {
            try {
                for (var p : parts) {
                    if (buffer.size() + p.remaining() > Gateway.MAX_RESPONSE_BYTES)
                        throw new java.io.IOException("Response limit");
                    byte[] bytes = new byte[p.remaining()];
                    p.get(bytes);
                    buffer.write(bytes);
                }
                subscription.request(1);
            } catch (Exception e) {
                subscription.cancel();
                result.completeExceptionally(e);
            }
        }

        public void onError(Throwable e) {
            result.completeExceptionally(e);
        }

        public void onComplete() {
            result.complete(buffer.toByteArray());
        }
    }
}
