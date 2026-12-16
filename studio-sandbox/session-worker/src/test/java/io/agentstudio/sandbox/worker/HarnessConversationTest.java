package io.agentstudio.sandbox.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HarnessConversationTest {
    @Test
    void harnessKeepsUserTurnsSeparateAcrossTwoInterleavedSessions(@TempDir Path root)
            throws Exception {
        Function<List<String>, String> model = turns -> "reply:" + String.join("/", turns);
        try (var first = new HarnessConversation(Files.createDirectory(root.resolve("a")), "a", model);
                var second = new HarnessConversation(Files.createDirectory(root.resolve("b")), "b", model)) {
            assertEquals("reply:first", first.turn("first"));
            assertEquals("reply:second", second.turn("second"));
            assertEquals("reply:first/next", first.turn("next"));
            assertEquals("reply:second/next", second.turn("next"));
        }
    }
}
