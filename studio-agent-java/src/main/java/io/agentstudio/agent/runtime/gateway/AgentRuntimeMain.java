package io.agentstudio.agent.runtime.gateway;

import io.agentstudio.agent.runtime.adk.GoogleAdkRuntimeEngine;
import io.agentstudio.agent.runtime.agentscope.AgentScopeProxyEngine;
import io.agentstudio.agent.runtime.pi.PiRuntimeEngine;
import io.agentstudio.agent.runtime.pi.PiDatabase;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.spi.AgentRuntimeEngine;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Standalone entrypoint for the studio-agent-java Multi-Runtime Gateway.
 * Supports starting with AgentScope, Pi, or Google ADK as default while keeping all enabled
 * runtimes coexisting simultaneously.
 */
public final class AgentRuntimeMain {
    private AgentRuntimeMain() {}

    public static void main(String[] args) throws Exception {
        var settings = GatewayConfiguration.load(System.getenv());
        RuntimeConfig config = RuntimeConfig.from(args, settings);
        MultiRuntimeHttpServer server = createServer(config, settings, ProcessBuilder::start);
        try {
            server.start();
            Runtime.getRuntime().addShutdownHook(new Thread(server::close, "studio-runtime-shutdown"));
        } catch (RuntimeException | Error failure) {
            closeAfterFailure(server, failure);
            throw failure;
        }
        System.out.println(
                "studio-agent-java multi-runtime gateway listening on "
                        + config.host()
                        + ":"
                        + server.port()
                        + " defaultRuntime="
                        + config.defaultRuntime().id()
                        + " enabledRuntimes="
                        + config.enabledRuntimes().stream().map(r -> r.id()).toList());
    }

    public static MultiRuntimeHttpServer createServer(
            RuntimeConfig config, Map<String, String> env) throws Exception {
        return createServer(config, env, ProcessBuilder::start);
    }

    static MultiRuntimeHttpServer createServer(
            RuntimeConfig config, Map<String, String> env, PiNativeWorker.Launcher launcher) throws Exception {
        return createServer(config, GatewayConfiguration.load(env), launcher);
    }

    private static MultiRuntimeHttpServer createServer(
            RuntimeConfig config, GatewayConfiguration settings, PiNativeWorker.Launcher launcher) throws Exception {
        Map<String, String> env = settings.environment;
        RuntimeAccess access = RuntimeAccess.load(config.host(), env);
        PinnedModelResolver modelResolver =
                new PinnedModelResolver(config.allowedEndpoints(), env::get);
        StudioMcpToolClient mcp = new StudioMcpToolClient(env.get("STUDIO_TRUSTED_MCP_ORIGIN"));
        var engines = new ArrayList<AgentRuntimeEngine>();
        String mode = SessionNode.mode(env);
        // Engines can own a live worker before storage, the registry or the HTTP socket is ready.
        // Keep ownership here until each enclosing resource has been constructed successfully.
        var pending = new ArrayDeque<AutoCloseable>();
        try {
            boolean piEnabled = config.enabledRuntimes().contains(RuntimeKind.PI);
            if ("required".equals(mode) || "execution".equals(mode)) {
                var node = new SessionNode(env, config.host());
                var accessProxy = new SessionPermissions(modelResolver, mcp, config.allowedEndpoints(), node);
                var pi = piEnabled && "execution".equals(mode) ? PiNativeWorker.configured(env, launcher) : null;
                if (pi != null) pending.push(pi);
                for (var kind : config.enabledRuntimes()) {
                    var engine = new IsolatedRuntimeEngine(kind, node, accessProxy, pi, true);
                    pending.push(engine);
                    if (kind == RuntimeKind.PI && pi != null) pending.remove(pi);
                    engines.add(engine);
                }
            } else if ("off".equals(mode)) {
                var agentScope = new AgentScopeProxyEngine(config.agentScopeGatewayUrl(),
                        config.agentScopeDataplaneUrl(), config.agentScopeGatewayToken(), config.agentScopeInternalToken());
                pending.push(agentScope);
                engines.add(agentScope);
                var database = piEnabled ? PiDatabase.open(env) : null;
                if (database != null) pending.push(database);
                var pi = new PiRuntimeEngine(modelResolver, new OpenAiCompatibleClient(), mcp,
                        List.of(), config.piSessionDirectory(), database);
                pending.push(pi);
                if (database != null) pending.remove(database);
                engines.add(pi);
                var adk = new GoogleAdkRuntimeEngine(modelResolver, new OpenAiCompatibleClient()::complete, mcp);
                pending.push(adk);
                engines.add(adk);
            } else {
                throw new IllegalArgumentException("Invalid STUDIO_SESSION_SANDBOX_MODE");
            }
            var storage = "execution".equals(mode) ? GatewayPersistence.open(settings) : null;
            if (storage != null) pending.push(storage);
            var registry = new RuntimeRegistry(config.defaultRuntime(), config.enabledRuntimes(), engines, storage);
            pending.clear();
            pending.push(registry);
            return new MultiRuntimeHttpServer(config.host(), config.port(), registry, access,
                    new GatewayPolicy(config.allowedEndpoints()));
        } catch (Exception | Error failed) {
            for (var resource : pending) closeAfterFailure(resource, failed);
            throw failed;
        }
    }

    private static void closeAfterFailure(AutoCloseable resource, Throwable failure) {
        try { resource.close(); }
        catch (Exception | Error cleanup) { failure.addSuppressed(cleanup); }
    }
}
