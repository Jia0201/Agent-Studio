package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.resources.Resources;

import okhttp3.*;

import java.net.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Explicit read-only directory probe. No redirects, retries, generation, or response-body
 * disclosure.
 */
public final class CredentialProbe {
    static boolean publicAddress(InetAddress a) {
        byte[] b = a.getAddress();
        return !a.isAnyLocalAddress()
                && !a.isLoopbackAddress()
                && !a.isLinkLocalAddress()
                && !a.isSiteLocalAddress()
                && !a.isMulticastAddress()
                && !(b.length == 4
                        && ((b[0] & 255) == 0
                                || (b[0] & 255) >= 224
                                || (b[0] & 255) == 100
                                        && (b[1] & 255) >= 64
                                        && (b[1] & 255) <= 127))
                && !(b.length == 16 && (b[0] & 254) == 252);
    }

    public static Object testDeployment(Resources r, Accounts.Actor a, String deploymentId)
            throws Exception {
        var triple =
                r.db.read(
                        c -> {
                            var deployment = r.get(c, a, "deployment", deploymentId, null, false);
                            var credential =
                                    r.get(
                                            c,
                                            a,
                                            "credential",
                                            deployment.path("credentialId").asText(),
                                            null,
                                            false);
                            if (!credential.path("enabled").asBoolean()
                                    || credential.path("revoked").asBoolean())
                                throw fail(404, "CREDENTIAL_UNAVAILABLE");
                            var provider =
                                    r.get(
                                            c,
                                            a,
                                            "provider",
                                            deployment.path("providerId").asText(),
                                            null,
                                            false);
                            return List.of(deployment, credential, provider);
                        });
        var deployment = triple.get(0);
        var credential = triple.get(1);
        var provider = triple.get(2);
        String base = resolveProbeBase(deployment, provider);
        return probe(r, a, deploymentId, "deployment.probed", base, provider, credential);
    }

    private static String resolveProbeBase(
            com.fasterxml.jackson.databind.JsonNode deployment,
            com.fasterxml.jackson.databind.JsonNode provider) {
        var endpoints = deployment.path("config").path("endpointConfig");
        var chat = endpoints.path("chat");
        String mode = chat.path("addressMode").asText("inherit");
        if (mode.equals("model-base") && !chat.path("baseUrlOverride").asText().isBlank()) {
            return chat.path("baseUrlOverride").asText();
        }
        if (mode.equals("full-url") && !chat.path("requestUrl").asText().isBlank()) {
            String requestUrl = chat.path("requestUrl").asText();
            for (String suffix :
                    List.of(
                            "/chat/completions",
                            "/responses",
                            "/messages",
                            "/images/generations",
                            "/images/edits")) {
                if (requestUrl.endsWith(suffix)) {
                    return requestUrl.substring(0, requestUrl.length() - suffix.length());
                }
            }
        }
        return provider.path("baseUrl").asText();
    }

    public static Object test(Resources r, Accounts.Actor a, String id) throws Exception {
        var pair =
                r.db.read(
                        c -> {
                            var credential = r.get(c, a, "credential", id, null, false);
                            if (!credential.path("enabled").asBoolean()
                                    || credential.path("revoked").asBoolean())
                                throw fail(404, "CREDENTIAL_UNAVAILABLE");
                            return List.of(
                                    credential,
                                    r.get(
                                            c,
                                            a,
                                            "provider",
                                            credential.path("providerId").asText(),
                                            null,
                                            false));
                        });
        var credential = pair.get(0);
        var provider = pair.get(1);
        return probe(
                r,
                a,
                id,
                "credential.probed",
                provider.path("baseUrl").asText(),
                provider,
                credential);
    }

    private static Object probe(
            Resources r,
            Accounts.Actor a,
            String auditTargetId,
            String auditAction,
            String base,
            com.fasterxml.jackson.databind.JsonNode provider,
            com.fasterxml.jackson.databind.JsonNode credential)
            throws Exception {
        var client = directoryClient(r, base);
        int status;
        try {
            String secret = r.modelSecret(a, credential, provider.path("id").asText());
            var request = new Request.Builder().url(base.replaceAll("/$", "") + "/models");
            try (var response = client.newCall(
                    directoryRequest(request, provider.path("protocol").asText(), secret)).execute()) {
                status = response.code();
            }
        } catch (java.io.IOException e) {
            throw fail(502, "CREDENTIAL_PROBE_UNAVAILABLE");
        } finally {
            close(client);
        }
        r.db.tx(
                c -> {
                    audit(c, a, auditAction, auditTargetId);
                    return null;
                });
        return Map.of(
                "ok",
                status >= 200 && status < 300,
                "message",
                status >= 200 && status < 300
                        ? "模型接口连接成功"
                        : "连接测试返回 HTTP " + status);
    }

    static OkHttpClient directoryClient(Resources resources, String url) {
        resources.modelEndpoint(url);
        URI uri = URI.create(url);
        boolean controlled = resources.testEndpoints.contains(url);
        return new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .callTimeout(10, TimeUnit.SECONDS)
                .dns(host -> {
                    if (!host.equals(uri.getHost()))
                        throw new UnknownHostException("Host mismatch");
                    var addresses = List.of(InetAddress.getAllByName(host));
                    if (!controlled && addresses.stream().anyMatch(v -> !publicAddress(v)))
                        throw new UnknownHostException("Non-public endpoint rejected");
                    return addresses;
                })
                .addNetworkInterceptor(chain -> {
                    // OkHttp may replay a 503 with Retry-After: 0 even with connection retries off.
                    var response = chain.proceed(chain.request());
                    return response.code() == 503
                            ? response.newBuilder().removeHeader("Retry-After").build()
                            : response;
                })
                .build();
    }

    static Request directoryRequest(Request.Builder request, String protocol, String secret) {
        switch (protocol) {
            case "anthropic" ->
                    request.header("x-api-key", secret).header("anthropic-version", "2023-06-01");
            case "gemini" -> request.header("x-goog-api-key", secret);
            default -> request.header("Authorization", "Bearer " + secret);
        }
        return request.get().build();
    }

    static void close(OkHttpClient client) {
        client.connectionPool().evictAll();
        client.dispatcher().executorService().shutdown();
    }
}
