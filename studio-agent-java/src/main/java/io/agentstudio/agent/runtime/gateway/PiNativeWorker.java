package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Transport only. Pi owns its agent loop, session tree, and compaction entries. */
final class PiNativeWorker {
    private static final int MAX_FRAME = 6 << 20;
    private static final int MAX_STATE = 4 << 20;
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, task -> {
        var thread = new Thread(task,"studio-pi-watchdog");
        thread.setDaemon(true);
        return thread;
    });
    static { TIMER.setRemoveOnCancelPolicy(true); }

    private final Path node, directory;

    static PiNativeWorker configured(Map<String,String> env) {
        String node = env.get("STUDIO_PI_NODE"), root = env.get("STUDIO_PI_SDK_DIR");
        if (node == null && root == null) return null;
        try {
            var executable = Path.of(node);
            var directory = Path.of(root);
            if (!executable.isAbsolute() || !directory.isAbsolute() || !Files.isExecutable(executable)
                    || !Files.isRegularFile(directory.resolve("worker.mjs"))) throw new IOException();
            var installed = directory.resolve("node_modules/@earendil-works/pi-coding-agent/package.json");
            String version = JSON.readTree(installed.toFile()).path("version").textValue();
            if (!RuntimeKind.NATIVE_PI.equals("pi-coding-agent-" + version)) throw new IOException();
            return new PiNativeWorker(executable.toRealPath(), directory.toRealPath());
        } catch (Exception invalid) {
            throw new IllegalArgumentException("PI_SDK_CONFIGURATION_INVALID");
        }
    }

    private PiNativeWorker(Path node, Path directory) {
        this.node = node;
        this.directory = directory;
    }

    interface Callback { ObjectNode respond(JsonNode frame) throws Exception; }

    ObjectNode turn(ObjectNode request, byte[] saved, Callback callback, AtomicBoolean cancelled,
            long deadline) throws Exception {
        if (saved != null) {
            var value = JSON.readTree(saved);
            if (!value.isObject() || value.isEmpty()) throw new IOException("PI_STATE_INVALID");
            request.set("checkpoint", value);
        }
        var home = Files.createTempDirectory("studio-pi-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toRealPath();
        try {
            var command = new ProcessBuilder(node.toString(), "--permission", "--max-old-space-size=256",
                    "--allow-fs-read="+directory, "--allow-fs-read="+home, "--allow-fs-write="+home,
                    directory.resolve("worker.mjs").toString());
            command.environment().clear();
            command.environment().put("HOME", home.toString());
            command.environment().put("TMPDIR", home.toString());
            command.environment().put("PI_OFFLINE", "1");
            command.directory(home.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            if (cancelled.get() || System.nanoTime() >= deadline) throw new InterruptedException();
            var child = command.start();
            var guard = TIMER.scheduleWithFixedDelay(() -> {
                if (cancelled.get() || System.nanoTime() >= deadline) child.destroyForcibly();
            }, 100, 100, TimeUnit.MILLISECONDS);
            try (var out = child.getOutputStream(); var in = new BufferedInputStream(child.getInputStream())) {
                send(out, request);
                request.remove("checkpoint");
                while (!cancelled.get()) {
                    ObjectNode frame = receive(in);
                    if (!request.get("id").equals(frame.get("id"))) throw new IOException("PI_TURN_MISMATCH");
                    if ("done".equals(frame.path("op").asText())) {
                        if (frame.size()!=4 || !frame.path("checkpoint").isObject()
                                || frame.path("checkpoint").isEmpty() || !frame.path("output").isTextual()
                                || !child.waitFor(5,TimeUnit.SECONDS) || child.exitValue()!=0)
                            throw new IOException("PI_TURN_INCOMPLETE");
                        return frame;
                    }
                    send(out,callback.respond(frame));
                }
                throw new InterruptedException();
            } finally {
                guard.cancel(false);
                if (child.isAlive()) child.destroyForcibly();
            }
        } finally {
            try (var paths = Files.walk(home)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    static byte[] checkpoint(ObjectNode result) throws IOException {
        var bytes = JSON.writeValueAsBytes(result.remove("checkpoint"));
        if (bytes.length > MAX_STATE) throw new IllegalStateException("PI_STATE_TOO_LARGE");
        return bytes;
    }

    private static void send(OutputStream out, ObjectNode frame) throws IOException {
        var bytes = JSON.writeValueAsBytes(frame);
        if (bytes.length > MAX_FRAME) throw new IOException("PI_FRAME_TOO_LARGE");
        out.write(bytes);
        out.write('\n');
        out.flush();
    }

    private static ObjectNode receive(InputStream input) throws IOException {
        var line = new ByteArrayOutputStream();
        for (int c; (c=input.read())!=-1 && line.size()<=MAX_FRAME;) {
            if (c=='\n') {
                if (JSON.readTree(line.toByteArray()) instanceof ObjectNode message) return message;
                break;
            }
            line.write(c);
        }
        throw new IOException("PI_WORKER_PROTOCOL_ERROR");
    }
}
