package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.fail;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ProtocolException;
import java.net.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import okhttp3.*;
import okio.BufferedSink;

/** A declaration selects an independently approved connection. No implicit platform DB access. */
public final class ToolConnections {
    private ToolConnections() {}
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int MAX_BYTES = 32768;
    private static final Semaphore SLOTS = new Semaphore(12);
    private static final String JSON_TYPE = "application/json";
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String MULTIPART = "multipart/form-data";
    private static final Set<String> TYPES = Set.of(JSON_TYPE, FORM, MULTIPART);
    private static final Pattern PATH_FIELD = Pattern.compile("/\\{([A-Za-z_][A-Za-z0-9_-]{0,63})\\}(?=/|$)");

    public static void validate(JsonNode config) {
        if (config.has("fileField")
                && (!"POST".equals(config.path("method").textValue())
                    || !MULTIPART.equals(config.path("contentType").textValue())
                    || !config.path("fileField").isTextual()
                    || !config.path("fileField").textValue().matches("[A-Za-z_][A-Za-z0-9_-]{0,63}")))
            throw fail(400, "INVALID_TOOL_FILE_FIELD");
        String method = config.path("method").asText("");
        if (!"http".equals(config.path("kind").textValue())
                || !Set.of("GET", "POST", "PUT", "DELETE").contains(method)
                || config.has("contentType") && (!"POST".equals(method)
                    || !TYPES.contains(config.path("contentType").asText(""))))
            throw fail(400, "INVALID_TOOL_HTTP");
        var fields = pathFields(config.path("url").asText(""));
        if (config.has("fileField") && fields.contains(config.path("fileField").textValue()))
            throw fail(400, "INVALID_TOOL_FILE_FIELD");
    }

    static Set<String> pathFields(String url) {
        if (url == null || url.length() > 2048 || url.indexOf("://") <= 0)
            throw fail(400, "INVALID_TOOL_HTTP");
        var fields = new LinkedHashSet<String>();
        int start = url.indexOf('/', url.indexOf("://") + 3);
        // Mask only whole path segments for URI validation. Braces in the authority,
        // partial segments and malformed fields are left intact and rejected by URI.
        String checked = start < 0 ? url : url.substring(0, start)
                + PATH_FIELD.matcher(url.substring(start)).replaceAll(match -> {
                    fields.add(match.group(1));
                    return "/_";
                });
        try {
            URI uri = URI.create(checked);
            if (uri.getHost() != null && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && uri.getPort() != 0 && uri.getPort() < 65536
                    && uri.normalize().equals(uri)
                    && uri.getRawPath().matches("[a-zA-Z0-9_./~-]*")
                    && ("https".equals(uri.getScheme()) ||
                        "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost())))
                return Collections.unmodifiableSet(fields);
        } catch (IllegalArgumentException invalid) {
            // URI diagnostics may contain untrusted query parameters.
        }
        throw fail(400, "INVALID_TOOL_HTTP");
    }

    private static HttpUrl bindPath(String template, JsonNode args, ObjectNode remaining) {
        // Build from the validated origin. A value can only replace one segment, never the URL.
        var base = HttpUrl.get(template);
        var url = base.newBuilder();
        for (int i = 0; i < base.pathSegments().size(); i++) {
            String segment = base.pathSegments().get(i);
            if (!segment.startsWith("{")) continue;
            String key = segment.substring(1, segment.length() - 1);
            String value = scalar(args.path(key));
            if (value.isBlank() || ".".equals(value.strip()) || "..".equals(value.strip())
                    || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0 || value.indexOf('%') >= 0
                    || value.codePoints().anyMatch(Character::isISOControl)
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(value))
                throw fail(400, "INVALID_TOOL_ARGUMENTS");
            String encoded = URLEncoder.encode(value, StandardCharsets.UTF_8)
                    .replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
            url.setEncodedPathSegment(i, encoded);
            remaining.remove(key);
        }
        return url.build();
    }

    public static JsonNode execute(WorkspacePrincipal owner, JsonNode config, JsonNode arguments) {
        return execute(owner, config, arguments, System.getenv("STUDIO_TOOL_CONNECTIONS_FILE"));
    }

    static JsonNode execute(WorkspacePrincipal owner, JsonNode config, JsonNode args, String file) {
        return execute(owner, config, args, file, List.of());
    }

    static JsonNode execute(WorkspacePrincipal owner, JsonNode config, JsonNode args, String file,
                            List<ToolUpload> uploads) {
        validate(config);
        if (!args.isObject()) throw fail(400, "INVALID_TOOL_ARGUMENTS");
        String fileField = config.path("fileField").textValue();
        if (uploads == null || (fileField == null && !uploads.isEmpty())
                || (fileField != null && (uploads.isEmpty() || args.has(fileField))))
            throw fail(400, "INVALID_TOOL_FILES");
        if (!SLOTS.tryAcquire()) throw fail(429, "TOOL_BUSY");
        try {
            var remaining = (ObjectNode) args.deepCopy();
            var base = bindPath(config.get("url").textValue(), args, remaining);
            // A configured deployment policy is authoritative. Never fall back on denial.
            JsonNode rule = file == null ? publicEndpoint(config, base) : approved(owner, config, read(file));
            return http(rule, base, remaining, config.path("contentType").asText(JSON_TYPE), fileField, uploads);
        } finally {
            SLOTS.release();
        }
    }

    private static JsonNode read(String file) {
        try {
            if (file == null || file.isBlank()) throw new IOException();
            var path = Path.of(file);
            var attr = Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
            if (!attr.isRegularFile() || !attr.permissions().equals(PosixFilePermissions.fromString("rw-------"))
                    || !attr.owner().getName().equals(System.getProperty("user.name")) || attr.size() > 1048576)
                throw new IOException();
            try (var in = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                var bytes = in.readNBytes(1048577);
                try {
                    if (bytes.length > 1048576) throw new IOException();
                    JsonNode list = JSON.readTree(bytes).path("connections");
                    if (!list.isArray()) throw new IOException();
                    return list;
                } finally { Arrays.fill(bytes, (byte) 0); }
            }
        } catch (IOException | RuntimeException invalid) {
            throw fail(503, "TOOL_CONNECTIONS_UNAVAILABLE");
        }
    }

    static JsonNode approved(WorkspacePrincipal owner, JsonNode config, JsonNode rules) {
        JsonNode found = null;
        for (var rule : rules) {
            if (!owner.tenantId().equals(rule.path("tenantId").textValue())
                    || !owner.workspaceId().equals(rule.path("workspaceId").textValue())
                    || !owner.userId().equals(rule.path("userId").textValue())
                    || !config.path("kind").equals(rule.path("kind"))) continue;
            if (!config.path("method").equals(rule.path("method"))
                    || !config.path("url").equals(rule.path("url"))) continue;
            // Existing method/URL rules remain valid. An explicit policy type narrows POST.
            if (rule.has("contentType") && (!"POST".equals(config.path("method").textValue())
                    || !config.path("contentType").asText(JSON_TYPE).equals(rule.path("contentType").textValue())))
                continue;
            if (found != null) throw fail(403, "TOOL_CONNECTION_DENIED");
            found = rule;
        }
        if (found == null) throw fail(403, "TOOL_CONNECTION_DENIED");
        return found;
    }

    private static String scalar(JsonNode value) {
        if (!value.isTextual() && !value.isBoolean() && !value.isNumber())
            throw fail(400, "INVALID_TOOL_ARGUMENTS");
        return value.asText();
    }

    private static RequestBody body(JsonNode args, String type, String fileField, List<ToolUpload> uploads)
            throws IOException {
        if (JSON_TYPE.equals(type))
            return RequestBody.create(JSON.writeValueAsBytes(args), MediaType.get(JSON_TYPE));

        var fields = new ArrayList<Map.Entry<String, String>>();
        args.fields().forEachRemaining(entry -> {
            if (!entry.getKey().matches("[A-Za-z_][A-Za-z0-9_-]{0,63}"))
                throw fail(400, "INVALID_TOOL_ARGUMENTS");
            var value = entry.getValue();
            if (value.isArray()) {
                for (var item : value) fields.add(Map.entry(entry.getKey(), scalar(item)));
            } else fields.add(Map.entry(entry.getKey(), scalar(value)));
        });
        if (FORM.equals(type)) {
            var form = new FormBody.Builder();
            fields.forEach(field -> form.add(field.getKey(), field.getValue()));
            return form.build();
        }
        // OkHttp disallows a multipart body with zero parts. Empty arrays produce no part.
        if (fields.isEmpty() && uploads.isEmpty()) {
            String boundary = UUID.randomUUID().toString();
            return RequestBody.create(("--" + boundary + "--\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                    MediaType.get(MULTIPART + "; boundary=" + boundary));
        }
        var multipart = new MultipartBody.Builder().setType(MultipartBody.FORM);
        fields.forEach(field -> multipart.addFormDataPart(field.getKey(), field.getValue()));
        for (var upload : uploads) {
            multipart.addFormDataPart(fileField, upload.name(),
                    RequestBody.create(upload.bytes(), MediaType.get(upload.contentType())));
        }
        return multipart.build();
    }

    private static RequestBody oneShot(RequestBody body) {
        return new RequestBody() {
            @Override public boolean isOneShot() { return true; }
            @Override public long contentLength() throws IOException { return body.contentLength(); }
            @Override public MediaType contentType() { return body.contentType(); }
            @Override public void writeTo(BufferedSink sink) throws IOException { body.writeTo(sink); }
        };
    }

    private static JsonNode http(JsonNode rule, HttpUrl base, JsonNode args, String type, String fileField,
                                 List<ToolUpload> uploads) {
        String method = rule.get("method").textValue();
        boolean write = !"GET".equals(method);
        String failureCode = write ? "TOOL_RESULT_UNKNOWN" : "TOOL_HTTP_FAILED";
        try {
            String address = rule.path("address").asText("");
            if (!address.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) throw fail(403, "TOOL_CONNECTION_DENIED");
            InetAddress target = InetAddress.getByName(address);
            if (!address.equals(target.getHostAddress()) || target.isAnyLocalAddress() || target.isLinkLocalAddress()
                    || target.isMulticastAddress() || (target.isLoopbackAddress() && !address.equals(base.host()))
                    || (base.host().matches("[0-9.]+") && !address.equals(base.host())))
                throw fail(403, "TOOL_CONNECTION_DENIED");
            var sent = new AtomicBoolean();
            var client = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                    .dns(host -> {
                        if (!base.host().equals(host)) throw new java.net.UnknownHostException();
                        return List.of(target);
                    })
                    .connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS))
                    .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
                    .addNetworkInterceptor(chain -> {
                        // A bodyless DELETE cannot advertise isOneShot. Block HTTP follow-ups,
                        // including a 503 with Retry-After: 0, before a second request is sent.
                        if (!sent.compareAndSet(false, true)) throw new ProtocolException("Repeated tool request");
                        return chain.proceed(chain.request());
                    })
                    .callTimeout(10, TimeUnit.SECONDS).connectTimeout(3, TimeUnit.SECONDS).build();
            var url = base.newBuilder();
            var request = new Request.Builder().header("Accept", "application/json");
            if ("POST".equals(method) || "PUT".equals(method)) {
                request.method(method, oneShot(body(args, type, fileField, uploads)));
            } else {
                request.method(method, null);
                args.fields().forEachRemaining(entry -> url.addQueryParameter(entry.getKey(), scalar(entry.getValue())));
            }
            try (var response = client.newCall(request.url(url.build()).build()).execute()) {
                if (!response.isSuccessful()) throw fail(502, failureCode);
                byte[] bytes = response.body() == null ? new byte[0]
                        : response.body().byteStream().readNBytes(MAX_BYTES + 1);
                if (write && bytes.length == 0) return JSON.createObjectNode().put("status", response.code());
                if (bytes.length > MAX_BYTES) throw fail(422, "TOOL_RESULT_TOO_LARGE");
                JsonNode result = JSON.readTree(bytes);
                if (result == null || result.isMissingNode()) throw new IOException();
                return result;
            }
        } catch (ConfigurationStore.Failure failure) {
            throw failure;
        } catch (Exception failure) {
            throw fail(502, failureCode);
        }
    }

    /** Only publicly routed HTTPS endpoints on the standard port qualify without a private rule. */
    private static JsonNode publicEndpoint(JsonNode config, HttpUrl url) {
        String host = url.host();
        if (!url.isHttps() || url.port() != 443 || !host.matches("[a-z0-9.-]+[.][a-z]{2,63}")
                || host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".localhost"))
            throw fail(403, "TOOL_CONNECTION_DENIED");
        try {
            InetAddress target = null;
            for (var resolved : InetAddress.getAllByName(host)) {
                if (!(resolved instanceof java.net.Inet4Address)) continue;
                if (!publicAddress(resolved)) throw fail(403, "TOOL_CONNECTION_DENIED");
                if (target == null) target = resolved;
            }
            if (target == null) throw fail(403, "TOOL_CONNECTION_DENIED");
            return ((com.fasterxml.jackson.databind.node.ObjectNode) config.deepCopy())
                    .put("address", target.getHostAddress());
        } catch (java.net.UnknownHostException invalid) {
            throw fail(502, "TOOL_HTTP_FAILED");
        }
    }

    static boolean publicAddress(InetAddress ip) {
        byte[] a = ip.getAddress();
        if (a.length != 4 || ip.isAnyLocalAddress() || ip.isLoopbackAddress() || ip.isLinkLocalAddress()
                || ip.isSiteLocalAddress() || ip.isMulticastAddress()) return false;
        int first = a[0] & 255, second = a[1] & 255, third = a[2] & 255;
        return first > 0 && first < 224
                && !(first == 100 && second >= 64 && second <= 127)
                && !(first == 192 && (second == 0 || second == 88 && third == 99))
                && !(first == 198 && (second == 18 || second == 19 || second == 51 && third == 100))
                && !(first == 203 && second == 0 && third == 113)
                && !ip.getHostAddress().equals("168.63.129.16");
    }
}
