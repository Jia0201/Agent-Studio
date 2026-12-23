package io.agentstudio.platform.config;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.InetAddress;
import java.net.URI;
import java.util.function.Predicate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Fail before opening the listener or checking out application DB connections. */
public final class DeploymentSecurity {
    private DeploymentSecurity() {}

    public static boolean production(Map<String, String> env) {
        String profile = env.get("STUDIO_ENV");
        if (profile == null) profile = PackagedDefaults.value("STUDIO_ENV");
        return switch (profile) {
            case "production" -> true;
            case "development", "test" -> false;
            default -> throw new IllegalArgumentException("Invalid STUDIO_ENV");
        };
    }

    /** A proxy is trusted by its actual connection, never by a forwarded header. */
    public static Predicate<InetAddress> ingress(PlatformConfiguration config) {
        String list = config.value("STUDIO_TRUSTED_INGRESS_ADDRESSES");
        if (list == null && !config.production()) return peer -> true;
        var peers = new HashSet<InetAddress>();
        if (list != null) {
            for (String value : list.split(",", -1)) {
                String address = value.trim();
                try {
                    if (!address.matches("[0-9]{1,3}(?:[.][0-9]{1,3}){3}")
                            && !(address.contains(":") && address.matches("[0-9a-fA-F:]+")))
                        throw new IllegalArgumentException();
                    InetAddress ip = InetAddress.getByName(address);
                    if (ip.isAnyLocalAddress() || ip.isMulticastAddress())
                        throw new IllegalArgumentException();
                    peers.add(ip);
                } catch (Exception invalid) {
                    throw new IllegalArgumentException("Only exact ingress IP addresses are accepted");
                }
            }
        }
        return peer -> peer.isLoopbackAddress() || peers.contains(peer);
    }

    public static void database(Map<String, String> env) {
        if (!production(env)) return;
        String user = env.getOrDefault("STUDIO_MYSQL_USER", "").trim();
        if (user.isEmpty() || user.equalsIgnoreCase("root") || user.contains("@"))
            throw new IllegalArgumentException("Dedicated application database user required");
        try {
            String url = env.get("STUDIO_MYSQL_URL");
            if (!url.startsWith("jdbc:mysql://")) throw new IllegalArgumentException();
            var uri = URI.create(url.substring(5));
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || uri.getRawQuery() == null || !uri.getPath().matches("/[a-zA-Z0-9_]+"))
                throw new IllegalArgumentException();
            boolean verified = false;
            var keys = new HashSet<String>();
            for (String pair : uri.getRawQuery().split("&", -1)) {
                var parts = pair.split("=", 2);
                if (parts.length != 2 || !parts[0].matches("[a-zA-Z]+")
                        || !keys.add(parts[0].toLowerCase(java.util.Locale.ROOT)))
                    throw new IllegalArgumentException();
                switch (parts[0]) {
                    case "sslMode" -> verified = "VERIFY_IDENTITY".equals(parts[1]);
                    case "connectionTimeZone", "characterEncoding", "serverTimezone",
                            "connectTimeout", "socketTimeout", "useUnicode" -> {
                        if (!parts[1].matches("[A-Za-z0-9/_+:-]+")) throw new IllegalArgumentException();
                    }
                    default -> throw new IllegalArgumentException();
                }
            }
            if (!verified) throw new IllegalArgumentException();
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Production requires a verified MySQL TLS URL");
        }
    }

    public static void account(PlatformConfiguration config, JsonNode account) {
        if (!config.production()) return;
        if (account == null || !account.path("secureCookie").asBoolean(false)
                || !account.path("origins").isArray() || account.path("origins").isEmpty()
                || account.has("encryptionKey") || !account.path("testEndpoints").isEmpty()
                || config.value("STUDIO_PRINCIPALS_FILE") != null)
            throw new IllegalArgumentException("Invalid production identity or storage settings");
        account.path("origins").forEach(origin -> httpsOrigin(origin.asText()));
        config.mobileOrigins().forEach(DeploymentSecurity::httpsOrigin);
    }

    private static String httpsOrigin(String input) {
        try {
            URI origin = URI.create(input);
            if (!"https".equals(origin.getScheme()) || origin.getHost() == null
                    || !origin.getRawPath().isEmpty() || origin.getRawUserInfo() != null
                    || origin.getRawFragment() != null || origin.getRawQuery() != null
                    || origin.getPort() == 0 || origin.getPort() > 65535)
                throw new IllegalArgumentException();
            return "https://" + origin.getHost().toLowerCase(java.util.Locale.ROOT)
                    + (origin.getPort() == -1 || origin.getPort() == 443 ? "" : ":" + origin.getPort());
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("HTTPS origin required");
        }
    }

    public static Set<String> modelOrigins(PlatformConfiguration config) {
        String configured = config.value("STUDIO_MODEL_ALLOWED_ORIGINS");
        if (configured == null && !config.production()) return Set.of();
        var origins = new HashSet<String>();
        for (var origin : config.required("STUDIO_MODEL_ALLOWED_ORIGINS").split(",", -1))
            origins.add(httpsOrigin(origin.trim()));
        return Set.copyOf(origins);
    }

    public static byte[] resourceKey(PlatformConfiguration config, JsonNode account) {
        try {
            String file = config.value("STUDIO_RESOURCE_KEY_FILE");
            if (file == null && config.production()) throw new IllegalArgumentException();
            if (file != null && Files.size(Path.of(file)) > 128) throw new IllegalArgumentException();
            byte[] key = Base64.getDecoder().decode(file == null
                    ? account.path("encryptionKey").asText() : Files.readString(Path.of(file)).strip());
            if (key.length != 32 || config.production() && java.util.Arrays.equals(key, new byte[32]))
                throw new IllegalArgumentException();
            return key;
        } catch (Exception invalid) {
            throw new IllegalArgumentException("Invalid platform resource encryption key");
        }
    }
}
