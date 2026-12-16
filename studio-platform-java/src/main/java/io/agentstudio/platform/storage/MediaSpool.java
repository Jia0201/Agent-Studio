package io.agentstudio.platform.storage;

import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.*;

/** Independently authenticated bounded chunks avoid a GCM decryptor buffering an entire video. */
public final class MediaSpool {
    private MediaSpool() {}

    public static long checkedSize(Path file, long max) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw fail(400, "INVALID_MEDIA_FILE");
        long size = Files.size(file);
        if (size < 1 || size > max) throw fail(413, "ASSET_TOO_LARGE");
        return size;
    }

    static final byte[] MAGIC = "ASMSP01\n".getBytes(StandardCharsets.US_ASCII);
    static final int CHUNK = 64 * 1024;

    public static void encrypt(byte[] key, String scope, Path plain, Path encrypted, long max)
            throws Exception {
        long size = checkedSize(plain, max);
        byte[] prefix = Passwords.random(8);
        byte[] header = ByteBuffer.allocate(24).put(MAGIC).put(prefix).putLong(size).array();
        try (var input = Files.newInputStream(plain);
                var output = new DataOutputStream(Files.newOutputStream(encrypted))) {
            output.write(header);
            long remaining = size;
            int index = 0;
            while (remaining > 0) {
                byte[] block = input.readNBytes((int) Math.min(CHUNK, remaining));
                if (block.length == 0) throw fail(409, "ASSET_SOURCE_CHANGED");
                byte[] sealed =
                        crypt(Cipher.ENCRYPT_MODE, key, scope, header, prefix, index++, block);
                output.writeInt(sealed.length);
                output.write(sealed);
                remaining -= block.length;
            }
            if (input.read() != -1) throw fail(409, "ASSET_SOURCE_CHANGED");
        }
        try (var channel =
                java.nio.channels.FileChannel.open(encrypted, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    public static void decrypt(byte[] key, String scope, Path encrypted, Path plain, long max)
            throws Exception {
        try (var input =
                        new DataInputStream(
                                Files.newInputStream(encrypted, LinkOption.NOFOLLOW_LINKS));
                var output = Files.newOutputStream(plain)) {
            byte[] header = input.readNBytes(24);
            if (header.length != 24 || !Arrays.equals(Arrays.copyOf(header, 8), MAGIC))
                throw fail(409, "ASSET_SPOOL_INVALID");
            byte[] prefix = Arrays.copyOfRange(header, 8, 16);
            long size = ByteBuffer.wrap(header, 16, 8).getLong();
            if (size < 1 || size > max) throw fail(409, "ASSET_SPOOL_INVALID");
            int index = 0;
            long remaining = size;
            while (remaining > 0) {
                int expected = (int) Math.min(CHUNK, remaining);
                int length = input.readInt();
                if (length != expected + 16) throw fail(409, "ASSET_SPOOL_INVALID");
                byte[] sealed = input.readNBytes(length);
                if (sealed.length != length) throw fail(409, "ASSET_SPOOL_INVALID");
                byte[] block =
                        crypt(Cipher.DECRYPT_MODE, key, scope, header, prefix, index++, sealed);
                if (block.length != expected) throw fail(409, "ASSET_SPOOL_INVALID");
                output.write(block);
                remaining -= block.length;
            }
            if (input.read() != -1) throw fail(409, "ASSET_SPOOL_INVALID");
        } catch (ConfigurationStore.Failure f) {
            throw f;
        } catch (Exception e) {
            throw fail(409, "ASSET_SPOOL_INVALID");
        }
    }

    private static byte[] crypt(
            int mode,
            byte[] key,
            String scope,
            byte[] header,
            byte[] prefix,
            int index,
            byte[] data)
            throws Exception {
        var derive = Mac.getInstance("HmacSHA256");
        derive.init(new SecretKeySpec(key, "HmacSHA256"));
        derive.update("studio-media-spool/v1".getBytes(StandardCharsets.US_ASCII));
        derive.update(scope.getBytes(StandardCharsets.UTF_8));
        byte[] fileKey = derive.doFinal(header);
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                mode,
                new SecretKeySpec(fileKey, "AES"),
                new GCMParameterSpec(
                        128, ByteBuffer.allocate(12).put(prefix).putInt(index).array()));
        cipher.updateAAD(scope.getBytes(StandardCharsets.UTF_8));
        cipher.updateAAD(header);
        cipher.updateAAD(ByteBuffer.allocate(4).putInt(index).array());
        return cipher.doFinal(data);
    }
}
