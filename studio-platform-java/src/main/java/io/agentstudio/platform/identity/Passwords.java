package io.agentstudio.platform.identity;

import io.agentstudio.platform.persistence.Jdbc;

import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

import java.security.*;
import java.util.*;

/** PHC Argon2id format compatible with the legacy password hashes; no password logging. */
public final class Passwords {
    static final SecureRandom RANDOM = new SecureRandom();

    public static byte[] random(int n) {
        byte[] v = new byte[n];
        RANDOM.nextBytes(v);
        return v;
    }

    public static String token() {
        return HexFormat.of().formatHex(random(32));
    }

    static String hash(String password) {
        byte[] salt = random(16);
        return "$argon2id$v=19$m=19456,t=2,p=1$"
                + b64(salt)
                + "$"
                + b64(derive(password, salt, 19456, 2, 1, 32));
    }

    static boolean verify(String hash, String password) {
        try {
            String[] s = hash.split("\\$");
            if (s.length != 6 || !s[1].equals("argon2id") || !s[2].equals("v=19")) return false;
            var p = new HashMap<String, Integer>();
            for (String part : s[3].split(",")) {
                String[] kv = part.split("=");
                p.put(kv[0], Integer.parseInt(kv[1]));
            }
            int m = p.get("m"), t = p.get("t"), lanes = p.get("p");
            if (m < 8 || m > 262144 || t < 1 || t > 10 || lanes < 1 || lanes > 16) return false;
            byte[] salt = Base64.getDecoder().decode(s[4]),
                    expected = Base64.getDecoder().decode(s[5]);
            if (salt.length < 8 || salt.length > 64 || expected.length < 16 || expected.length > 64)
                return false;
            return MessageDigest.isEqual(
                    expected, derive(password, salt, m, t, lanes, expected.length));
        } catch (RuntimeException e) {
            return false;
        }
    }

    static String b64(byte[] b) {
        return Base64.getEncoder().withoutPadding().encodeToString(b);
    }

    static byte[] derive(String password, byte[] salt, int m, int t, int p, int length) {
        var g = new Argon2BytesGenerator();
        g.init(
                new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                        .withVersion(19)
                        .withMemoryAsKB(m)
                        .withIterations(t)
                        .withParallelism(p)
                        .withSalt(salt)
                        .build());
        byte[] out = new byte[length];
        g.generateBytes(password.toCharArray(), out);
        return out;
    }

    public static String digest(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            value.getBytes(
                                                    java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static void validate(String password) {
        if (password.length() < 12 || password.length() > 128)
            throw Jdbc.fail(400, "PASSWORD_LENGTH");
    }
}
