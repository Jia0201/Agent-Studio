package io.agentstudio.contracts.model;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Binary envelope for the internal model WebSocket. Metadata never appears in the upgrade URL. */
public final class GatewayWire {
    private GatewayWire() {}

    public static final byte OPEN = 1, READY = 2, DATA = 3, END = 4, RESPONSE = 5, ERROR = 6, CANCEL = 7, ACK = 8;
    public static final int MAX_FRAME = 65536, CHUNK = 16384, WINDOW = 4;
    public static final List<String> REQUEST_HEADERS = List.of("Accept", "Content-Type", "Authorization",
            "x-api-key", "anthropic-version", "x-goog-api-key", "X-DashScope-Async", "Cache-Control");
    public static final String DETAIL = "X-Studio-Model-Detail";
    public static final List<String> PROVIDER_HEADERS = List.of("Content-Type", "request-id", "x-request-id");
    public static final List<String> RESPONSE_HEADERS = List.of("Content-Type", "request-id", "x-request-id", DETAIL);

    public record Frame(byte type, long id, byte[] payload) {
        public byte[] bytes() {
            return ByteBuffer.allocate(9 + payload.length).put(type).putLong(id).put(payload).array();
        }
        public DataInputStream input() { return new DataInputStream(new ByteArrayInputStream(payload)); }
    }

    public static Frame decode(ByteBuffer data) throws IOException {
        if (data.remaining() < 9 || data.remaining() > MAX_FRAME) throw new IOException("Invalid gateway frame");
        byte type = data.get();
        long id = data.getLong();
        int size = data.remaining();
        if (id <= 0 || type < OPEN || type > ACK
                || (type == DATA && (size == 0 || size > CHUNK))
                || (type != OPEN && type != RESPONSE && type != DATA && size != 0))
            throw new IOException("Invalid gateway frame");
        var payload = new byte[size];
        data.get(payload);
        return new Frame(type, id, payload);
    }

    @FunctionalInterface
    public interface Encoder {
        void write(DataOutputStream out) throws IOException;
    }

    public static byte[] metadata(Encoder encoder) throws IOException {
        var bytes = new ByteArrayOutputStream();
        encoder.write(new DataOutputStream(bytes));
        if (bytes.size() > MAX_FRAME - 9) throw new IOException("Model metadata too large");
        return bytes.toByteArray();
    }

    public static void headers(DataOutputStream out, Map<String, String> values) throws IOException {
        out.writeByte(values.size());
        for (var entry : values.entrySet()) {
            out.writeUTF(entry.getKey());
            out.writeUTF(entry.getValue());
        }
    }

    public static Map<String, String> headers(DataInputStream in, List<String> allowed) throws IOException {
        int count = in.readUnsignedByte();
        if (count > allowed.size()) throw new IOException("Invalid gateway headers");
        var values = new LinkedHashMap<String, String>();
        for (int i = 0; i < count; i++) {
            String key = in.readUTF();
            if (!allowed.contains(key) || values.put(key, in.readUTF()) != null)
                throw new IOException("Invalid gateway headers");
        }
        if (in.available() != 0) throw new IOException("Invalid gateway metadata");
        return values;
    }
}
