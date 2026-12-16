package io.agentstudio.platform.models;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.awt.Font;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;

/** Offline Java-to-Node integration using synthetic images and the bundled recognizer. */
@Timeout(75)
class AssetOcrTest {
    private static final String NODE = System.getProperty("studio.test.ocr.node");
    private static final String MODULES = System.getProperty("studio.test.ocr.modules");

    private static AssetOcr configured(long timeoutMs) {
        assumeTrue(NODE != null && !NODE.isBlank() && MODULES != null && !MODULES.isBlank(),
                "Set studio.test.ocr.node and studio.test.ocr.modules to run offline OCR tests");
        assertTrue(Path.of(NODE).isAbsolute());
        assertTrue(Path.of(MODULES).isAbsolute());
        return new AssetOcr(NODE, MODULES, timeoutMs);
    }

    static byte[] image(boolean text) throws IOException {
        var page = new BufferedImage(1000, 340, BufferedImage.TYPE_INT_RGB);
        var g = page.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, page.getWidth(), page.getHeight());
            if (text) {
                g.setColor(Color.BLACK);
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                        RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 88));
                assumeTrue(g.getFont().canDisplayUpTo("中文识别测试") == -1, "Chinese font required");
                g.drawString("中文识别测试", 80, 125);
                g.drawString("STUDIO 2026", 80, 260);
            }
        } finally {
            g.dispose();
        }
        var output = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(page, "png", output));
        return output.toByteArray();
    }

    private static void failure(int status, String code, Executable action) {
        var error = assertThrows(ConfigurationStore.Failure.class, action);
        assertEquals(status, error.status);
        assertEquals(code, error.getMessage());
    }

    @Test
    void missingOrRelativeConfigurationFailsBeforeImageDecode() {
        for (var ocr : new AssetOcr[] {
                new AssetOcr(null, null, 1),
                new AssetOcr("node", "node_modules", 1)
        }) {
            failure(503, "OCR_UNAVAILABLE", () -> ocr.recognize(new byte[0], () -> false));
        }
    }

    @Test
    void extractsChineseAndEnglishThroughBundledNodeProgram() throws Exception {
        var ocr = configured(65_000);
        String text = ocr.recognize(image(true), () -> false);
        assertEquals("中文识别测试STUDIO2026", text.replaceAll("\\s+", ""));
    }

    @Test
    void blankImageHasItsOwnError() {
        var ocr = configured(65_000);
        failure(422, "OCR_NO_TEXT", () -> ocr.recognize(image(false), () -> false));
    }

    @Test
    void emptyDependencyDirectoryFailsWithoutRemoteFallback(@TempDir Path empty) {
        configured(65_000);
        var ocr = new AssetOcr(NODE, empty.toAbsolutePath().toString(), 65_000);
        failure(502, "OCR_FAILED", () -> ocr.recognize(image(false), () -> false));
    }

    @Test
    void timeoutStopsTheWorker() throws IOException {
        var ocr = configured(1);
        var png = image(false);
        failure(504, "OCR_TIMEOUT", () -> ocr.recognize(png, () -> false));
    }

    @Test
    void cancellationBeforeDecodeAndWhileRunningReleasesCapacity() throws IOException {
        var ocr = configured(65_000);
        assertThrows(CancellationException.class, () -> ocr.recognize(new byte[0], () -> true));
        var png = image(false);
        var checks = new AtomicInteger();
        assertThrows(CancellationException.class,
                () -> ocr.recognize(png, () -> checks.incrementAndGet() > 1));
        assertTrue(checks.get() > 1);
        assertThrows(CancellationException.class, () -> ocr.recognize(new byte[0], () -> true));
    }
}
