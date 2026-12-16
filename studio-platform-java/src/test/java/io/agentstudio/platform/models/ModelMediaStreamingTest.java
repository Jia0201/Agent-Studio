package io.agentstudio.platform.models;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.storage.MediaSpool;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;

class ModelMediaStreamingTest {
    @TempDir Path dir;

    static Path wav(Path file, long size) throws Exception {
        byte[] head = ModelSpeechProviderTest.wav();
        try (var out = new RandomAccessFile(file.toFile(), "rw")) {
            out.setLength(size);
            var b = ByteBuffer.wrap(Arrays.copyOf(head, 44)).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(4, (int) size - 8).putInt(40, (int) size - 44);
            out.seek(0);
            out.write(b.array());
        }
        return file;
    }

    @Test
    void authenticatedSpoolRoundTrips96MiBWithBoundedChunks() throws Exception {
        Path plain = wav(dir.resolve("large.wav"), 96L * 1024 * 1024),
                cipher = dir.resolve("sealed"),
                decoded = dir.resolve("decoded");
        byte[] key = new byte[32];
        MediaSpool.encrypt(key, "tenant/space/user/source", plain, cipher, 256L * 1024 * 1024);
        assertEquals(
                "audio/wav",
                ModelMediaFiles.inspect(plain, "audio/wav", 256L * 1024 * 1024).mime());
        MediaSpool.decrypt(key, "tenant/space/user/source", cipher, decoded, 256L * 1024 * 1024);
        assertEquals(ModelMediaFiles.digest(plain), ModelMediaFiles.digest(decoded));
        assertTrue(Files.size(cipher) > Files.size(plain));
        assertEquals(
                "ASSET_SPOOL_INVALID",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        MediaSpool.decrypt(
                                                key,
                                                "other-user",
                                                cipher,
                                                decoded,
                                                256L * 1024 * 1024))
                        .getMessage());
    }

    @Test
    void changedTruncatedAndReorderedChunksCannotProduceAcceptedPlaintext() throws Exception {
        Path plain = wav(dir.resolve("source.wav"), 200000),
                cipher = dir.resolve("sealed"),
                decoded = dir.resolve("decoded");
        MediaSpool.encrypt(new byte[32], "scope", plain, cipher, 300000);
        try (var file = new RandomAccessFile(cipher.toFile(), "rw")) {
            file.seek(70);
            file.write(123);
        }
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> MediaSpool.decrypt(new byte[32], "scope", cipher, decoded, 300000));
        MediaSpool.encrypt(new byte[32], "scope", plain, cipher, 300000);
        try (var file = new RandomAccessFile(cipher.toFile(), "rw")) {
            file.setLength(file.length() - 1);
        }
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> MediaSpool.decrypt(new byte[32], "scope", cipher, decoded, 300000));
    }

    @Test
    void speechResponse96MiBUsesFileAndCleansTemporaryOutput() throws Exception {
        Path source = wav(dir.resolve("speech.wav"), 96L * 1024 * 1024);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/tts",
                e -> {
                    try {
                        e.getRequestBody().transferTo(OutputStream.nullOutputStream());
                        e.getResponseHeaders().set("Content-Type", "audio/wav");
                        e.sendResponseHeaders(200, Files.size(source));
                        Files.copy(source, e.getResponseBody());
                    } finally {
                        e.close();
                    }
                });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var resources = new Resources(null, new byte[32], Set.of(base));
            var s =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("operation", "tts")
                            .put("model", "controlled")
                            .put("input", "test")
                            .put("baseUrl", base);
            s.putObject("parameters").put("response_format", "wav");
            s.putObject("endpoint")
                    .put("adapter", "openai")
                    .put("requestUrl", base + "/tts")
                    .put("timeoutMs", 60000);
            s.putArray("assetPins");
            Path output;
            try (var result =
                    ModelSpeechProvider.executeFile(
                            resources, s, "controlled-secret", null, c -> {}, 256 * 1024 * 1024)) {
                output = result.audioFile();
                assertEquals(Files.size(source), Files.size(output));
                assertEquals(ModelMediaFiles.digest(source), ModelMediaFiles.digest(output));
                assertEquals("audio/wav", result.mime());
                assertNull(result.usage());
            }
            assertFalse(Files.exists(output));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void truncatedWavAndClaimedMimeMismatchAreRejectedFromFile() throws Exception {
        Path source = wav(dir.resolve("speech.wav"), 10000);
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> ModelMediaFiles.inspect(source, "video/mp4", 20000));
        try (var file = new RandomAccessFile(source.toFile(), "rw")) {
            file.setLength(9999);
        }
        assertEquals(
                "AUDIO_CONTAINER_INCOMPLETE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> ModelMediaFiles.inspect(source, "audio/wav", 20000))
                        .getMessage());
    }

    @Test
    void oggVorbisContainerIsAcceptedWithoutClaimingCodecDecode() throws Exception {
        Path source = dir.resolve("vorbis.ogg");
        byte[] page = new byte[27 + 1 + 16];
        System.arraycopy("OggS".getBytes(), 0, page, 0, 4);
        page[5] = 6;
        page[26] = 1;
        page[27] = 16;
        page[28] = 1;
        System.arraycopy("vorbis".getBytes(), 0, page, 29, 6);
        Files.write(source, page);
        assertEquals("audio/ogg", ModelMediaFiles.inspect(source, "audio/ogg", 1024).mime());
    }
}
