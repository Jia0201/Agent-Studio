package io.agentstudio.sandbox.worker;

import static io.agentstudio.sandbox.worker.SessionConversation.MAX_BYTES;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** Bounded stdio transport used exclusively by the offline session container. */
public final class SessionWorker {
    static final ObjectMapper JSON = SessionConversation.JSON;
    private final InputStream in;
    private final OutputStream out;

    SessionWorker(InputStream in, OutputStream out) {
        this.in = new BufferedInputStream(in);
        this.out = out;
    }

    public static void main(String[] args) {
        try {
            require(args.length == 0);
            new SessionWorker(System.in, System.out).run(Path.of(System.getProperty("java.io.tmpdir")));
        } catch (Exception rejected) {
            System.err.println("SESSION_WORKER_FAILED");
            System.exit(1);
        }
    }

    void run(Path root) throws Exception {
        String id = null;
        try (var session = new SessionConversation(root)) {
            for (JsonNode request; (request = read()) != null; ) {
                String turn = request.path("id").textValue();
                if (turn != null && turn.matches("[a-f0-9]{32}")) id = turn;
                write(session.turn(request, frame -> {
                    write(frame);
                    JsonNode response = read();
                    require(response instanceof ObjectNode);
                    return (ObjectNode) response;
                }));
                id = null;
            }
        } catch (Exception invalid) {
            if (id != null) write(JSON.createObjectNode().put("op", "failed").put("id", id));
            throw new IllegalStateException("Session rejected");
        }
    }

    private JsonNode read() throws IOException {
        var line = new ByteArrayOutputStream();
        for (int b; (b = in.read()) != '\n'; ) {
            if (b == -1 && line.size() == 0) return null;
            require(b != -1 && line.size() < MAX_BYTES);
            line.write(b);
        }
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(line.toByteArray())).toString();
        JsonNode value = JSON.readTree(text);
        require(value != null && value.isObject());
        return value;
    }

    private void write(ObjectNode frame) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(frame);
        require(bytes.length <= MAX_BYTES);
        out.write(bytes);
        out.write('\n');
        out.flush();
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalArgumentException();
    }
}
