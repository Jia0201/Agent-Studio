package io.agentstudio.platform.config;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;

/** A trusted deployment selects the peer. Never accept a request-supplied destination. */
public final class EvaluationOrigin {
    private EvaluationOrigin() {}

    static String validate(String url, int port) {
        // Only the listen port may be interpolated. Never resolve credentials into a URL.
        if (url == null) throw invalid();
        url = url.replace("${STUDIO_EVAL_PORT}", Integer.toString(port));
        try {
            URI uri = URI.create(url);
            if (uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null || !uri.getRawPath().isEmpty()
                    || uri.getRawAuthority().endsWith(":") || uri.getPort() == 0 || uri.getPort() > 65535)
                throw invalid();
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if ("http".equals(uri.getScheme()) && "127.0.0.1".equals(host) && uri.getPort() == port)
                return uri.toASCIIString();
            if (!"https".equals(uri.getScheme())) throw invalid();
            if (host.endsWith(".") || host.contains("%") || host.equals("localhost")
                    || host.equals("metadata") || host.startsWith("metadata.")) throw invalid();
            // OkHttp can bypass DNS for IP literals, so validate them here as well.
            if (host.startsWith("[") || host.matches("[0-9.]+")) {
                if (!host.startsWith("[")) {
                    if (!host.matches("[0-9]{1,3}([.][0-9]{1,3}){3}")) throw invalid();
                    for (var part : host.split("[.]")) if (Integer.parseInt(part) > 255) throw invalid();
                }
                InetAddress address = InetAddress.getByName(host);
                if (!allowed(address) || !host.startsWith("[") && !host.equals(address.getHostAddress()))
                    throw invalid();
            }
            return uri.toASCIIString();
        } catch (IllegalArgumentException | UnknownHostException rejected) {
            throw invalid();
        }
    }

    /** Validate every DNS answer at connection time, including subsequent reconnects. */
    public static List<InetAddress> lookup(String host) throws UnknownHostException {
        var addresses = List.of(InetAddress.getAllByName(host));
        for (var address : addresses)
            if (!allowed(address) && !"127.0.0.1".equals(host))
                throw new UnknownHostException("Unapproved evaluation service address");
        return addresses;
    }

    private static boolean allowed(InetAddress address) {
        // Private subnets can host a TLS peer. Link local and cloud metadata endpoints cannot.
        return !address.isAnyLocalAddress() && !address.isMulticastAddress() && !address.isLinkLocalAddress()
                && !(address instanceof Inet6Address ip && ip.isIPv4CompatibleAddress())
                && !address.isLoopbackAddress() && !"100.100.100.200".equals(address.getHostAddress())
                && !"fd00:ec2:0:0:0:0:0:254".equals(address.getHostAddress());
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid STUDIO_EVAL_URL");
    }
}
