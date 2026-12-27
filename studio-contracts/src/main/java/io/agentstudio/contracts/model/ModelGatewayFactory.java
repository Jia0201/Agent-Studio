package io.agentstudio.contracts.model;

import java.io.IOException;
import java.util.ServiceLoader;
import java.util.Set;

/** Platform composition SPI. Only the platform supplies storage and owns the gateway lifecycle. */
public interface ModelGatewayFactory {
    static ModelGatewayFactory installed() {
        return ServiceLoader.load(ModelGatewayFactory.class).findFirst().orElseThrow(
                () -> new IllegalStateException("Model gateway implementation unavailable"));
    }

    ModelGateway create(ModelGateway.Store store);

    record Listener(int port, int threads, int backlog, int idleSeconds, int maxRequestBytes) {
        public Listener {
            if (port < 0 || port > 65535 || threads < 129 || threads > 512 || backlog < 1 || backlog > 1024
                    || idleSeconds < 1 || idleSeconds > 600 || maxRequestBytes < 1024 || maxRequestBytes > 536870912)
                throw new IllegalArgumentException("Invalid model gateway listener configuration");
        }
    }

    AutoCloseable listen(Listener listener, String token, ModelGateway gateway,
                         Set<String> endpoints, Set<String> origins) throws IOException;
}
