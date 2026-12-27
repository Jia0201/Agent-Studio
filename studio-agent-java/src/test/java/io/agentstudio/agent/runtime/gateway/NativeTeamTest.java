package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.NativeTeam;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class NativeTeamTest extends GatewayResumeFixture {
    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void planAndDelegateOnTheMainModelOnly(RuntimeKind kind) throws Exception {
        requireNativeWorker(kind);
        org.junit.jupiter.api.Assumptions.assumeTrue(mysqlFile == null && redisFile == null);
        var stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/v1/chat/completions", x -> {
            try (x) {
                var input = JSON.readTree(x.getRequestBody());
                requests.add(input);
                int i = requests.size();
                var body = JSON.createObjectNode();
                var choice = body.putArray("choices").addObject();
                var reply = choice.putObject("message").put("role", "assistant");
                boolean planTool = kind != RuntimeKind.GOOGLE_ADK;
                int stage = planTool ? i : i + 1;
                if (stage <= 2) {
                    String name = stage == 1 ? kind == RuntimeKind.PI ? "update_plan" : "todo_write"
                            : switch (kind) {
                                case AGENTSCOPE -> "agent_spawn";
                                case PI -> "subagent";
                                case GOOGLE_ADK -> "member_0";
                            };
                    var args = JSON.createObjectNode();
                    if (stage == 1) args.putArray("todos").addObject().put("content", "verify").put("status", "in_progress");
                    else if (kind == RuntimeKind.GOOGLE_ADK) args.put("request", "verify");
                    else args.put("agent_id", "worker").put("task", "verify");
                    choice.put("finish_reason", "tool_calls");
                    reply.putArray("tool_calls").addObject().put("id", "call-" + i).put("type", "function")
                            .putObject("function").put("name", name).put("arguments", args.toString());
                } else {
                    choice.put("finish_reason", "stop");
                    reply.put("content", stage == 3 ? "child-result" : "verified");
                }
                byte[] data = JSON.writeValueAsBytes(body);
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.sendResponseHeaders(200, data.length);
                x.getResponseBody().write(data);
            }
        });
        stub.start();
        String origin = "http://" + HOST + ":" + stub.getAddress().getPort();
        try (var db = openLocalDatabase(); var registry = registry(kind, origin)) {
            var spec = team(origin, true);
            registry.registerAgent("tenant", "space", spec, kind.id(), OWNER);
            var chat = registry.createChat("tenant", "space", spec.id(), "A", kind.id(), OWNER);
            turn(registry, chat, "private-main", "verified");
            var actual = requests.stream().map(r -> r.path("model").asText()).toList();
            assertEquals(kind == RuntimeKind.GOOGLE_ADK ? List.of("lead-model", "worker-model", "lead-model")
                    : List.of("lead-model","lead-model","worker-model","lead-model"), actual);
            assertTrue(requests.get(0).path("messages").toString().contains("Plan the work"));
            assertTrue(requests.get(0).path("tools").toString().contains("verify documents"));
            assertFalse(requests.get(0).toString().contains("Worker instructions"));
            assertTrue(requests.get(actual.size()-1).path("messages").toString().contains("child-result"));
            if (kind != RuntimeKind.GOOGLE_ADK) {
                var plan = requests.get(1).path("messages").toString();
                assertTrue(plan.contains("verify"));
                assertFalse(plan.contains("Error:") || plan.contains("error occurred"));
            }
        } finally {
            stub.stop(0);
            Arrays.fill(key, (byte) 0);
        }
    }

    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void sameMemberKeyStaysLocalToItsRegisteredVersion(RuntimeKind kind) throws Exception {
        String origin = "http://127.0.0.1:18099";
        var first = team(origin, true);
        var raw = first.rawDefinition().deepCopy();
        var files = (com.fasterxml.jackson.databind.node.ObjectNode) raw.get("definitionFiles");
        String file = "studio/fixed-team.json";
        var team = JSON.readTree(files.get(file).asText());
        var worker = (com.fasterxml.jackson.databind.node.ObjectNode) team.at("/members/1/definition");
        worker.put("role", "review orders").put("model", pin(origin, "other-worker"));
        files.put(file, team.toString());
        var other = MultiRuntimeHttpServer.pinnedSpec("tenant", "space", "other", "other", "Other",
                raw, new java.util.LinkedHashMap<>());
        var left = TeamBinding.from(first).members();
        var right = TeamBinding.from(other).members();
        assertNotEquals(left.get("worker").modelId(), right.get("worker").modelId());
        var firstTool = NativeTeam.of(kind, left, false, 4).tools().get(0);
        var secondTool = NativeTeam.of(kind, right, false, 4).tools().get(0);
        assertTrue(firstTool.description().contains("verify documents"));
        assertFalse(firstTool.description().contains("review orders"));
        assertTrue(secondTool.description().contains("review orders"));
        assertFalse(secondTool.description().contains("verify documents"));
    }

    @ParameterizedTest @EnumSource(RuntimeKind.class)
    void cannotInventMembersOrGrantBackgroundExecution(RuntimeKind kind) throws Exception {
        var group = TeamBinding.from(team("http://127.0.0.1:18099"));
        var roster = NativeTeam.of(kind, group.members(), true, 1);
        var tool = roster.tools().get(0).name();
        var args = JSON.createObjectNode();
        if (kind == RuntimeKind.GOOGLE_ADK) args.put("request", "verify");
        else args.put("agent_id", "worker").put("task", "verify");
        assertEquals("worker", roster.target(tool, args).key());
        assertThrows(SecurityException.class, () -> roster.target(tool, args.deepCopy().put("timeout_seconds", 0)));
        assertThrows(SecurityException.class, () -> roster.target("member_9", args));
        assertThrows(SecurityException.class, () -> roster.target(tool, args.deepCopy().put("agent_id","forbidden")));
        assertThrows(SecurityException.class, () -> NativeTeam.NONE.target(tool, args));
        if (kind != RuntimeKind.GOOGLE_ADK) {
            var tooMany = JSON.readTree("{\"todos\":[{\"content\":\"a\",\"status\":\"pending\"},{\"content\":\"b\",\"status\":\"pending\"}]}");
            assertThrows(SecurityException.class, () -> roster.target(roster.tools().get(1).name(), tooMany));
        }
    }
}
