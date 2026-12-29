package io.agentstudio.mcp.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.mcp.protocol.McpFailure;
import io.agentstudio.mcp.protocol.ToolPayloads;
import io.agentstudio.mcp.storage.JdbcLedger;
import io.modelcontextprotocol.spec.McpSchema;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/** Single-host durable operation journal. A persisted start without a result is never replayed. */
public final class OperationJournal {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Object[] LOCKS = new Object[128];

    static {
        java.util.Arrays.setAll(LOCKS, i -> new Object());
    }

    private final Path directory;
    private final JdbcLedger ledger;
    private final String journal;

    private Object lock(String key) {
        return LOCKS[(directory.resolve(key).hashCode() & Integer.MAX_VALUE) % LOCKS.length];
    }

    public OperationJournal(Path directory) {
        this(directory, null, "runtime");
    }

    public OperationJournal(Path directory, JdbcLedger ledger, String journal) {
        this.directory = directory.toAbsolutePath().normalize();
        this.ledger = ledger;
        this.journal = journal;
        if (ledger != null) return;
        try {
            Files.createDirectories(
                    this.directory,
                    PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rwx------")));
        } catch (Exception e) {
            throw new McpFailure("JOURNAL_UNAVAILABLE");
        }
    }

    public McpSchema.CallToolResult execute(
            String key, String fingerprint, Supplier<McpSchema.CallToolResult> action) {
        return execute(key, fingerprint, Map.of(), () -> {}, action);
    }

    public JsonNode read(String key) {
        try {
            synchronized (lock(key)) {
                Path path = directory.resolve(key + ".json");
                if (ledger == null && !Files.isRegularFile(path)) return null;
                var value = ledger == null ? JSON.readTree(Files.readAllBytes(path)) : ledger.read(true, journal, key);
                if (ledger != null && value == null) return null;
                if (value == null
                        || !value.isObject()
                        || !value.path("fingerprint").isTextual()
                        || !java.util.Set.of("unknown", "completed")
                                .contains(value.path("state").asText()))
                    throw new McpFailure("JOURNAL_UNAVAILABLE");
                return ToolPayloads.redact(value);
            }
        } catch (Exception e) {
            throw new McpFailure("JOURNAL_UNAVAILABLE");
        }
    }

    public McpSchema.CallToolResult replay(String key, String fingerprint) {
        JsonNode previous = replayRecord(key, fingerprint);
        if (previous == null) return null;
        try {
            return JSON.treeToValue(previous.path("result"), McpSchema.CallToolResult.class);
        } catch (Exception e) {
            throw new McpFailure("JOURNAL_UNAVAILABLE");
        }
    }

    public JsonNode replayRecord(String key, String fingerprint) {
        JsonNode previous = read(key);
        if (previous == null) return null;
        if (!fingerprint.equals(previous.path("fingerprint").asText()))
            throw new McpFailure("IDEMPOTENCY_CONFLICT");
        if (!previous.path("state").asText().equals("completed"))
            throw new McpFailure("TOOL_RESULT_UNKNOWN");
        return previous;
    }

    public JsonNode executeRecord(
            String key,
            String fingerprint,
            Map<String, Object> metadata,
            Runnable onStart,
            Supplier<McpSchema.CallToolResult> action) {
        Path path = directory.resolve(key + ".json");
        String startedAt = java.time.Instant.now().toString();
        var start = new LinkedHashMap<String, Object>(metadata);
        if (metadata.containsKey("arguments"))
            start.put("arguments", ToolPayloads.redact(JSON.valueToTree(metadata.get("arguments"))));
        start.put("fingerprint", fingerprint);
        start.put("state", "unknown");
        start.put("startedAt", startedAt);
        if (ledger != null) {
            if (!ledger.claim(journal, key, JSON.valueToTree(start))) {
                var previous = replayRecord(key, fingerprint);
                if (previous == null) throw new McpFailure("JOURNAL_UNAVAILABLE");
                return previous;
            }
            try {
                var result = safeResult(action.get());
                String completedAt = java.time.Instant.now().toString();
                ledger.finish(journal, key, fingerprint, result, completedAt);
                var completed = new LinkedHashMap<String, Object>(start);
                completed.put("state", "completed");
                completed.put("completedAt", completedAt);
                completed.put("result", result);
                return ToolPayloads.redact(JSON.valueToTree(completed));
            } catch (RuntimeException failure) {
                throw new McpFailure("TOOL_RESULT_UNKNOWN");
            }
        }
        try {
            synchronized (lock(key)) {
                try {
                    writeNew(path, start);
                } catch (FileAlreadyExistsException e) {
                    return replayRecord(key, fingerprint);
                }
                onStart.run();
            }
            McpSchema.CallToolResult result;
            try {
                result = safeResult(action.get());
            } catch (RuntimeException e) {
                throw new McpFailure("TOOL_RESULT_UNKNOWN");
            }
            Path temporary = directory.resolve(key + "." + java.util.UUID.randomUUID() + ".tmp");
            var completed = new LinkedHashMap<String, Object>(start);
            completed.put("state", "completed");
            completed.put("completedAt", java.time.Instant.now().toString());
            completed.put("result", result);
            try {
                writeNew(temporary, completed);
                Files.move(
                        temporary,
                        path,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
            return ToolPayloads.redact(JSON.valueToTree(completed));
        } catch (McpFailure e) {
            throw e;
        } catch (Exception e) {
            throw new McpFailure("JOURNAL_UNAVAILABLE");
        }
    }

    private static McpSchema.CallToolResult safeResult(McpSchema.CallToolResult result) {
        JsonNode raw = JSON.valueToTree(result);
        JsonNode clean = ToolPayloads.redact(raw);
        if (raw.equals(clean)) return result;
        return JSON.convertValue(clean, McpSchema.CallToolResult.class);
    }

    public McpSchema.CallToolResult execute(
            String key,
            String fingerprint,
            Map<String, Object> metadata,
            Runnable onStart,
            Supplier<McpSchema.CallToolResult> action) {
        Path path = directory.resolve(key + ".json");
        String startedAt = java.time.Instant.now().toString();
        var start = new LinkedHashMap<String, Object>(metadata);
        if (metadata.containsKey("arguments"))
            start.put("arguments", ToolPayloads.redact(JSON.valueToTree(metadata.get("arguments"))));
        start.put("fingerprint", fingerprint);
        start.put("state", "unknown");
        start.put("startedAt", startedAt);
        if (ledger != null) {
            if (!ledger.claim(journal, key, JSON.valueToTree(start))) {
                var previous = replay(key, fingerprint);
                if (previous == null) throw new McpFailure("JOURNAL_UNAVAILABLE");
                return previous;
            }
            try {
                var result = safeResult(action.get());
                ledger.finish(journal, key, fingerprint, result, java.time.Instant.now().toString());
                return result;
            } catch (RuntimeException failure) {
                // The durable claim is never cleared, including when the commit acknowledgement was lost.
                throw new McpFailure("TOOL_RESULT_UNKNOWN");
            }
        }
        try {
            synchronized (lock(key)) {
                try {
                    writeNew(path, start);
                } catch (FileAlreadyExistsException e) {
                    JsonNode previous = read(key);
                    if (!fingerprint.equals(previous.path("fingerprint").asText()))
                        throw new McpFailure("IDEMPOTENCY_CONFLICT");
                    if (!previous.path("state").asText().equals("completed"))
                        throw new McpFailure("TOOL_RESULT_UNKNOWN");
                    return JSON.treeToValue(
                            previous.path("result"), McpSchema.CallToolResult.class);
                }
                onStart.run();
            }
            McpSchema.CallToolResult result;
            try {
                result = safeResult(action.get());
            } catch (RuntimeException e) {
                throw new McpFailure("TOOL_RESULT_UNKNOWN");
            }
            Path temporary = directory.resolve(key + "." + java.util.UUID.randomUUID() + ".tmp");
            var completed = new LinkedHashMap<String, Object>(start);
            completed.put("state", "completed");
            completed.put("completedAt", java.time.Instant.now().toString());
            completed.put("result", result);
            try {
                writeNew(temporary, completed);
                Files.move(
                        temporary,
                        path,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
            return result;
        } catch (McpFailure e) {
            throw e;
        } catch (Exception e) {
            throw new McpFailure("JOURNAL_UNAVAILABLE");
        }
    }

    private static void writeNew(Path path, Object value) throws Exception {
        try (var channel =
                FileChannel.open(
                        path,
                        java.util.Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rw-------")))) {
            var bytes = ByteBuffer.wrap(JSON.writeValueAsBytes(value));
            while (bytes.hasRemaining()) channel.write(bytes);
            channel.force(true);
        }
    }
}
