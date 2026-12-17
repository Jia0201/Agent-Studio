package io.agentstudio.agent.runtime.gateway.storage;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Authenticated records use independent nonces and length-delimited, domain-separated AAD. */
final class JournalCipher {
    private static final int NONCE = 12;
    private static final int TAG = 16;
    private static final int MAX_BODY = 8 * 1024 * 1024 - TAG - NONCE;
    private static final ObjectMapper CODEC = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final SecureRandom random = new SecureRandom();
    private final byte[] key;

    JournalCipher(byte[] value) {
        if (value == null || value.length != 32) throw new IllegalStateException("RUNTIME_STORAGE_KEY_INVALID");
        key = value.clone();
    }

    byte[] encode(Object value, String... context) throws Exception {
        byte[] bytes = CODEC.writeValueAsBytes(value);
        try {
            return seal(bytes, context);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    <T> T decode(byte[] envelope, Class<T> type, String... context) throws Exception {
        byte[] bytes = open(envelope, context);
        try {
            return CODEC.readValue(bytes, type);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    byte[] seal(byte[] bytes, String... context) throws GeneralSecurityException {
        if (bytes.length > MAX_BODY) throw new GeneralSecurityException();
        byte[] out = new byte[NONCE + bytes.length + TAG];
        byte[] nonce = new byte[NONCE];
        random.nextBytes(nonce);
        System.arraycopy(nonce, 0, out, 0, NONCE);
        cipher(Cipher.ENCRYPT_MODE, nonce, context).doFinal(bytes, 0, bytes.length, out, NONCE);
        return out;
    }

    byte[] open(byte[] envelope, String... context) throws GeneralSecurityException {
        if (envelope == null || envelope.length < NONCE + TAG || envelope.length > NONCE + TAG + MAX_BODY)
            throw new GeneralSecurityException();
        return cipher(Cipher.DECRYPT_MODE, envelope, context).doFinal(envelope, NONCE, envelope.length - NONCE);
    }

    private Cipher cipher(int mode, byte[] nonce, String[] context) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG * 8, nonce, 0, NONCE));
        for (String part : context) {
            byte[] data = part.getBytes(StandardCharsets.UTF_8);
            cipher.updateAAD(ByteBuffer.allocate(Integer.BYTES).putInt(data.length).array());
            cipher.updateAAD(data);
        }
        return cipher;
    }

    void clear() {
        Arrays.fill(key, (byte) 0);
    }
}
