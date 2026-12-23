package com.hungerbridge.common;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Files only the server's own user may read (secrets, audit log). On POSIX file systems they
 * are created with those permissions, so there is no moment at which others can open them; on
 * Windows an owner-only ACL is set right after creation, before any content is written.
 */
public final class PrivateFiles {

    private static final Set<PosixFilePermission> FILE = PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> DIRECTORY = PosixFilePermissions.fromString("rwx------");

    private PrivateFiles() {}

    /** Creates {@code dir} (and its parents) or restricts the existing one. */
    public static void createDirectory(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            if (dir.getParent() != null) Files.createDirectories(dir.getParent());
            try {
                if (posix(dir.toAbsolutePath().getParent())) Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(DIRECTORY));
                else Files.createDirectory(dir);
            } catch (FileAlreadyExistsException e) {
                if (!Files.isDirectory(dir)) throw e;
            }
        }
        restrict(dir, DIRECTORY);
    }

    /** Creates {@code file} empty, or restricts the existing one. */
    public static void createFile(Path file) throws IOException {
        if (!Files.exists(file)) {
            try {
                if (posix(file.toAbsolutePath().getParent())) Files.createFile(file, PosixFilePermissions.asFileAttribute(FILE));
                else Files.createFile(file);
            } catch (FileAlreadyExistsException e) {
                // created by someone else in the meantime
            }
        }
        restrict(file, FILE);
    }

    /** Replaces {@code file} in one step: a crash leaves the old or the new content, never a part. */
    public static void write(Path file, byte[] content) throws IOException {
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(temp);
        createFile(temp);
        try {
            try (FileChannel out = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) out.write(buffer);
                out.force(true);
            }
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static boolean posix(Path path) {
        return path != null && Files.getFileAttributeView(path, PosixFileAttributeView.class) != null;
    }

    private static void restrict(Path path, Set<PosixFilePermission> permissions) throws IOException {
        if (posix(path)) {
            if (!Files.getPosixFilePermissions(path).equals(permissions)) Files.setPosixFilePermissions(path, permissions);
            return;
        }
        // Directories keep their ACL: the server's own files in them are restricted one by one.
        AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (acl == null || Files.isDirectory(path)) return;
        List<AclEntry> ownerOnly = List.of(AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(acl.getOwner())
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .build());
        if (!acl.getAcl().equals(ownerOnly)) acl.setAcl(ownerOnly);
    }
}
