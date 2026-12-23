package io.agentstudio.agent.runtime.gateway.storage;

import com.mysql.cj.conf.PropertySet;
import com.mysql.cj.protocol.StandardSocketFactory;

import java.net.Proxy;
import java.net.Socket;

/** Connector/J still performs the handshake, TLS negotiation and timeout handling. */
public final class DirectMysqlSocketFactory extends StandardSocketFactory {
    @Override
    protected Socket createSocket(PropertySet properties) {
        return new Socket(Proxy.NO_PROXY);
    }
}
