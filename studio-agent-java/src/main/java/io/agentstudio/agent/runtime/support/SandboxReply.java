package io.agentstudio.agent.runtime.support;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Platform receipts are scoped to the authenticated request that returned them. */
public final class SandboxReply {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final int STDOUT_BYTES = 1 << 20;
    // One control byte may become a six-byte JSON escape. Allow bounded attachment metadata too.
    public static final int SKILL_RESPONSE_BYTES = 6 * STDOUT_BYTES + 65536;

    private SandboxReply() {}

    public static final String BUSY_MESSAGE = "Sandbox busy. The tool did not start. Ask the user to try again later.";

    public static final class Busy extends IOException {
        public Busy() { super("SANDBOX_AT_CAPACITY"); }
    }

    public static void checkBusy(InputStream stream, boolean customTool) throws IOException {
        byte[] raw = stream.readNBytes(1025);
        if (raw.length > 1024) throw new IOException("Invalid capacity response");
        JsonNode result;
        try {
            result = JSON.readTree(raw);
        } catch (IOException malformed) {
            throw new IOException("Invalid capacity response");
        }
        String expected = customTool ? "TOOL_SANDBOX_BUSY" : "SKILL_EXECUTION_BUSY";
        if (result != null && result.isObject() && result.size() == 1
                && expected.equals(result.path("error").textValue())) throw new Busy();
        throw new IOException("Unconfirmed tool result");
    }

    // Leave room for the conversation, tool definitions and artifact metadata in the 1 MiB worker frame.
    // Keep the platform receipt intact and make any shortening explicit to the agent.
    public static JsonNode forModel(JsonNode result) throws IOException {
        String output = result.path("output").textValue();
        if (output == null || JSON.writeValueAsBytes(output).length <= STDOUT_BYTES / 2) return result;
        int end = 65536;
        if (Character.isHighSurrogate(output.charAt(end - 1))) end--;
        ObjectNode view = result.deepCopy();
        return view.put("output", output.substring(0, end)
                + "\n[Output truncated for model context. Use an exported file for large results.]");
    }

    public static void validateSkill(JsonNode result) throws IOException {
        String output = result.path("output").textValue();
        if (output == null || output.getBytes(StandardCharsets.UTF_8).length > STDOUT_BYTES)
            throw new IOException("Invalid skill output");
    }
}
