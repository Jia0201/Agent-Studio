package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.agent.runtime.gateway.IsolatedRuntimeState.Session;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.sandbox.worker.SessionConversation;
import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class TeamBoundaryTest extends GatewayResumeFixture {
    @Test
    void nativeStateIsOpaqueAndCannotRestoreUnregisteredMembers() throws Exception {
        var cp = new TeamCheckpoint();
        var allowed = Set.of("worker");
        byte[] root = {1, 2, 3, 4, 5};
        assertSame(root, cp.restore(root, allowed));
        cp.shared().putObject("progress").put("stage", "review");
        cp.save("worker", new byte[]{9, 8, 7});
        var encoded = cp.encode(root.clone());
        cp.clear();
        var resumed = new TeamCheckpoint();
        assertArrayEquals(root, resumed.restore(encoded.clone(), allowed));
        assertArrayEquals(new byte[]{9, 8, 7}, resumed.history("worker"));
        assertEquals("review", resumed.shared().at("/progress/stage").asText());
        assertThrows(IOException.class, () -> new TeamCheckpoint().restore(encoded.clone(), Set.of("other")));
        assertThrows(IOException.class, () -> new TeamCheckpoint().restore(
                Arrays.copyOf(encoded, encoded.length - 1), allowed));
        assertThrows(SessionConversation.ContextLimitException.class,
                () -> resumed.encode(new byte[4 << 20]));
    }

    @Test
    void rejectInventedMemberCyclesUnboundedStateAndForgedSenders() throws Exception {
        var spec = team("http://127.0.0.1:18099", true);
        var roster = TeamBinding.from(spec);
        var peers = new TeamBinding("lead", Map.of("worker", roster.members().get("worker"),
                "other", roster.members().get("worker")), "react", 10000, 2, true);
        var chat = new RuntimeChatSession("chat", "session", "runtime", spec.id(), "tenant", "space", "test",
                RuntimeKind.AGENTSCOPE, Instant.now(), RuntimeKind.AGENTSCOPE.engineId());
        var team = new TeamConversation(new Session(OWNER, spec, chat, peers));
        assertThrows(SecurityException.class, () -> team.enter("unknown"));
        team.enter("worker");
        var msg = JSON.createObjectNode().put("to_member", "other").put("content", "verify");
        assertThrows(SecurityException.class, () -> team.message("worker", msg.deepCopy().put("from", "lead"), Long.MAX_VALUE, 5000));
        assertThrows(SecurityException.class, () -> team.message("worker", msg.deepCopy().put("to_member", "worker"), Long.MAX_VALUE, 5000));
        assertThrows(SecurityException.class, () -> team.message("worker", msg.deepCopy().put("to_member", "outsider"), Long.MAX_VALUE, 5000));
        assertThrows(SecurityException.class, () -> team.enter("worker"));
        team.enter("other");
        assertThrows(SecurityException.class, () -> team.message("other", msg.deepCopy().put("to_member", "worker"), Long.MAX_VALUE, 5000));
        team.leave("other");
        assertThrows(SecurityException.class, () -> team.enter("other"));
        var args = JSON.createObjectNode().put("key", "progress");
        args.putObject("value").put("raw", "x".repeat(8193));
        assertThrows(SecurityException.class, () -> team.state("worker", "team_state_put", args));
        assertEquals("null", team.state(null, "team_state_get", JSON.createObjectNode().put("key", "progress")));
        args.putObject("value").put("approved", true);
        assertThrows(SecurityException.class, () -> team.state("other", "team_state_put", args));
        assertTrue(team.state("worker", "team_state_put", args).contains("worker"));
        assertEquals("[\"progress\"]", team.state(null, "team_state_get", JSON.createObjectNode().put("key", "*")));
    }
}
