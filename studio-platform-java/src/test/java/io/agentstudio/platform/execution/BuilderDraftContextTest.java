package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.contracts.GatewayTurnProtocol;
import org.junit.jupiter.api.Test;

class BuilderDraftContextTest {
    @Test
    void onlyTheCommittedConversationAndCurrentDraftReachTheNextPrivateTurn() {
        var session = JSON.createObjectNode().put("lastRequestKey", "hidden");
        session.putObject("pending").put("name", "hidden");
        var draft = session.putObject("draft").put("runtime","agentscope").put("name","手动改名")
                .putNull("deploymentId").put("systemPrompt","职责");
        draft.putArray("skillVersionIds");
        draft.putArray("mcpConnectionIds");
        draft.putArray("memoryResourceIds").add("hidden");
        draft.putObject("execution").putObject("modelRoles").put("decisionDeploymentId","hidden");
        var turns = session.putArray("turns");
        for (int i=0; i<9; i++) turns.addObject().put("input", "问题"+i).put("reply", "答复"+i)
                .put("runtimeSessionId", "hidden").putArray("files").add("hidden");

        var progress = JSON.createArrayNode();
        var records = BuilderRunRecords.forAgent(progress::add);
        records.resumeDraft(session);
        draft.put("name", "下一轮改名");
        var command = JSON.createObjectNode().put("op","submit").put("chatId","chat");
        var turn = command.putObject("turn").put("message","在名字后加旗舰版");
        records.attachDraft(turn, "agent");
        assertTrue(GatewayTurnProtocol.validCommand(command));
        assertEquals("在名字后加旗舰版", turn.get("message").textValue());
        assertEquals("手动改名", turn.at("/builderContext/draft/name").textValue());
        var history = turn.at("/builderContext/history");
        assertEquals(6, history.size());
        assertEquals("问题3", history.at("/0/input").textValue());
        assertEquals("答复8", history.at("/5/reply").textValue());
        assertFalse(turn.toString().contains("hidden"));
        assertTrue(progress.isEmpty());
        var another = JSON.createObjectNode();
        records.attachDraft(another, "other");
        assertTrue(another.isEmpty());
        assertThrows(IllegalStateException.class, () -> BuilderRunRecords.forSkill(null).resumeDraft(session));
    }
}
