package io.agentstudio.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.function.Supplier;
import io.modelcontextprotocol.spec.McpSchema;

/** Single-host durable operation journal. A persisted start without a result is never replayed. */
final class OperationJournal {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Object[] LOCKS=new Object[128];
    static {java.util.Arrays.setAll(LOCKS,i->new Object());}
    private final Path directory;
    private Object lock(String key){return LOCKS[(directory.resolve(key).hashCode()&Integer.MAX_VALUE)%LOCKS.length];}
    OperationJournal(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
        try { Files.createDirectories(this.directory,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))); }
        catch (Exception e) { throw new Gateway.Failure("JOURNAL_UNAVAILABLE"); }
    }
    McpSchema.CallToolResult execute(String key, String fingerprint, Supplier<McpSchema.CallToolResult> action) {
        return execute(key,fingerprint,Map.of(),()->{},action);
    }
    JsonNode read(String key) {
        try { synchronized(lock(key)){Path path=directory.resolve(key+".json");if(!Files.isRegularFile(path))return null;var value=JSON.readTree(Files.readAllBytes(path));if(value==null||!value.isObject()||!value.path("fingerprint").isTextual()||!java.util.Set.of("unknown","completed").contains(value.path("state").asText()))throw new Gateway.Failure("JOURNAL_UNAVAILABLE");return value;} }
        catch(Exception e){throw new Gateway.Failure("JOURNAL_UNAVAILABLE");}
    }
    McpSchema.CallToolResult replay(String key,String fingerprint) {
        JsonNode previous=read(key);if(previous==null)return null;
        if(!fingerprint.equals(previous.path("fingerprint").asText()))throw new Gateway.Failure("IDEMPOTENCY_CONFLICT");
        if(!previous.path("state").asText().equals("completed"))throw new Gateway.Failure("TOOL_RESULT_UNKNOWN");
        try{return JSON.treeToValue(previous.path("result"),McpSchema.CallToolResult.class);}catch(Exception e){throw new Gateway.Failure("JOURNAL_UNAVAILABLE");}
    }
    McpSchema.CallToolResult execute(String key,String fingerprint,Map<String,Object> metadata,Runnable onStart,Supplier<McpSchema.CallToolResult> action) {
        Path path = directory.resolve(key + ".json");
        String startedAt=java.time.Instant.now().toString();
        var start=new LinkedHashMap<String,Object>(metadata);start.put("fingerprint",fingerprint);start.put("state","unknown");start.put("startedAt",startedAt);
        try {
            synchronized(lock(key)){
            try { writeNew(path, start); }
            catch (FileAlreadyExistsException e) {
                JsonNode previous = read(key);
                if (!fingerprint.equals(previous.path("fingerprint").asText())) throw new Gateway.Failure("IDEMPOTENCY_CONFLICT");
                if (!previous.path("state").asText().equals("completed")) throw new Gateway.Failure("TOOL_RESULT_UNKNOWN");
                return JSON.treeToValue(previous.path("result"),McpSchema.CallToolResult.class);
            }
            onStart.run();
            }
            McpSchema.CallToolResult result;
            try { result = action.get(); }
            catch (RuntimeException e) { throw new Gateway.Failure("TOOL_RESULT_UNKNOWN"); }
            Path temporary = directory.resolve(key + "." + java.util.UUID.randomUUID() + ".tmp");
            var completed=new LinkedHashMap<String,Object>(start);completed.put("state","completed");completed.put("completedAt",java.time.Instant.now().toString());completed.put("result",result);
            writeNew(temporary, completed);
            Files.move(temporary,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            return result;
        } catch (Gateway.Failure e) { throw e; }
        catch (Exception e) { throw new Gateway.Failure("JOURNAL_UNAVAILABLE"); }
    }
    private static void writeNew(Path path, Object value) throws Exception {
        try (var channel = FileChannel.open(path,java.util.Set.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
            var bytes = ByteBuffer.wrap(JSON.writeValueAsBytes(value));
            while (bytes.hasRemaining()) channel.write(bytes);
            channel.force(true);
        }
    }
}
