package io.agentstudio.sandbox.worker;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionProbeTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void sharedCasesUseOnlyRequestFramesAndProveBothNativeTurns(@TempDir Path base)
            throws Exception {
        try (var resource = getClass().getResourceAsStream("/session-probe.json")) {
            for (JsonNode sample : mapper.readTree(resource)) {
                JsonNode input = sample.get("input");
                byte[] frame = mapper.writeValueAsBytes(input);
                if (!sample.path("valid").asBoolean() || input.has("proof")) {
                    assertThrows(IllegalArgumentException.class, () -> SessionProbe.parse(frame));
                    continue;
                }
                var request = SessionProbe.parse(frame);
                var result = SessionProbe.run(request, base);
                String nonce = input.get("nonce").asText();
                String turns = "first-" + nonce + "\nsecond-" + nonce;
                assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(turns.getBytes(StandardCharsets.UTF_8))), result.proof());
                assertEquals(input.path("slot").asText(), result.slot());
                assertEquals(input.path("runtime").asText(), result.runtime());
                assertEquals("session-probe/v1", result.version());
                assertEquals(2, result.turns());
            }
        }
        try (var files = Files.list(base)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void malformedOrMultipleRequestsNeverRun() {
        for (String bad : new String[] {"", "null", "[]", "{}", "{} {}",
                "{\"slot\":1,\"slot\":2}", "x".repeat(4097)}) {
            assertThrows(IllegalArgumentException.class,
                    () -> SessionProbe.parse(bad.getBytes(StandardCharsets.UTF_8)));
        }
    }
}
