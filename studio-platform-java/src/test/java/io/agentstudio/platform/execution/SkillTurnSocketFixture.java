package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.TreeMap;

/** Loopback peer for a single short masked command and server text events. No application listener. */
final class SkillTurnSocketFixture implements AutoCloseable {
    private final ServerSocket server;

    SkillTurnSocketFixture() throws IOException {
        server = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"));
        server.setSoTimeout(30000);
    }

    int port() { return server.getLocalPort(); }

    record Connection(Socket socket, JsonNode command) implements AutoCloseable {
        void emit(JsonNode value) throws Exception {
            byte[] data = JSON.writeValueAsBytes(value);
            assertTrue(data.length < 65536);
            var out = new DataOutputStream(socket.getOutputStream());
            out.writeByte(0x81);
            if (data.length < 126) out.writeByte(data.length);
            else {
                out.writeByte(126);
                out.writeShort(data.length);
            }
            out.write(data);
            out.flush();
        }

        public void disconnect() throws IOException {
            // End the connection after all text frames, without discarding unread bytes.
            socket.getOutputStream().write(new byte[]{(byte) 0x88, 2, 3, (byte) 232});
            socket.getOutputStream().flush();
            socket.shutdownOutput();
        }

        public void close() throws IOException { socket.close(); }
    }

    // The isolated builder stub uses a fixed synthetic control identity.
    Connection accept(String owner, String token, boolean submit) throws Exception {
        return accept(owner, token, submit ? "fixture" : null);
    }

    Connection accept(String owner, String token, String controlToken) throws Exception {
        Socket socket;
        try {
            socket = server.accept();
        } catch (java.net.SocketTimeoutException timeout) {
            throw new AssertionError(controlToken != null ? "Missing gateway submission" : "Missing read-only subscription", timeout);
        }
        try {
            socket.setSoTimeout(10000);
            var in = new DataInputStream(socket.getInputStream());
            var request = new StringBuilder();
            while (!request.toString().endsWith("\r\n\r\n") && request.length() < 8192)
                request.append((char) in.readUnsignedByte());
            var lines = request.toString().split("\r\n");
            assertEquals("GET /internal/isolated/api/turns/ws HTTP/1.1", lines[0]);
            var headers = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
            for (int i = 1; i < lines.length; i++) {
                var field = lines[i].split(":", 2);
                headers.put(field[0], field[1].strip());
            }
            assertTrue(owner.equals(headers.get("X-Studio-Owner")), "Gateway owner mismatch");
            assertTrue(token.equals(headers.get("X-Builder-Internal-Token")), "Gateway credential mismatch");
            assertTrue(headers.get("X-Builder-Internal-User").startsWith("namespace:default:"));
            if (controlToken == null) assertFalse(headers.containsKey("Authorization"), "Unexpected control credential");
            else assertTrue(("Bearer " + controlToken).equals(headers.get("Authorization")), "Control credential mismatch");
            String nonce = headers.get("Sec-WebSocket-Key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
            String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(nonce.getBytes(US_ASCII)));
            socket.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                    + "Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(US_ASCII));
            assertEquals(0x81, in.readUnsignedByte());
            int frame = in.readUnsignedByte();
            assertTrue((frame & 128) != 0);
            int length = frame & 127;
            assertTrue(length < 127);
            if (length == 126) length = in.readUnsignedShort();
            byte[] mask = new byte[4], data = new byte[length];
            in.readFully(mask);
            in.readFully(data);
            for (int i = 0; i < length; i++) data[i] ^= mask[i % 4];
            return new Connection(socket, JSON.readTree(data));
        } catch (Exception | AssertionError failure) {
            socket.close();
            throw failure;
        }
    }

    public void close() throws IOException { server.close(); }
}
