package io.agentstudio.mcp.config;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.contracts.PrivateFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

class McpConfigurationTest {
    @TempDir Path dir;

    @Test
    void overridesAndValidationDoNotCreateRuntimeFiles() throws Exception {
        Path file = PrivateFiles.createFile(dir.resolve("service.json")), storage = dir.resolve("state");
        Files.writeString(file, "{\"port\":1234,\"storageDirectory\":\"unused\"}");
        var env =
                Map.of(
                        "STUDIO_MCP_CONFIG_FILE",
                        file.toString(),
                        "STUDIO_MCP_STORAGE_DIRECTORY",
                        storage.toString(),
                        "STUDIO_MCP_BIND_ADDRESS",
                        "127.0.0.1",
                        "STUDIO_MCP_PORT",
                        "18105");
        var config = McpConfiguration.load(env);
        assertEquals(18105, config.port());
        assertEquals(storage, config.storage());
        assertEquals("127.0.0.1", config.address());
        for (var bad :
                List.of(
                        "{\"timeoutMs\":1.5}",
                        "{\"approvedHttpToolDigests\":{}}",
                        "{\"approvedReadOnlyPolicies\":{\"http://localhost\":\"tool\"}}",
                        "{\"principals\":false}")) {
            Files.writeString(file, bad);
            assertThrows(IllegalArgumentException.class, () -> McpConfiguration.load(env));
        }
        assertFalse(Files.exists(storage));
    }

    @Test
    void serviceAndConsumerCredentialsMustBeDistinct() throws Exception {
        var file = PrivateFiles.createFile(dir.resolve("service.json"));
        var token = "x".repeat(40);
        Files.writeString(
                file,
                """
{"storageDirectory":"unused","platformServiceToken":"%s","principals":[
 {"token":"%s","role":"consumer","tenantId":"tenant","workspaceId":"space","applicationId":"agent"}]}
"""
                        .formatted(token, token));
        var failure =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                McpConfiguration.load(
                                        Map.of("STUDIO_MCP_CONFIG_FILE", file.toString())));
        assertFalse(failure.getMessage().contains(token));
        assertTrue(failure.getMessage().contains("duplicate credential"));
    }

    @Test
    void malformedPrivateDocumentDoesNotExposeParserDetails() throws Exception {
        var file = PrivateFiles.createFile(dir.resolve("local.json"));
        Files.writeString(file, "{\"platformServiceToken\":syntheticInvalidValue}");
        var env = Map.of("STUDIO_MCP_CONFIG_FILE", file.toString());
        var error = assertThrows(IllegalArgumentException.class, () -> McpConfiguration.load(env));
        assertEquals("Invalid MCP configuration field STUDIO_MCP_CONFIG_FILE", error.getMessage());
        assertNull(error.getCause());
    }

    @Test
    void refusesSymlinksAndGroupReadableConfiguration() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Files.getFileStore(dir).supportsFileAttributeView("posix"));
        var file = PrivateFiles.createFile(dir.resolve("service.json"));
        Files.writeString(file, "{\"storageDirectory\":\"unused\"}");
        var link = Files.createSymbolicLink(dir.resolve("link.json"), file);
        assertThrows(IllegalArgumentException.class, () -> McpConfiguration.load(
                Map.of("STUDIO_MCP_CONFIG_FILE", link.toString())));
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----"));
        assertThrows(IllegalArgumentException.class, () -> McpConfiguration.load(
                Map.of("STUDIO_MCP_CONFIG_FILE", file.toString())));
    }
}
