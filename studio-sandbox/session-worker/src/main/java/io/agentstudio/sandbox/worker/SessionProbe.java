package io.agentstudio.sandbox.worker;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** One process, one synthetic session, two turns. No gateway, secret or user prompt. */
public final class SessionProbe {
    private static final String VERSION = "session-probe/v1";
    private static final int MAX_FRAME = 4096;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private SessionProbe() {}

    record Request(RuntimeKind kind, String slot, String nonce) {}

    record Response(String version, String runtime, String slot, int turns, String proof) {}

    public static void main(String[] args) {
        try {
            if (args.length != 0) throw new IllegalArgumentException();
            Request request = parse(System.in.readNBytes(MAX_FRAME + 1));
            Response result = run(request, Path.of(System.getProperty("java.io.tmpdir")));
            System.out.println(JSON.writeValueAsString(result));
        } catch (Exception failure) {
            // Do not echo input, stack traces, model messages or environment values.
            System.err.println("SESSION_PROBE_FAILED");
            System.exit(1);
        }
    }

    static Request parse(byte[] bytes) {
        if (bytes.length > MAX_FRAME) throw new IllegalArgumentException();
        JsonNode frame;
        try {
            frame = JSON.readTree(bytes);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Malformed probe frame");
        }
        if (!frame.isObject() || frame.size() != 4
                || !VERSION.equals(frame.path("version").textValue())
                || !Set.of("agentscope", "pi", "google-adk").contains(frame.path("runtime").asText())
                || !frame.path("slot").isTextual() || !frame.path("slot").asText().matches("[a-f0-9]{64}")
                || !frame.path("nonce").isTextual() || !frame.path("nonce").asText().matches("[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid probe frame");
        }
        return new Request(RuntimeKind.parse(frame.get("runtime").textValue()),
                frame.get("slot").textValue(), frame.get("nonce").textValue());
    }

    static Response run(Request request, Path root) throws Exception {
        Path workspace = Files.createTempDirectory(root, "session-");
        try (Conversation engine = switch (request.kind()) {
            case AGENTSCOPE -> new HarnessConversation(workspace, request.slot(), SessionProbe::digest);
            case PI, GOOGLE_ADK -> new StudioConversation(
                    request.kind(), workspace, request.slot(), SessionProbe::digest);
        }) {
            String first = "first-" + request.nonce();
            String second = "second-" + request.nonce();
            if (!digest(List.of(first)).equals(engine.turn(first))) {
                throw new IllegalStateException("Unexpected initial session history");
            }
            String proof = engine.turn(second);
            if (!digest(List.of(first, second)).equals(proof)) {
                throw new IllegalStateException("Unexpected continued session history");
            }
            return new Response(VERSION, request.kind().id(), request.slot(), 2, proof);
        } finally {
            try (var paths = Files.walk(workspace)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static String digest(List<String> userTurns) {
        try {
            byte[] bytes = String.join("\n", userTurns).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
