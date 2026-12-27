package io.agentstudio.modelgateway.http;

import io.agentstudio.contracts.model.GatewayEndpoint;
import io.agentstudio.contracts.model.ModelGateway;
import io.agentstudio.contracts.model.ModelGatewayFactory.Listener;
import io.agentstudio.modelgateway.service.GatewayTraffic;
import java.time.Clock;
import java.util.Set;
import java.util.UUID;

/** Included exclusively in the test classifier. Integration fixtures still traverse the real relay. */
public final class LoopbackFixture implements GatewayEndpoint.Provider {
    private static final ThreadLocal<GatewayEndpoint> OVERRIDE = new ThreadLocal<>();
    private static final GatewayEndpoint LOCAL = start();

    public static ModelGateway.Commit change(ModelGateway.Policy policy) {
        return (active, minute) -> new ModelGateway.Saved(policy, new ModelGateway.Snapshot(policy,
                new ModelGateway.Metrics(0, 0, 0, 0, 0, active, minute)));
    }

    public static AutoCloseable bind(io.agentstudio.contracts.model.ModelGateway traffic, String endpoint)
            throws Exception {
        var secret = UUID.randomUUID().toString();
        var server = new GatewayServer(new Listener(0, 129, 32, 10, 134217728), secret, traffic,
                new ProviderTargets(Set.of(endpoint), Set.of()));
        var selection = select(server.port(), secret);
        return () -> {
            selection.close();
            server.close();
        };
    }

    static AutoCloseable select(int port, String key) {
        var previous = OVERRIDE.get();
        OVERRIDE.set(new GatewayEndpoint(port, key));
        return () -> {
            if (previous == null) OVERRIDE.remove();
            else OVERRIDE.set(previous);
        };
    }

    private static GatewayEndpoint start() {
        try {
            var secret = UUID.randomUUID().toString();
            var traffic = new GatewayTraffic(new GatewayTraffic.Store() {
                public GatewayTraffic.Policy load() { return new GatewayTraffic.Policy(0, 1000, 50, 600, 100); }
                public GatewayTraffic.Totals totals() { return new GatewayTraffic.Totals(0, 0, 0, 0, 0); }
                public void add(GatewayTraffic.Totals delta) {}
            }, Clock.systemUTC());
            var server = new GatewayServer(new Listener(0, 129, 32, 10, 134217728), secret, traffic, new ProviderTargets(Set.of(), Set.of(), true));
            Runtime.getRuntime().addShutdownHook(new Thread(server::close));
            return new GatewayEndpoint(server.port(), secret);
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    public GatewayEndpoint endpoint() {
        var selected = OVERRIDE.get();
        return selected == null ? LOCAL : selected;
    }
}
