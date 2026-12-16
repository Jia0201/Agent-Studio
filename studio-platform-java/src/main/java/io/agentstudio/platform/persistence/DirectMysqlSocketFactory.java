package io.agentstudio.platform.persistence;

import com.mysql.cj.conf.PropertySet;
import com.mysql.cj.protocol.StandardSocketFactory;

import java.net.Proxy;
import java.net.Socket;

/**
 * For the explicitly selected database interface. Connector/J still owns binding, timeouts and TLS.
 */
public final class DirectMysqlSocketFactory extends StandardSocketFactory {
    @Override
    protected Socket createSocket(PropertySet properties) {
        return new Socket(Proxy.NO_PROXY);
    }
}
