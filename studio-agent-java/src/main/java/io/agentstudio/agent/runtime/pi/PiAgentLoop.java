package io.agentstudio.agent.runtime.pi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEventSink;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.agentstudio.agent.runtime.support.SkillCatalogSupport;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Minimalist, extensible Pi Agent Loop inspired by badlogic/pi-mono (pi-agent-core/agent-loop.ts)
 * and MarcelLeon/pi-mono-java:
 * User Message -> Model Stream -> Tool Calls (with hooks) -> Steering Check -> Next Turn.
 */
public final class PiAgentLoop {
    private static final ObjectMapper JSON = new ObjectMapper();

    @FunctionalInterface
    public interface ModelInvoker {
        OpenAiCompatibleClient.CompletionResult invoke(
                RuntimeModelConfig model,
                List<OpenAiCompatibleClient.ChatMessage> messages,
                List<OpenAiCompatibleClient.ToolDefinition> tools,
                AtomicBoolean cancelled,
                OpenAiCompatibleClient.StreamListener listener)
                throws Exception;
    }

    private final ModelInvoker modelInvoker;
    private final StudioMcpToolClient mcpClient;
    private final List<PiToolHook> hooks;

    public PiAgentLoop(
            ModelInvoker modelInvoker, StudioMcpToolClient mcpClient, List<PiToolHook> hooks) {
        this.modelInvoker = modelInvoker;
        this.mcpClient = mcpClient;
        this.hooks = hooks == null ? List.of() : List.copyOf(hooks);
    }

    public void executeTurn(
            RuntimeChatSession session,
            RuntimeAgentSpec spec,
            RuntimeModelConfig model,
            PiSessionTree tree,
            String runId,
            String userMessage,
            ConcurrentLinkedQueue<String> steeringQueue,
            AtomicBoolean cancelled,
            RuntimeEventSink sink) {
        String source = "pi:" + spec.id();
        ObjectNode started = JSON.createObjectNode();
        started.put("run_id", runId);
        started.put("engine", RuntimeKind.PI.engineId());
        started.put("runtime", RuntimeKind.PI.id());
        started.put("model", model.modelName());
        sink.emit(session.sessionId(), "session.run_started", runId, null, source, started);

        try {
            tree.append("user", userMessage, null, null, List.of());

            List<OpenAiCompatibleClient.ToolDefinition> toolDefs = new ArrayList<>();
            Map<String, StudioMcpToolClient.DiscoveredTool> mcpIndex = new LinkedHashMap<>();
            if (SkillCatalogSupport.hasSkills(spec)) {
                toolDefs.add(SkillCatalogSupport.toolDefinition(spec));
            }
            for (StudioMcpToolClient.DiscoveredTool discovered :
                    mcpClient.discoverTools(spec.mcpServers())) {
                toolDefs.add(
                        new OpenAiCompatibleClient.ToolDefinition(
                                discovered.name(),
                                discovered.description(),
                                discovered.inputSchema()));
                mcpIndex.put(discovered.name(), discovered);
            }

            int maxIters = Math.max(1, Math.min(spec.maxIters(), 32));
            String finalAnswer = "";
            for (int iter = 1; iter <= maxIters; iter++) {
                if (cancelled.get()) {
                    emitCancelled(session, runId, source, sink);
                    return;
                }
                // Pi steering pattern: drain mid-run steering hints before each model call.
                String steering;
                while ((steering = steeringQueue.poll()) != null) {
                    tree.append("user", steering, null, null, List.of());
                }

                List<OpenAiCompatibleClient.ChatMessage> messages = new ArrayList<>();
                if (spec.systemPrompt() != null && !spec.systemPrompt().isBlank()) {
                    messages.add(OpenAiCompatibleClient.ChatMessage.system(spec.systemPrompt()));
                }
                messages.addAll(tree.activeBranchMessages());

                String replyId = "pi_reply_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                OpenAiCompatibleClient.CompletionResult result =
                        modelInvoker.invoke(
                                model,
                                messages,
                                toolDefs,
                                cancelled,
                                new OpenAiCompatibleClient.StreamListener() {
                                    @Override
                                    public void onTextDelta(String delta) {
                                        ObjectNode p = JSON.createObjectNode();
                                        p.put("delta", delta);
                                        p.put("reply_id", replyId);
                                        p.put("runtime", RuntimeKind.PI.id());
                                        sink.emit(
                                                session.sessionId(),
                                                "agent.output.delta",
                                                runId,
                                                replyId,
                                                source,
                                                p);
                                    }

                                    @Override
                                    public void onReasoningDelta(String delta) {
                                        ObjectNode p = JSON.createObjectNode();
                                        p.put("delta", delta);
                                        p.put("reply_id", replyId);
                                        sink.emit(
                                                session.sessionId(),
                                                "agent.thinking",
                                                runId,
                                                replyId,
                                                source,
                                                p);
                                    }
                                });

                if (cancelled.get()) {
                    emitCancelled(session, runId, source, sink);
                    return;
                }

                tree.append("assistant", result.text(), null, null, result.toolCalls());

                if (result.toolCalls().isEmpty()) {
                    finalAnswer = result.text();
                    ObjectNode msgPayload = JSON.createObjectNode();
                    msgPayload.put("content", finalAnswer);
                    msgPayload.put("text", finalAnswer);
                    msgPayload.put("reply_id", replyId);
                    msgPayload.put("runtime", RuntimeKind.PI.id());
                    msgPayload.put("sessionLeafId", tree.leafId());
                    sink.emit(
                            session.sessionId(),
                            "agent.message",
                            runId,
                            replyId,
                            source,
                            msgPayload);
                    break;
                }

                for (OpenAiCompatibleClient.ToolCall call : result.toolCalls()) {
                    if (cancelled.get()) {
                        emitCancelled(session, runId, source, sink);
                        return;
                    }
                    JsonNode argsNode = parseArguments(call.argumentsJson());
                    ObjectNode callPayload = JSON.createObjectNode();
                    callPayload.put("tool_call_id", call.id());
                    callPayload.put("toolName", call.name());
                    callPayload.set("arguments", argsNode);
                    sink.emit(
                            session.sessionId(),
                            "tool.call",
                            runId,
                            replyId,
                            source,
                            callPayload);

                    String toolOutput;
                    boolean toolError = false;
                    PiToolHook.Decision decision = evaluateHooks(runId, call.name(), argsNode);
                    if (!decision.allowed()) {
                        toolError = true;
                        toolOutput = "Tool call denied: " + decision.reason();
                    } else {
                        try {
                            toolOutput = executeTool(spec, mcpIndex, call.name(), argsNode);
                        } catch (Exception ex) {
                            toolError = true;
                            toolOutput = "Tool call failed";
                        }
                    }
                    notifyAfterHooks(runId, call.name(), argsNode, toolOutput, toolError);

                    tree.append("tool", toolOutput, call.id(), call.name(), List.of());

                    ObjectNode resPayload = JSON.createObjectNode();
                    resPayload.put("tool_call_id", call.id());
                    resPayload.put("toolName", call.name());
                    resPayload.put("output", toolOutput);
                    resPayload.put("isError", toolError);
                    sink.emit(
                            session.sessionId(),
                            "tool.result",
                            runId,
                            replyId,
                            source,
                            resPayload);
                }
            }

            ObjectNode finished = JSON.createObjectNode();
            finished.put("run_id", runId);
            finished.put("status", "succeeded");
            finished.put("output", finalAnswer);
            finished.put("engine", RuntimeKind.PI.engineId());
            finished.put("runtime", RuntimeKind.PI.id());
            sink.emit(session.sessionId(), "session.run_finished", runId, null, source, finished);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            emitCancelled(session, runId, source, sink);
        } catch (Exception failure) {
            ObjectNode err = JSON.createObjectNode();
            err.put("run_id", runId);
            err.put("status", "failed");
            err.put("code", "PI_RUNTIME_EXECUTION_ERROR");
            err.put("message", "Pi runtime execution failed");
            err.put("engine", RuntimeKind.PI.engineId());
            sink.emit(session.sessionId(), "session.run_failed", runId, null, source, err);
        }
    }

    private String executeTool(
            RuntimeAgentSpec spec,
            Map<String, StudioMcpToolClient.DiscoveredTool> mcpIndex,
            String toolName,
            JsonNode args)
            throws Exception {
        if (SkillCatalogSupport.LOAD_SKILL_TOOL_NAME.equals(toolName)
                && SkillCatalogSupport.hasSkills(spec)) {
            return SkillCatalogSupport.loadSkill(spec, args);
        }
        StudioMcpToolClient.DiscoveredTool mcpTool = mcpIndex.get(toolName);
        if (mcpTool != null) {
            return mcpClient.callTool(mcpTool.server(), toolName, args);
        }
        throw new SecurityException("Tool not authorized in Pi runtime: " + toolName);
    }

    private PiToolHook.Decision evaluateHooks(String runId, String toolName, JsonNode args) {
        for (PiToolHook hook : hooks) {
            PiToolHook.Decision decision = hook.beforeToolCall(runId, toolName, args);
            if (decision != null && !decision.allowed()) {
                return decision;
            }
        }
        return PiToolHook.Decision.allow();
    }

    private void notifyAfterHooks(
            String runId, String toolName, JsonNode args, String output, boolean error) {
        for (PiToolHook hook : hooks) {
            hook.afterToolCall(runId, toolName, args, output, error);
        }
    }

    private static JsonNode parseArguments(String raw) {
        if (raw == null || raw.isBlank()) {
            return JSON.createObjectNode();
        }
        try {
            return JSON.readTree(raw);
        } catch (Exception ignored) {
            return JSON.createObjectNode().put("raw", raw);
        }
    }

    private static void emitCancelled(
            RuntimeChatSession session, String runId, String source, RuntimeEventSink sink) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("run_id", runId);
        payload.put("status", "cancelled");
        payload.put("engine", RuntimeKind.PI.engineId());
        sink.emit(session.sessionId(), "session.run_cancelled", runId, null, source, payload);
    }
}
