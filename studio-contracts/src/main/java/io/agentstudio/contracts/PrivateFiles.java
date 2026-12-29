package io.agentstudio.contracts;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.attribute.AclEntryPermission.READ_DATA;
import static java.nio.file.attribute.AclEntryPermission.WRITE_DATA;

import com.sun.security.auth.module.NTSystem;
import com.sun.security.auth.module.UnixSystem;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

/** Private service identities and scratch space. Never infer ownership from JVM properties. */
public final class PrivateFiles {
    private PrivateFiles() {}

    public static Path createFile(Path path) throws IOException {
        return create(path, false);
    }

    public static Path createDirectory(Path path) throws IOException {
        return create(path, true);
    }

    public static Path temporaryDirectory(String prefix) throws IOException {
        return createDirectory(Path.of(System.getProperty("java.io.tmpdir")).resolve(prefix + UUID.randomUUID()));
    }

    public static Path temporaryFile(Path directory, String prefix, String suffix) throws IOException {
        return createFile(directory.resolve(prefix + UUID.randomUUID() + suffix));
    }

    public static long requireFile(Path path) throws IOException {
        return check(path, false);
    }

    public static void requireDirectory(Path path) throws IOException {
        check(path, true);
    }

    private static boolean posix(Path path) {
        return Files.getFileAttributeView(path, PosixFileAttributeView.class, NOFOLLOW_LINKS) != null;
    }

    private static long check(Path path, boolean directory) throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (directory ? !attrs.isDirectory() : !attrs.isRegularFile())
            throw new IOException("Unexpected private path type");
        if (posix(path)) {
            var uid = (Number) Files.getAttribute(path, "unix:uid", NOFOLLOW_LINKS);
            if (uid.longValue() != new UnixSystem().getUid()
                    || !Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).equals(
                            PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------")))
                throw new IOException("Private path requires exclusive owner permissions");
        } else {
            var view = aclView(path);
            verifyAcl(currentUser(path), view.getOwner(), view.getAcl());
        }
        return attrs.size();
    }

    private static AclFileAttributeView aclView(Path path) throws IOException {
        var view = Files.getFileAttributeView(path, AclFileAttributeView.class, NOFOLLOW_LINKS);
        if (view == null) throw new IOException("File system cannot enforce private access");
        return view;
    }

    private static UserPrincipal currentUser(Path path) throws IOException {
        var account = new NTSystem();
        return path.getFileSystem().getUserPrincipalLookupService()
                .lookupPrincipalByName(account.getDomain() + "\\" + account.getName());
    }

    static void verifyAcl(UserPrincipal current, UserPrincipal owner, List<AclEntry> acl) throws IOException {
        if (!current.equals(owner)) throw new IOException("Unexpected private path owner");
        var granted = EnumSet.noneOf(AclEntryPermission.class);
        for (var entry : acl) {
            if (entry.type() != AclEntryType.ALLOW) continue;
            if (!owner.equals(entry.principal())) throw new IOException("Private path has shared permissions");
            if (!entry.flags().contains(AclEntryFlag.INHERIT_ONLY)) granted.addAll(entry.permissions());
        }
        if (!granted.contains(READ_DATA) || !granted.contains(WRITE_DATA))
            throw new IOException("Missing owner permissions");
    }

    private static Path create(Path path, boolean directory) throws IOException {
        FileAttribute<?> attribute;
        List<AclEntry> acl = null;
        if (posix(path)) {
            attribute = PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
        } else {
            aclView(path);
            var grant = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(currentUser(path))
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class));
            if (directory) grant.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
            var entries = List.of(grant.build());
            acl = entries;
            attribute = new FileAttribute<List<AclEntry>>() {
                public String name() { return "acl:acl"; }
                public List<AclEntry> value() { return entries; }
            };
        }
        if (directory) Files.createDirectory(path, attribute);
        else Files.createFile(path, attribute);
        try {
            // NTFS can add inherited grants. Remove them and verify before any bytes are written.
            if (acl != null) aclView(path).setAcl(acl);
            check(path, directory);
            return path;
        } catch (IOException | RuntimeException rejected) {
            try { Files.deleteIfExists(path); }
            catch (IOException cleanup) { rejected.addSuppressed(cleanup); }
            throw rejected;
        }
    }
}
