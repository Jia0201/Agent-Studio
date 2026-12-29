package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import io.agentstudio.platform.config.PlatformConfiguration;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import javax.imageio.ImageIO;

/** Only the bundled recognizer can run. Image bytes go through stdin, never the command line. */
final class AssetOcr {
    private static final Semaphore CAPACITY = new Semaphore(2);
    private final String node;
    private final String modules;
    private final long timeoutMs;

    AssetOcr(PlatformConfiguration config) {
        this(config.value("STUDIO_ASSET_OCR_NODE"), config.value("STUDIO_ASSET_OCR_MODULES"), config.ocrTimeoutMillis());
    }

    AssetOcr(String node, String modules, long timeoutMs) {
        this.node = node;
        this.modules = modules;
        this.timeoutMs = timeoutMs;
    }

    String recognize(byte[] image, BooleanSupplier stopped) throws Exception {
        if (node == null || modules == null || !Path.of(node).isAbsolute()
                || !Path.of(modules).isAbsolute() || !Files.isExecutable(Path.of(node))
                || !Files.isDirectory(Path.of(modules))) throw fail(503, "OCR_UNAVAILABLE");
        if (!CAPACITY.tryAcquire()) throw fail(429, "OCR_BUSY");
        try (var program = AssetOcr.class.getResourceAsStream("/asset-ocr/recognize.cjs")) {
            if (program == null) throw fail(503, "OCR_UNAVAILABLE");
            if (stopped.getAsBoolean()) throw new CancellationException();
            byte[] png = normalize(image);
            // -e has no program filename in argv. The fixed placeholder keeps modules at argv[2].
            var builder = new ProcessBuilder(node, "--max-old-space-size=256", "-e",
                    new String(program.readAllBytes(), StandardCharsets.UTF_8), "asset-ocr", modules);
            builder.environment().clear();
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            var process = builder.start();
            try {
                var io = new FutureTask<>(() -> {
                    try (var input = process.getOutputStream()) { input.write(png); }
                    try (var output = process.getInputStream()) {
                        var bytes = output.readNBytes(262145);
                        if (bytes.length > 262144) throw new IOException();
                        return new String(bytes, StandardCharsets.UTF_8).strip();
                    }
                });
                var thread = new Thread(io, "studio-image-ocr-pipe");
                thread.setDaemon(true);
                thread.start();
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
                while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                    if (stopped.getAsBoolean()) throw new CancellationException();
                    if (System.nanoTime() - deadline >= 0) throw fail(504, "OCR_TIMEOUT");
                    if (io.isDone()) io.get();
                }
                if (process.exitValue() != 0) throw fail(502, "OCR_FAILED");
                String result = io.get(2, TimeUnit.SECONDS);
                if (result.isBlank()) throw fail(422, "OCR_NO_TEXT");
                if (result.length() > 65536) throw fail(413, "OCR_OUTPUT_LIMIT");
                return result;
            } finally {
                if (process.isAlive()) {
                    try {
                        process.destroyForcibly().waitFor(2, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                try {
                    process.getInputStream().close();
                } catch (IOException ignored) {
                }
                try {
                    process.getOutputStream().close();
                } catch (IOException ignored) {
                }
            }
        } finally {
            CAPACITY.release();
        }
    }

    // ModelAssets.image validates the source's magic, decoder and pixel count before this call.
    private static byte[] normalize(byte[] bytes) throws IOException {
        var source = ImageIO.read(new ByteArrayInputStream(bytes));
        if (source == null) throw fail(415, "INVALID_IMAGE_CONTENT");
        double scale = Math.min(1, 2400.0 / Math.max(source.getWidth(), source.getHeight()));
        var page = new BufferedImage(Math.max(1, (int) Math.round(source.getWidth() * scale)),
                Math.max(1, (int) Math.round(source.getHeight() * scale)), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = page.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(source, 0, 0, page.getWidth(), page.getHeight(), Color.WHITE, null);
        } finally {
            g.dispose();
            source.flush();
        }
        var output = new ByteArrayOutputStream();
        if (!ImageIO.write(page, "png", output)) throw fail(500, "OCR_FAILED");
        return output.toByteArray();
    }
}
