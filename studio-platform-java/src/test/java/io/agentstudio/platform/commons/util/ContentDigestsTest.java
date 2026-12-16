package io.agentstudio.platform.commons.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContentDigestsTest {
    @Test
    void hashesMatchPublishedContentForStreamAndByteArray(@TempDir Path directory) throws Exception {
        var sample = "abc".getBytes(StandardCharsets.UTF_8);
        var large = new byte[65537];
        large[65536] = 7;
        var path = directory.resolve("content");
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                ContentDigests.sha256(sample));
        assertEquals(ContentDigests.sha256(large), ContentDigests.sha256(Files.write(path, large)));
    }
}
