package io.agentstudio.contracts;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class PrivateFilesTest {
    @TempDir Path base;

    @Test void createsAndReadsPrivateFilesWithSpaces() throws Exception {
        var folder = PrivateFiles.createDirectory(base.resolve("workspace 一"));
        PrivateFiles.requireDirectory(folder);
        var file = PrivateFiles.createFile(folder.resolve("identity"));
        Files.writeString(file, "fixture", LinkOption.NOFOLLOW_LINKS);
        assertEquals(7, PrivateFiles.requireFile(file));
        assertThrows(FileAlreadyExistsException.class, () -> PrivateFiles.createFile(file));
        assertEquals("fixture", Files.readString(file));
        assertThrows(IOException.class, () -> PrivateFiles.requireDirectory(file));
        assertThrows(IOException.class, () -> PrivateFiles.requireFile(folder));
    }

    @Test void scratchDirectoryAndUploadArePrivate() throws Exception {
        var folder = PrivateFiles.temporaryDirectory("studio-private-test-");
        try {
            PrivateFiles.requireDirectory(folder);
            var file = PrivateFiles.temporaryFile(folder, "stub-", ".tmp");
            try { assertEquals(0, PrivateFiles.requireFile(file)); }
            finally { Files.delete(file); }
        } finally { Files.delete(folder); }
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void refusesSymlinksAndNonPrivatePosixModes() throws Exception {
        var file = PrivateFiles.createFile(base.resolve("fixture"));
        var link = Files.createSymbolicLink(base.resolve("alias"), file);
        assertThrows(IOException.class, () -> PrivateFiles.requireFile(link));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));
        assertThrows(IOException.class, () -> PrivateFiles.requireFile(file));
        var dir = PrivateFiles.createDirectory(base.resolve("data"));
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx-----x"));
        assertThrows(IOException.class, () -> PrivateFiles.requireDirectory(dir));
    }

    @Test void aclRequiresCurrentOwnerAndNoOtherGrants() throws Exception {
        UserPrincipal current = () -> "current";
        UserPrincipal other = () -> "other";
        var own = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(current)
                .setPermissions(AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA).build();
        var shared = AclEntry.newBuilder(own).setPrincipal(other).build();
        var propagate = AclEntry.newBuilder(own).setFlags(AclEntryFlag.INHERIT_ONLY).build();
        var deny = AclEntry.newBuilder(shared).setType(AclEntryType.DENY).build();
        PrivateFiles.verifyAcl(current, current, List.of(own, deny));
        assertThrows(IOException.class, () -> PrivateFiles.verifyAcl(current, other, List.of(shared)));
        assertThrows(IOException.class, () -> PrivateFiles.verifyAcl(current, current, List.of(own, shared)));
        assertThrows(IOException.class, () -> PrivateFiles.verifyAcl(current, current, List.of(propagate)));
        assertThrows(IOException.class, () -> PrivateFiles.verifyAcl(current, current, List.of()));
    }
}
