package io.agentstudio.agent.model;

import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.OkHttpTransport;

import okhttp3.OkHttpClient;

import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Official transport adapter: pin the checked DNS result through the actual connection. */
final class PinnedModelTransport {
    @FunctionalInterface
    interface Lookup {
        List<InetAddress> resolve(String host) throws UnknownHostException;
    }

    static OkHttpTransport create(String endpoint, Set<String> approvedEndpoints, Duration timeout)
            throws UnknownHostException {
        return new OkHttpTransport(
                client(
                        endpoint,
                        approvedEndpoints,
                        timeout,
                        host -> List.of(InetAddress.getAllByName(host))),
                HttpTransportConfig.defaults());
    }

    private static final OkHttpClient SHARED_CLIENT =
            new OkHttpClient.Builder()
                    .proxy(Proxy.NO_PROXY)
                    .connectionPool(new okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .retryOnConnectionFailure(false)
                    .addInterceptor(io.agentstudio.contracts.model.GatewayInterceptor.SHARED)
                    .build();

    static OkHttpClient client(
            String endpoint, Set<String> approvedEndpoints, Duration timeout, Lookup lookup)
            throws UnknownHostException {
        URI uri = URI.create(endpoint);
        boolean controlled = approvedEndpoints.contains(endpoint);
        if (uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null
                || !("https".equals(uri.getScheme())
                        || controlled && "http".equals(uri.getScheme())))
            throw new IllegalArgumentException("Model endpoint not allowed");
        if (timeout.toMillis() < 1 || timeout.toMillis() > 300000)
            throw new IllegalArgumentException("Invalid model request timeout");
        String host = uri.getHost();
        List<InetAddress> addresses = List.copyOf(lookup.resolve(host));
        if (addresses.isEmpty()
                || !controlled && addresses.stream().anyMatch(a -> !publicAddress(a)))
            throw new UnknownHostException("Non-public model endpoint rejected");
        return SHARED_CLIENT.newBuilder()
                .connectTimeout(Math.min(10000, timeout.toMillis()), TimeUnit.MILLISECONDS)
                .readTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
                .writeTimeout(Math.min(30000, timeout.toMillis()), TimeUnit.MILLISECONDS)
                .callTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
                .dns(
                        requested -> {
                            if (!host.equals(requested))
                                throw new UnknownHostException("Unpinned model hostname");
                            return addresses;
                        })
                .build();
    }

    static boolean publicAddress(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) return false;
        byte[] b = address.getAddress();
        if (b.length == 4) {
            int first = b[0] & 255, second = b[1] & 255;
            return first != 0
                    && first < 224
                    && !(first == 100 && second >= 64 && second <= 127)
                    && !(first == 198 && (second == 18 || second == 19));
        }
        return b.length == 16 && (b[0] & 0xe0) == 0x20;
    }
}
