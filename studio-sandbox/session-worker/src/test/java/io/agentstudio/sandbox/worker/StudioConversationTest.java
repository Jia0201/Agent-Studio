package io.agentstudio.sandbox.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agentstudio.agent.runtime.spi.RuntimeKind;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

class StudioConversationTest {
    @Test
    void piRetainsOnlyItsOwnUserTurns(@TempDir Path workspace) throws Exception {
        checkHistory(RuntimeKind.PI, workspace);
    }

    @Test
    void adkRetainsOnlyItsOwnUserTurns(@TempDir Path workspace) throws Exception {
        checkHistory(RuntimeKind.GOOGLE_ADK, workspace);
    }

    private static void checkHistory(RuntimeKind kind, Path workspace) throws Exception {
        Function<List<String>, String> model = users -> "reply:" + String.join("|", users);
        try (var a = new StudioConversation(kind, workspace, "one", model);
                var b = new StudioConversation(kind, workspace, "two", model)) {
            assertEquals("reply:甲", a.turn("甲"));
            assertEquals("reply:乙", b.turn("乙"));
            assertEquals("reply:甲|next", a.turn("next"));
            assertEquals("reply:乙|next", b.turn("next"));
        }
        try (var files = Files.list(workspace)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void rejectsOtherRuntimes(@TempDir Path workspace) {
        assertThrows(IllegalArgumentException.class, () ->
                new StudioConversation(RuntimeKind.AGENTSCOPE, workspace, "slot", users -> "unused"));
    }
}
