package io.agentstudio.knowledge.service;

import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.Base64;
import java.util.Locale;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** Decode known image formats in memory. Original metadata never leaves the file store. */
final class KnowledgePictures {
    private KnowledgePictures() {}

    static String mime(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        return "";
    }

    static String query(String input) {
        int start = input.indexOf(',');
        if (start < 0) throw fail(400, "KNOWLEDGE_FILE_INVALID");
        String mime = switch (input.substring(0, start)) {
            case "data:image/png;base64" -> "image/png";
            case "data:image/jpeg;base64" -> "image/jpeg";
            default -> throw fail(400, "KNOWLEDGE_FILE_INVALID");
        };
        try {
            byte[] bytes = Base64.getDecoder().decode(input.substring(start + 1));
            if (bytes.length > 1024 * 1024) throw fail(413, "KNOWLEDGE_FILE_TOO_LARGE");
            return prepare(bytes, mime, true);
        } catch (IllegalArgumentException invalid) {
            throw fail(400, "KNOWLEDGE_FILE_INVALID");
        }
    }

    static String prepare(byte[] source, String mime, boolean encode) {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(source))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IOException();
            var reader = readers.next();
            try {
                if (!mime.equalsIgnoreCase("image/" + reader.getFormatName())) throw new IOException();
                reader.setInput(stream, true, true);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w < 1 || h < 1 || w > 32768 || h > 32768 || (long) w * h > 40_000_000)
                    throw fail(413, "KNOWLEDGE_IMAGE_LIMIT");
                var params = reader.getDefaultReadParam();
                int step = (Math.max(w, h) + 2047) / 2048;
                params.setSourceSubsampling(step, step, 0, 0);
                var image = reader.read(0, params);
                if (!encode) return w + " × " + h;
                var rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
                var g = rgb.createGraphics();
                try {
                    g.drawImage(image, 0, 0, Color.WHITE, null);
                } finally {
                    g.dispose();
                }
                var bytes = new ByteArrayOutputStream();
                try (var out = new MemoryCacheImageOutputStream(bytes)) {
                    if (!ImageIO.write(rgb, "jpeg", out)) throw new IOException();
                }
                return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes.toByteArray());
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException | IndexOutOfBoundsException invalid) {
            throw fail(422, "KNOWLEDGE_FILE_INVALID");
        }
    }

    static String caption(String text) {
        if (text == null || text.isBlank()) throw fail(502, "KNOWLEDGE_MODEL_RESPONSE");
        String trimmed = text.strip();
        if (trimmed.length() <= 800) return trimmed;
        return trimmed.substring(0, Character.isHighSurrogate(trimmed.charAt(799)) ? 799 : 800);
    }
}
