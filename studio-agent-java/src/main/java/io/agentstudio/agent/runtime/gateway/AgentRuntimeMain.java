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
        RuntimeConfig config = RuntimeConfig.load(args, System.getenv());
        MultiRuntimeHttpServer server = createServer(config, System.getenv());
        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "studio-runtime-shutdown"));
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
        RuntimeAccess access = RuntimeAccess.load(config.host(), env);
        PinnedModelResolver modelResolver =
                new PinnedModelResolver(config.allowedEndpoints(), env::get);
        StudioMcpToolClient mcp = new StudioMcpToolClient(
                env.getOrDefault("STUDIO_TRUSTED_MCP_ORIGIN", "http://127.0.0.1:18105"));
        List<AgentRuntimeEngine> engines;
        String mode = SessionNode.mode(env);
        if ("required".equals(mode) || "execution".equals(mode)) {
            var node = new SessionNode(env, config.host());
            var accessProxy = new SessionPermissions(modelResolver, mcp, config.allowedEndpoints(), node);
            var pi = "execution".equals(mode) ? PiNativeWorker.configured(env) : null;
            engines = config.enabledRuntimes().stream()
                    .<AgentRuntimeEngine>map(kind -> new IsolatedRuntimeEngine(kind, node, accessProxy, pi, true))
                    .toList();
        } else if ("off".equals(mode)) {
            engines = List.of(
                        new AgentScopeProxyEngine(
                                config.agentScopeGatewayUrl(),
                                config.agentScopeDataplaneUrl(),
                                config.agentScopeGatewayToken(),
                                config.agentScopeInternalToken()),
                        new PiRuntimeEngine(modelResolver, new OpenAiCompatibleClient(), mcp,
                                List.of(), config.piSessionDirectory(),
                                config.enabledRuntimes().contains(RuntimeKind.PI) ? PiDatabase.open(env) : null),
                        new GoogleAdkRuntimeEngine(modelResolver, new OpenAiCompatibleClient()::complete, mcp));
        } else {
            throw new IllegalArgumentException("Invalid STUDIO_SESSION_SANDBOX_MODE");
        }
        RuntimeRegistry registry =
                new RuntimeRegistry(config.defaultRuntime(), config.enabledRuntimes(), engines,
                        "execution".equals(mode) ? GatewayPersistence.open(env) : null);
        try {
            return new MultiRuntimeHttpServer(config.host(), config.port(), registry, access);
        } catch (Exception failed) {
            registry.close();
            throw failed;
        }
    }
}
