package io.agentstudio.agent.runtime.gateway;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.agent.runtime.adk.GoogleAdkRuntimeEngine;
import io.agentstudio.agent.runtime.agentscope.AgentScopeProxyEngine;
import io.agentstudio.agent.runtime.pi.PiRuntimeEngine;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

class RuntimeRegistryTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void advertisesCurrentAgentScopeAndRecognizesThePreviousEngineId() {
        assertEquals("2.0.5", RuntimeKind.AGENTSCOPE.version());
        assertEquals("agentscope-service-java-2.0.5", RuntimeKind.AGENTSCOPE.engineId());
        assertEquals(RuntimeKind.AGENTSCOPE, RuntimeKind.parse(RuntimeKind.AGENTSCOPE.engineId()));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> RuntimeKind.parse("agentscope-service-java-2.0.4"));
    }

    @Test
    void workspaceSnapshotsAreImmutableAndScopedToTenantAndNamespace() throws Exception {
        try (RuntimeRegistry registry = new RuntimeRegistry(RuntimeKind.AGENTSCOPE, Set.of(RuntimeKind.AGENTSCOPE),
                List.of(new AgentScopeProxyEngine(null, null, "", "")))) {
            String workspace = registry.createWorkspace("tenant", "ns");
            registry.putWorkspaceFile("tenant", "ns", workspace, "SKILL.md", "first");
            var first = registry.publishWorkspace("tenant", "ns", workspace);
            registry.putWorkspaceFile("tenant", "ns", workspace, "SKILL.md", "second");
            var second = registry.publishWorkspace("tenant", "ns", workspace);
            assertEquals("first", registry.workspaceFiles("tenant", "ns", workspace, first).get("SKILL.md"));
            assertEquals("second", registry.workspaceFiles("tenant", "ns", workspace, second).get("SKILL.md"));
            assertThrows(IllegalArgumentException.class,
                    () -> registry.workspaceFiles("other", "ns", workspace, first));
            assertThrows(IllegalArgumentException.class,
                    () -> registry.putWorkspaceFile("tenant", "other", workspace, "SKILL.md", "denied"));
            assertThrows(IllegalArgumentException.class,
                    () -> registry.publishWorkspace("tenant", "other", workspace));
            first.put("digest", second.path("digest").asText());
            assertThrows(IllegalArgumentException.class,
                    () -> registry.workspaceFiles("tenant", "ns", workspace, first));
        }
    }

    @Test
    void parsesStartupRuntimeSelectionFromEnvAndCliArgs() {
        RuntimeConfig fromEnv =
                RuntimeConfig.load(
                        new String[0],
                        Map.of(
                                "STUDIO_AGENT_RUNTIME",
                                "pi",
                                "STUDIO_AGENT_ENABLED_RUNTIMES",
                                "agentscope,pi,google-adk",
                                "STUDIO_AGENT_RUNTIME_PORT",
                                "19108"));
        assertEquals(RuntimeKind.PI, fromEnv.defaultRuntime());
        assertEquals(19108, fromEnv.port());
        assertEquals(
                Set.of(RuntimeKind.AGENTSCOPE, RuntimeKind.PI, RuntimeKind.GOOGLE_ADK),
                fromEnv.enabledRuntimes());

        RuntimeConfig cliOverride =
                RuntimeConfig.load(
                        new String[] {"--runtime=google-adk", "--enabled-runtimes=google-adk"},
                        Map.of("STUDIO_AGENT_RUNTIME", "agentscope"));
        assertEquals(RuntimeKind.GOOGLE_ADK, cliOverride.defaultRuntime());
        assertEquals(Set.of(RuntimeKind.GOOGLE_ADK), cliOverride.enabledRuntimes());
    }

    @Test
    void coexistingRuntimesAllowSwitchingAndKeepExistingSessionsPinned(@TempDir Path tempDir)
            throws Exception {
        PinnedModelResolver resolver = new PinnedModelResolver(Set.of(), k -> null);
        try (RuntimeRegistry registry =
                new RuntimeRegistry(
                        RuntimeKind.AGENTSCOPE,
                        Set.of(RuntimeKind.AGENTSCOPE, RuntimeKind.PI, RuntimeKind.GOOGLE_ADK),
                        List.of(
                                new AgentScopeProxyEngine(null, null, "", ""),
                                new PiRuntimeEngine(resolver, tempDir),
                                new GoogleAdkRuntimeEngine(resolver)))) {
            var initial = registry.runtimesPayload();
            assertEquals("agentscope", initial.path("activeRuntime").asText());
            assertEquals(3, initial.path("runtimes").size());

            RuntimeAgentSpec spec =
                    new RuntimeAgentSpec(
                            "agent-coexist-1",
                            "default",
                            "ns-1",
                            "key-coexist-1",
                            "Coexist Agent",
                            "studio:0000000000000000000000000000000000000000000000000000000000000000",
                            "Be helpful",
                            4,
                            "",
                            List.of(),
                            List.of(),
                            Map.of(),
                            JSON.createObjectNode());
            registry.registerAgent("default", "ns-1", spec, null);

            // Switch default to Pi and create Session 1 -> pinned to Pi
            registry.selectActiveRuntime(RuntimeKind.PI);
            RuntimeChatSession piSession =
                    registry.createChat("default", "ns-1", spec.id(), "Pi Chat", null);
            assertEquals(RuntimeKind.PI, piSession.runtimeKind());

            // Switch default to Google ADK and create Session 2 -> pinned to Google ADK
            registry.selectActiveRuntime(RuntimeKind.GOOGLE_ADK);
            RuntimeChatSession adkSession =
                    registry.createChat("default", "ns-1", spec.id(), "ADK Chat", null);
            assertEquals(RuntimeKind.GOOGLE_ADK, adkSession.runtimeKind());

            // Existing Session 1 stays permanently pinned to Pi (never silently switched!)
            assertEquals(
                    RuntimeKind.PI,
                    registry.sessionBySessionId(piSession.sessionId()).runtimeKind());
            assertEquals(
                    RuntimeKind.GOOGLE_ADK,
                    registry.sessionBySessionId(adkSession.sessionId()).runtimeKind());

            // Per-agent binding overrides active default for new sessions
            registry.bindAgentRuntime(spec.id(), RuntimeKind.PI);
            RuntimeChatSession boundSession =
                    registry.createChat("default", "ns-1", spec.id(), "Bound Chat", null);
            assertEquals(RuntimeKind.PI, boundSession.runtimeKind());
        }
    }

    @Test
    void rejectsSwitchingToRuntimeDisabledAtStartup(@TempDir Path tempDir) {
        PinnedModelResolver resolver = new PinnedModelResolver(Set.of(), k -> null);
        try (RuntimeRegistry registry =
                new RuntimeRegistry(
                        RuntimeKind.PI,
                        Set.of(RuntimeKind.PI),
                        List.of(
                                new AgentScopeProxyEngine(null, null, "", ""),
                                new PiRuntimeEngine(resolver, tempDir),
                                new GoogleAdkRuntimeEngine(resolver)))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> registry.selectActiveRuntime(RuntimeKind.GOOGLE_ADK));
        }
    }
}
