package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import io.agentstudio.platform.commons.util.ContentDigests;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

import javax.imageio.ImageIO;

/** Bounded file I/O and container checks. Audio/video checks do not claim codec decoding. */
final class ModelMediaFiles {
    static final int BUFFER = 64 * 1024;

    static Path temporary() throws IOException {
        return Files.createTempFile(
                "studio-model-media-",
                ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    }

    static long copy(InputStream in, Path target, long max) throws IOException {
        try (var out = Files.newOutputStream(target, StandardOpenOption.TRUNCATE_EXISTING)) {
            byte[] b = new byte[BUFFER];
            long total = 0;
            for (int n; (n = in.read(b)) >= 0; ) {
                if (n == 0) continue;
                total += n;
                if (total > max) throw fail(413, "ASSET_TOO_LARGE");
                out.write(b, 0, n);
            }
            return total;
        }
    }

    static String digest(Path file) throws Exception {
        return ContentDigests.sha256(file);
    }

    static long size(Path file, long max) throws IOException {
        return io.agentstudio.platform.storage.MediaSpool.checkedSize(file, max);
    }

    static ModelAssets.ImageInfo inspect(Path file, String declared, long max) throws Exception {
        long size = size(file, max);
        byte[] head;
        try (var in = Files.newInputStream(file)) {
            head = in.readNBytes(512);
        }
        String mime =
                Objects.toString(declared, "application/octet-stream")
                        .split(";", 2)[0]
                        .strip()
                        .toLowerCase(Locale.ROOT);
        if (mime.equals("audio/x-wav")) mime = "audio/wav";
        if (mime.equals("audio/mp3")) mime = "audio/mpeg";
        if (mime.equals("audio/opus")) mime = "audio/ogg";
        ModelAssets.ImageInfo info;
        if (ModelAssets.imageHeader(head)) {
            String actual =
                    head[0] == (byte) 137
                            ? "image/png"
                            : head[0] == (byte) 255 ? "image/jpeg" : "image/webp";
            try (var in = ImageIO.createImageInputStream(file.toFile())) {
                var readers = ImageIO.getImageReaders(in);
                if (!readers.hasNext()) throw fail(400, "INVALID_IMAGE_CONTENT");
                var reader = readers.next();
                try {
                    reader.setInput(in, true, true);
                    int w = reader.getWidth(0), h = reader.getHeight(0);
                    if (w < 1 || h < 1 || (long) w * h > 20_000_000)
                        throw fail(413, "IMAGE_DIMENSIONS_EXCEEDED");
                    if (reader.read(0) == null) throw fail(400, "INVALID_IMAGE_CONTENT");
                    info = new ModelAssets.ImageInfo(actual, w, h);
                } finally {
                    reader.dispose();
                }
            }
        } else
            try (var in = new RandomAccessFile(file.toFile(), "r")) {
                String actual;
                if (starts(head, 0, "RIFF") && starts(head, 8, "WAVE")) {
                    wav(in, size);
                    actual = "audio/wav";
                } else if (starts(head, 0, "fLaC")) {
                    flac(in, size);
                    actual = "audio/flac";
                } else if (starts(head, 0, "OggS")) {
                    ogg(in, size, head);
                    actual = "audio/ogg";
                } else if (head.length >= 7 && (head[0] & 255) == 255 && (head[1] & 246) == 240) {
                    int len = (head[3] & 3) << 11 | (head[4] & 255) << 3 | (head[5] & 224) >> 5;
                    if (len < 7 || len > size) throw fail(400, "AUDIO_CONTAINER_INCOMPLETE");
                    actual = "audio/aac";
                } else if (starts(head, 0, "ID3")
                        || head.length >= 2 && (head[0] & 255) == 255 && (head[1] & 224) == 224) {
                    mp3(in, size, head);
                    actual = "audio/mpeg";
                } else if (starts(head, 4, "ftyp")) {
                    mp4(in, size);
                    actual = "video/mp4";
                } else if (head.length > 4
                        && (head[0] & 255) == 26
                        && (head[1] & 255) == 69
                        && (head[2] & 255) == 223
                        && (head[3] & 255) == 163) {
                    webm(in, size, head);
                    actual = "video/webm";
                } else throw fail(415, "ASSET_FORMAT_UNSUPPORTED");
                info = new ModelAssets.ImageInfo(actual, 0, 0);
            }
        if (!mime.equals("application/octet-stream") && !mime.equals(info.mime()))
            throw fail(400, "ASSET_MIME_MISMATCH");
        return info;
    }

    static boolean starts(byte[] b, int off, String s) {
        byte[] expected = s.getBytes(StandardCharsets.US_ASCII);
        if (off + expected.length > b.length) return false;
        for (int i = 0; i < expected.length; i++) if (b[off + i] != expected[i]) return false;
        return true;
    }

    static long le32(RandomAccessFile f) throws IOException {
        return Integer.toUnsignedLong(Integer.reverseBytes(f.readInt()));
    }

    private static void wav(RandomAccessFile f, long length) throws IOException {
        f.seek(4);
        if (le32(f) + 8 != length) throw fail(400, "AUDIO_CONTAINER_INCOMPLETE");
        long at = 12;
        boolean format = false, data = false;
        while (at + 8 <= length) {
            f.seek(at);
            byte[] kindBytes = new byte[4];
            f.readFully(kindBytes);
            String kind = new String(kindBytes, StandardCharsets.US_ASCII);
            long n = le32(f), next = at + 8 + n + (n & 1);
            if (next > length) throw fail(400, "AUDIO_CONTAINER_INCOMPLETE");
            if (kind.equals("fmt ")) {
                if (n < 16) throw fail(400, "AUDIO_CONTAINER_INVALID");
                format = true;
            }
            if (kind.equals("data")) {
                if (n == 0) throw fail(400, "AUDIO_EMPTY");
                data = true;
            }
            at = next;
        }
        if (at != length || !format || !data) throw fail(400, "AUDIO_CONTAINER_INVALID");
    }

    private static void flac(RandomAccessFile f, long length) throws IOException {
        f.seek(4);
        boolean first = true;
        while (f.getFilePointer() + 4 < length) {
            int type = f.readUnsignedByte(),
                    n =
                            f.readUnsignedByte() << 16
                                    | f.readUnsignedByte() << 8
                                    | f.readUnsignedByte();
            if (first && (type & 127) != 0 || first && n != 34 || f.getFilePointer() + n > length)
                throw fail(400, "AUDIO_CONTAINER_INVALID");
            first = false;
            f.seek(f.getFilePointer() + n);
            if ((type & 128) != 0) {
                if (f.getFilePointer() + 4 >= length
                        || f.readUnsignedByte() != 255
                        || (f.readUnsignedByte() & 254) != 248)
                    throw fail(400, "AUDIO_CONTAINER_INCOMPLETE");
                return;
            }
        }
        throw fail(400, "AUDIO_CONTAINER_INCOMPLETE");
    }

    private static void ogg(RandomAccessFile f, long length, byte[] head) throws IOException {
        String h = new String(head, StandardCharsets.ISO_8859_1);
        if (!h.contains("OpusHead") && !h.contains("vorbis"))
            throw fail(400, "AUDIO_CONTAINER_INVALID");
        long at = 0;
        boolean eos = false;
        while (at < length) {
            if (at + 27 > length) throw fail(400, "AUDIO_CONTAINER_INCOMPLETE");
            f.seek(at);
            byte[] header = new byte[27];
            f.readFully(header);
            if (!starts(header, 0, "OggS") || header[4] != 0)
                throw fail(400, "AUDIO_CONTAINER_INVALID");
            int count = header[26] & 255, body = 0;
            for (int i = 0; i < count; i++) body += f.readUnsignedByte();
            at += 27L + count + body;
            if (at > length) throw fail(400, "AUDIO_CONTAINER_INCOMPLETE");
            eos = (header[5] & 4) != 0;
        }
        if (!eos) throw fail(400, "AUDIO_CONTAINER_INCOMPLETE");
    }

    private static void mp3(RandomAccessFile f, long length, byte[] head) throws IOException {
        long offset = 0;
        if (starts(head, 0, "ID3")) {
            if (head.length < 10) throw fail(400, "AUDIO_CONTAINER_INCOMPLETE");
            for (int i = 6; i < 10; i++)
                if ((head[i] & 128) != 0) throw fail(400, "AUDIO_CONTAINER_INVALID");
            offset =
                    10
                            + ((head[6] & 127) << 21)
                            + ((head[7] & 127) << 14)
                            + ((head[8] & 127) << 7)
                            + (head[9] & 127)
                            + ((head[5] & 16) != 0 ? 10 : 0);
        }
        if (offset + 4 > length) throw fail(400, "AUDIO_CONTAINER_INCOMPLETE");
        f.seek(offset);
        byte[] frame = new byte[(int) Math.min(65536, length - offset)];
        f.readFully(frame);
        ModelSpeechProvider.audio(frame, "audio/mpeg");
    }

    private static void mp4(RandomAccessFile f, long length) throws IOException {
        long at = 0;
        boolean ftyp = false, moov = false, mdat = false;
        while (at + 8 <= length) {
            f.seek(at);
            long n = Integer.toUnsignedLong(f.readInt());
            byte[] b = new byte[4];
            f.readFully(b);
            String kind = new String(b, StandardCharsets.US_ASCII);
            int header = 8;
            if (n == 1) {
                n = f.readLong();
                header = 16;
            } else if (n == 0) n = length - at;
            if (n < header || n > length - at) throw fail(400, "VIDEO_CONTAINER_INCOMPLETE");
            if (kind.equals("ftyp")) {
                if (n < 16) throw fail(400, "VIDEO_CONTAINER_INVALID");
                ftyp = true;
            }
            if (kind.equals("moov")) moov = true;
            if (kind.equals("mdat") && n > header) mdat = true;
            at += n;
        }
        if (at != length || !ftyp || !moov || !mdat) throw fail(400, "VIDEO_CONTAINER_INVALID");
    }

    private static void webm(RandomAccessFile f, long length, byte[] head) throws IOException {
        String h = new String(head, StandardCharsets.ISO_8859_1);
        if (!h.contains("webm") || length < 32) throw fail(400, "VIDEO_CONTAINER_INVALID");
        boolean segment = false;
        for (int i = 4; i + 4 < head.length; i++)
            if ((head[i] & 255) == 24
                    && (head[i + 1] & 255) == 83
                    && (head[i + 2] & 255) == 128
                    && (head[i + 3] & 255) == 103) {
                segment = true;
                break;
            }
        if (!segment) throw fail(400, "VIDEO_CONTAINER_INVALID");
    }
}
