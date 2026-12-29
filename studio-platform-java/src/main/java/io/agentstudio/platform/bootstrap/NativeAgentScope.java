package io.agentstudio.platform.bootstrap;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.contracts.PrivateFiles;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Optional Managed Service connection. This identity cannot select a namespace or execute scripts. */
final class NativeAgentScope {
    private static final String FILE = "STUDIO_AGENT_NATIVE_INTEGRATION_FILE";
    private static final String MODEL_TOKEN_ENV = "STUDIO_AGENT_NATIVE_RESOURCE_TOKEN";
    private static final Set<String> FIELDS =
            Set.of("baseUrl", "runtimeBaseUrl", "token", "internalToken", "scopes");

    final ServiceOrigins origins;
    final OfficialServiceClient client;
    final String modelToken;

    static NativeAgentScope load(
            PlatformConfiguration config, JsonNode gateway, Set<String> principalTokens)
            throws IOException {
        String file = config.value(FILE);
        if (file == null) {
            if (config.value(MODEL_TOKEN_ENV) != null
                    || config.value("STUDIO_TRUSTED_NATIVE_GATEWAY_ORIGIN") != null
                    || config.value("STUDIO_TRUSTED_NATIVE_DATAPLANE_ORIGIN") != null)
                throw new IllegalArgumentException("Missing native integration file");
            return null;
        }
        if (gateway == null)
            throw new IllegalArgumentException("Native integration requires a primary gateway");
        Path path = Path.of(file);
        try {
            return new NativeAgentScope(config, gateway, principalTokens, path, read(path));
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            // Jackson diagnostics can include raw credentials and private paths.
            throw new IllegalArgumentException("Invalid native integration document");
        }
    }

    private static JsonNode read(Path path) throws IOException {
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(65537);
            if (bytes.length > 65536)
                throw new IllegalArgumentException("Oversized native integration file");
            return ConfigurationStore.JSON.reader()
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(bytes);
        }
    }

    /** The launcher may atomically replace the bearer in the same private file. All other
     * settings, including origins and data-plane credentials, are pinned until restart. */
    private static String readBearer(Path path, UserPrincipal owner, JsonNode pinned, Set<String> reserved) {
        try {
            if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                var attrs = Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isRegularFile() || !owner.equals(attrs.owner())
                        || !Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
                                .containsAll(attrs.permissions()))
                    throw new IllegalArgumentException();
            } else {
                PrivateFiles.requireFile(path);
                if (!owner.equals(Files.getOwner(path, LinkOption.NOFOLLOW_LINKS)))
                    throw new IllegalArgumentException();
            }
            var next = read(path);
            String token = next.path("token").textValue();
            if (token == null || !token.matches("[!-~]{32,4096}") || reserved.contains(token)
                    || !pinned.equals(((com.fasterxml.jackson.databind.node.ObjectNode) next).put("token", "")))
                throw new IllegalArgumentException();
            return token;
        } catch (IOException | RuntimeException invalid) {
            throw new ConfigurationStore.Failure(503, "AGENTSCOPE_NATIVE_UNAVAILABLE");
        }
    }

    private NativeAgentScope(PlatformConfiguration config, JsonNode gateway,
            Set<String> principalTokens, Path path, JsonNode doc) throws IOException {
        if (doc == null || !doc.isObject()
                || doc.has("scopes") && (!doc.path("scopes").isArray() || !doc.path("scopes").isEmpty()))
            throw new IllegalArgumentException("Native integration requires dynamic scopes");
        doc.fieldNames().forEachRemaining(name -> {
            if (!FIELDS.contains(name) || !name.equals("scopes") && !doc.path(name).isTextual())
                throw new IllegalArgumentException("Invalid native integration field");
        });
        URI control = URI.create(doc.path("baseUrl").asText());
        URI runtime = URI.create(doc.path("runtimeBaseUrl").asText());
        origins = config.origins().nativeAgentScope(
                URI.create(gateway.path("baseUrl").asText()), control, runtime);
        String token = doc.path("token").asText();
        String internal = doc.path("internalToken").asText();
        modelToken = config.required(MODEL_TOKEN_ENV);
        var used = new HashSet<>(principalTokens);
        used.add(gateway.path("token").asText());
        used.add(gateway.path("internalToken").asText());
        for (var key : List.of("STUDIO_PLATFORM_RESOURCE_TOKEN", "STUDIO_SKILL_EXECUTION_TOKEN",
                "SKILL_SANDBOX_AUTH_KEY", "STUDIO_SESSION_SANDBOX_TOKEN", "STUDIO_AGENT_RUNTIME_TOKEN",
                "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", "STUDIO_MCP_PLATFORM_TOKEN", "STUDIO_EVAL_SERVICE_TOKEN",
                "STUDIO_OBS_PROXY_SECRET", "STUDIO_MYSQL_PASSWORD"))
            used.add(config.value(key));
        for (var secret : List.of(token, internal, modelToken))
            if (!secret.matches("[!-~]{32,4096}") || !used.add(secret))
                throw new IllegalArgumentException("Dedicated native credentials required");
        used.remove(token);
        var owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS);
        var pinned = ((com.fasterxml.jackson.databind.node.ObjectNode) doc).put("token", "");
        client = new OfficialServiceClient(
                        control, token, ConfigurationStore.JSON.createArrayNode(), 256, origins)
                .preProvisionedScopes("default", () -> readBearer(path, owner, pinned, used))
                .runtime(runtime, internal);
    }
}
