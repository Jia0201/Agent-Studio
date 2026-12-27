package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.sandbox.worker.SessionConversation;
import java.io.*;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** One bounded payload inside the existing authenticated journal transaction. Each SDK owns its bytes. */
final class TeamCheckpoint {
    private static final int MAGIC = 0x54534301; // TSC + version
    private static final int LIMIT = 4 << 20;
    private final Map<String, byte[]> members = new LinkedHashMap<>();
    private ObjectNode shared = JSON.createObjectNode();

    byte[] restore(byte[] saved, Set<String> allowed) throws IOException {
        if (saved == null) return null;
        var in = new DataInputStream(new ByteArrayInputStream(saved));
        if (in.readInt() != MAGIC) return saved; // Unwrapped checkpoint from before team support.
        if (saved.length > LIMIT) throw new SessionConversation.ContextLimitException();
        try {
            byte[] root = read(in);
            if (!(JSON.readTree(read(in)) instanceof ObjectNode state)) throw new IOException("Invalid team state");
            shared = state;
            int count = in.readUnsignedByte();
            if (count > allowed.size()) throw new IOException("Invalid team size");
            for (int i = 0; i < count; i++) {
                String key = in.readUTF();
                if (!allowed.contains(key) || members.putIfAbsent(key, read(in)) != null)
                    throw new IOException("Invalid team member");
            }
            if (in.available() != 0) throw new IOException("Unexpected team data");
            return root;
        } finally {
            Arrays.fill(saved, (byte) 0);
        }
    }

    byte[] encode(byte[] root) throws IOException {
        if (members.isEmpty() && shared.isEmpty()) return root;
        try {
            var bytes = new ByteArrayOutputStream();
            var out = new DataOutputStream(bytes);
            out.writeInt(MAGIC);
            write(out, root);
            write(out, JSON.writeValueAsBytes(shared));
            out.writeByte(members.size());
            for (var entry : members.entrySet()) {
                out.writeUTF(entry.getKey());
                write(out, entry.getValue());
            }
            return bytes.toByteArray();
        } finally {
            Arrays.fill(root, (byte) 0);
        }
    }

    private static byte[] read(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size <= 0 || size > in.available()) throw new IOException("Invalid team checkpoint");
        return in.readNBytes(size);
    }

    private static void write(DataOutputStream out, byte[] data) throws IOException {
        if (data.length > LIMIT - out.size() - 4) throw new SessionConversation.ContextLimitException();
        out.writeInt(data.length);
        out.write(data);
    }

    ObjectNode shared() { return shared; }
    byte[] history(String key) { return members.get(key); }
    void save(String key, byte[] data) {
        byte[] old = members.put(key, data);
        if (old != null) Arrays.fill(old, (byte) 0);
        if (members.values().stream().mapToLong(value -> value.length).sum() > LIMIT)
            throw new SessionConversation.ContextLimitException();
    }

    void clear() {
        members.values().forEach(bytes -> Arrays.fill(bytes, (byte) 0));
        members.clear();
        shared.removeAll();
    }
}
