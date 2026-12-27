package io.agentstudio.contracts.model;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ServiceLoader;

/** Server-to-server transport only. Neither the listener nor its identity comes from a model. */
public final class GatewayEndpoint {
    public static final String PATH = "/internal/v1/model/invoke";
    public static final String AUTH = "X-Studio-Gateway";
    public static final String PORT_ENV = "STUDIO_MODEL_GATEWAY_PORT";
    public static final String TOKEN_ENV = "STUDIO_MODEL_GATEWAY_TOKEN";

    private final URI uri;
    private final String credential;

    public GatewayEndpoint(int port, String token) {
        if (port < 1 || port > 65535 || token == null || !token.matches("[!-~]{32,512}"))
            throw new IllegalArgumentException("Invalid model gateway configuration");
        uri = URI.create("ws://127.0.0.1:" + port + PATH);
        credential = token;
    }

    public interface Provider {
        GatewayEndpoint endpoint();
    }

    public static String serviceToken() throws IOException {
        String path = System.getenv(TOKEN_ENV + "_FILE");
        String value = System.getenv(TOKEN_ENV);
        if (path == null) return value;
        try {
            var file = Path.of(path);
            var attrs = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (value != null || !file.isAbsolute() || !attrs.isRegularFile() || attrs.size() > 514
                    || !attrs.permissions().equals(PosixFilePermissions.fromString("rw-------"))
                    || ((Number) Files.getAttribute(file, "unix:uid", LinkOption.NOFOLLOW_LINKS)).longValue()
                            != new com.sun.security.auth.module.UnixSystem().getUid())
                throw new IOException();
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                return new String(input.readNBytes(515), StandardCharsets.US_ASCII).strip();
            }
        } catch (IOException | RuntimeException invalid) {
            throw new IOException("Invalid model gateway identity");
        }
    }

    /** The thin SPI runs in a non-Studio host. Read just the shared scalar, without a Spring context. */
    public static int port() throws IOException {
        String value = System.getenv(PORT_ENV);
        if (value == null) {
            try (var source = GatewayEndpoint.class.getResourceAsStream("application.yaml")) {
                if (source == null) throw new IOException("Missing model gateway configuration");
                var lines = new String(source.readAllBytes(), StandardCharsets.UTF_8).lines()
                        .filter(line -> line.startsWith(PORT_ENV + ":")).toList();
                if (lines.size() != 1) throw new IOException("Invalid model gateway port");
                value = lines.get(0).substring(PORT_ENV.length() + 1).strip();
            }
        }
        if (!value.matches("[1-9][0-9]{0,4}") || Integer.parseInt(value) > 65535)
            throw new IOException("Invalid model gateway port");
        return Integer.parseInt(value);
    }

    static GatewayEndpoint resolve() throws IOException {
        try {
            var local = ServiceLoader.load(Provider.class, GatewayEndpoint.class.getClassLoader()).findFirst();
            if (local.isPresent()) return local.get().endpoint();
            return new GatewayEndpoint(port(), serviceToken());
        } catch (RuntimeException invalid) {
            throw new IOException("Model gateway unavailable");
        }
    }

    URI uri() { return uri; }
    String credential() { return credential; }

    boolean sameServer(GatewayEndpoint other) {
        return uri.equals(other.uri) && credential.equals(other.credential);
    }
}
