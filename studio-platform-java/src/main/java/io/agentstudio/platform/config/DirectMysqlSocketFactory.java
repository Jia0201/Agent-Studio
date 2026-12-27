package io.agentstudio.platform.config;

import com.mysql.cj.conf.PropertyKey;
import com.mysql.cj.conf.PropertySet;
import com.mysql.cj.protocol.StandardSocketFactory;

import java.io.Closeable;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.Socket;

/**
 * For the explicitly selected database interface. Connector/J still owns binding, timeouts and TLS.
 * Dynamically re-resolves the interface's current IPv4 address so DHCP / Wi-Fi switches do not
 * wedge the HikariCP pool on a stale localSocketAddress.
 */
public final class DirectMysqlSocketFactory extends StandardSocketFactory {
    private static volatile String boundInterface;

    static void bindInterface(String networkInterface) {
        boundInterface = networkInterface;
    }

    static String resolveIpv4(String networkInterface) throws java.net.SocketException {
        var network = NetworkInterface.getByName(networkInterface);
        if (network == null || !network.isUp())
            throw new IllegalStateException("Configured MySQL network interface is unavailable");
        return network.inetAddresses()
                .filter(Inet4Address.class::isInstance)
                .findFirst()
                .orElseThrow(
                        () ->
                                new IllegalStateException(
                                        "Configured MySQL network interface has no IPv4 address"))
                .getHostAddress();
    }

    @Override
    public <T extends Closeable> T connect(
            String host, int portNumber, PropertySet props, int loginTimeout) throws IOException {
        String iface = boundInterface;
        if (iface != null && !iface.isBlank() && props != null) {
            try {
                String current = resolveIpv4(iface);
                props.getStringProperty(PropertyKey.localSocketAddress).setValue(current);
            } catch (IllegalStateException | java.net.SocketException ignored) {
                // Fall back to the configured localSocketAddress if the interface is transiently cycling.
            }
        }
        return super.connect(host, portNumber, props, loginTimeout);
    }

    @Override
    protected Socket createSocket(PropertySet properties) {
        return new Socket(Proxy.NO_PROXY);
    }
}
