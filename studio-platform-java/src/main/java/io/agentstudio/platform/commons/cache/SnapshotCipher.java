package io.agentstudio.platform.commons.cache;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Protects short-lived cache values in memory. Each cache instance has its own ephemeral key. */
public final class SnapshotCipher {
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private final SecureRandom random = new SecureRandom();
    private final SecretKey key;

    public SnapshotCipher() {
        try {
            var generator = KeyGenerator.getInstance("AES");
            generator.init(256, random);
            key = generator.generateKey();
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("CACHE_CIPHER_UNAVAILABLE", unavailable);
        }
    }

    public byte[] seal(byte[] scope, byte[] plain) throws GeneralSecurityException {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        var cipher = cipher(Cipher.ENCRYPT_MODE, scope, nonce);
        byte[] result = Arrays.copyOf(nonce, NONCE_BYTES + cipher.getOutputSize(plain.length));
        cipher.doFinal(plain, 0, plain.length, result, NONCE_BYTES);
        return result;
    }

    public byte[] open(byte[] scope, byte[] snapshot) throws GeneralSecurityException {
        if (snapshot.length < NONCE_BYTES + TAG_BITS / 8)
            throw new GeneralSecurityException("INVALID_CACHE_VALUE");
        var cipher = cipher(Cipher.DECRYPT_MODE, scope, Arrays.copyOf(snapshot, NONCE_BYTES));
        return cipher.doFinal(snapshot, NONCE_BYTES, snapshot.length - NONCE_BYTES);
    }

    private Cipher cipher(int mode, byte[] scope, byte[] nonce) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(scope);
        return cipher;
    }
}
