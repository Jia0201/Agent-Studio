package io.agentstudio.modelgateway;

import io.agentstudio.contracts.model.ModelGateway;
import io.agentstudio.contracts.model.ModelGatewayFactory;
import io.agentstudio.modelgateway.http.GatewayServer;
import io.agentstudio.modelgateway.http.ProviderTargets;
import io.agentstudio.modelgateway.service.GatewayTraffic;
import java.io.IOException;
import java.time.Clock;
import java.util.Set;

public final class GatewayFactory implements ModelGatewayFactory {
    @Override public ModelGateway create(ModelGateway.Store store) {
        return new GatewayTraffic(store, Clock.systemUTC());
    }

    @Override public AutoCloseable listen(Listener listener, String token, ModelGateway gateway,
                                          Set<String> endpoints, Set<String> origins) throws IOException {
        return new GatewayServer(listener, token, gateway, new ProviderTargets(endpoints, origins));
    }
}
