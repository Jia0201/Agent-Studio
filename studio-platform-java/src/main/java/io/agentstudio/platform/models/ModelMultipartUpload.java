package io.agentstudio.platform.models;


import static io.agentstudio.platform.persistence.Jdbc.*;

import com.sun.net.httpserver.HttpExchange;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.regex.Pattern;

/** One file, no form fields. Bounded headers and buffers; raw media is never decoded as text. */
final class ModelMultipartUpload implements AutoCloseable {
    final String name, mime;
    final Path directory, path;

    private ModelMultipartUpload(String name, String mime, Path directory, Path path) {
        this.name = name;
        this.mime = mime;
        this.directory = directory;
        this.path = path;
    }

    static ModelMultipartUpload read(HttpExchange exchange, long maximum) throws Exception {
        String contentType =
                Objects.toString(exchange.getRequestHeaders().getFirst("Content-Type"), "");
        var match =
                Pattern.compile("^multipart/form-data;\\s*boundary=(?:\"([^\"]+)\"|([^;\\s]+))$")
                        .matcher(contentType);
        if (!match.matches()) throw fail(400, "INVALID_MULTIPART");
        String boundary = match.group(1) != null ? match.group(1) : match.group(2);
        if (boundary.isEmpty()
                || boundary.length() > 100
                || boundary.chars().anyMatch(c -> c < 32 || c > 126))
            throw fail(400, "INVALID_MULTIPART");
        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        if (length != null)
            try {
                long size = Long.parseLong(length);
                if (size < 0 || size > maximum + 8192) throw fail(413, "ASSET_TOO_LARGE");
            } catch (NumberFormatException e) {
                throw fail(400, "INVALID_CONTENT_LENGTH");
            }
        // BufferedInputStream keeps byte-wise delimiter matching independent of network read
        // granularity.
        var in =
                new PushbackInputStream(
                        new BufferedInputStream(exchange.getRequestBody(), 65536), 4);
        String first = line(in, 104);
        if (!first.equals("--" + boundary)) throw fail(400, "INVALID_MULTIPART");
        var headers = new HashMap<String, String>();
        int headerBytes = 0;
        for (; ; ) {
            String value = line(in, 4096 - headerBytes);
            headerBytes += value.length() + 2;
            if (headerBytes > 4096) throw fail(400, "INVALID_MULTIPART_HEADERS");
            if (value.isEmpty()) break;
            int colon = value.indexOf(':');
            if (colon < 1) throw fail(400, "INVALID_MULTIPART_HEADERS");
            String key = value.substring(0, colon).strip().toLowerCase(Locale.ROOT);
            if (headers.putIfAbsent(key, value.substring(colon + 1).strip()) != null)
                throw fail(400, "INVALID_MULTIPART_HEADERS");
        }
        var disposition =
                Pattern.compile("^form-data;\\s*name=\"file\";\\s*filename=\"([^\"]+)\"\\s*$")
                        .matcher(headers.getOrDefault("content-disposition", ""));
        if (!disposition.matches()) throw fail(400, "SINGLE_FILE_REQUIRED");
        String name =
                new String(
                        disposition.group(1).getBytes(StandardCharsets.ISO_8859_1),
                        StandardCharsets.UTF_8);
        ModelAssets.filename(name);
        String mime = headers.getOrDefault("content-type", "").toLowerCase(Locale.ROOT);
        if (!mime.matches("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+"))
            throw fail(400, "ASSET_MIME_REQUIRED");
        Path directory =
                Files.createTempDirectory(
                        "studio-model-upload-",
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        Path path;
        try {
            path =
                    Files.createTempFile(
                            directory,
                            "content-",
                            ".part",
                            PosixFilePermissions.asFileAttribute(
                                    PosixFilePermissions.fromString("rw-------")));
        } catch (Exception e) {
            Files.deleteIfExists(directory);
            throw e;
        }
        var upload = new ModelMultipartUpload(name, mime, directory, path);
        try (var out = new BufferedOutputStream(Files.newOutputStream(path), 65536)) {
            byte[] marker = ("\r\n--" + boundary).getBytes(StandardCharsets.US_ASCII);
            int pending = 0;
            long written = 0;
            for (; ; ) {
                int value = in.read();
                if (value < 0) throw fail(400, "MULTIPART_INCOMPLETE");
                if (value == (marker[pending] & 255)) {
                    if (++pending < marker.length) continue;
                    int firstSuffix = in.read(), secondSuffix = in.read();
                    if (firstSuffix == '\r' && secondSuffix == '\n')
                        throw fail(400, "SINGLE_FILE_REQUIRED");
                    if (firstSuffix == '-' && secondSuffix == '-') {
                        int tail = in.read();
                        if (tail == -1) break;
                        if (tail == '\r') {
                            int lf = in.read();
                            if (lf == '\n') {
                                if (in.read() != -1) throw fail(400, "INVALID_MULTIPART_END");
                                break;
                            }
                            if (lf >= 0) in.unread(lf);
                        }
                        in.unread(tail);
                    }
                    // A boundary prefix followed by ordinary bytes is file content, not a
                    // delimiter.
                    written += marker.length;
                    if (written > maximum) throw fail(413, "ASSET_TOO_LARGE");
                    out.write(marker);
                    pending = 0;
                    if (secondSuffix >= 0) in.unread(secondSuffix);
                    if (firstSuffix >= 0) in.unread(firstSuffix);
                    continue;
                }
                if (pending > 0) {
                    written += pending;
                    if (written > maximum) throw fail(413, "ASSET_TOO_LARGE");
                    out.write(marker, 0, pending);
                    pending = 0;
                }
                if (value == (marker[0] & 255)) {
                    pending = 1;
                    continue;
                }
                if (++written > maximum) throw fail(413, "ASSET_TOO_LARGE");
                out.write(value);
            }
            if (written == 0) throw fail(400, "ASSET_EMPTY");
            return upload;
        } catch (Exception e) {
            upload.close();
            throw e;
        }
    }

    private static String line(InputStream in, int max) throws IOException {
        var line = new ByteArrayOutputStream();
        for (int count = 0; count <= max; count++) {
            int value = in.read();
            if (value < 0) throw fail(400, "MULTIPART_INCOMPLETE");
            if (value == '\r') {
                if (in.read() != '\n') throw fail(400, "INVALID_MULTIPART_HEADERS");
                return line.toString(StandardCharsets.ISO_8859_1);
            }
            if (value == '\n' || value == 0) throw fail(400, "INVALID_MULTIPART_HEADERS");
            line.write(value);
        }
        throw fail(400, "MULTIPART_HEADERS_TOO_LARGE");
    }

    @Override
    public void close() throws IOException {
        try {
            Files.deleteIfExists(path);
        } finally {
            Files.deleteIfExists(directory);
        }
    }
}
