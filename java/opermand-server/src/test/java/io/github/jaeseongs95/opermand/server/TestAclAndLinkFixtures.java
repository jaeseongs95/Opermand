package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * OS-neutral filesystem test fixtures for {@code opermand-server} using standard Java NIO views and EAFP link creation.
 */
public final class TestAclAndLinkFixtures {

    private TestAclAndLinkFixtures() {
    }

    /** Widens an owner-only file so a non-owner principal has read access, using standard POSIX or ACL views without external binaries. */
    public static void widenFileReadPermission(Path file) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(file, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            posix.setPermissions(PosixFilePermissions.fromString("rw-r--r--"));
            return;
        }
        AclFileAttributeView aclView = Files.getFileAttributeView(file, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        assertThat(aclView).as("expected POSIX or ACL file attribute view for %s", file).isNotNull();
        UserPrincipal owner = aclView.getOwner();
        UserPrincipal nonOwner = findNonOwnerPrincipal(file, owner);
        List<AclEntry> widened = new ArrayList<>(aclView.getAcl());
        widened.add(AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(nonOwner)
            .setPermissions(AclEntryPermission.READ_DATA)
            .build());
        aclView.setAcl(widened);
    }

    private static UserPrincipal findNonOwnerPrincipal(Path file, UserPrincipal owner) throws IOException {
        for (Path cursor = file.toAbsolutePath().normalize().getParent(); cursor != null; cursor = cursor.getParent()) {
            AclFileAttributeView ancestorAcl = Files.getFileAttributeView(cursor, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (ancestorAcl == null) {
                continue;
            }
            for (AclEntry entry : ancestorAcl.getAcl()) {
                if (!entry.principal().equals(owner)) {
                    return entry.principal();
                }
            }
        }
        throw new IllegalStateException("No non-owner UserPrincipal found in ancestor ACLs of " + file);
    }

    /** Creates a directory symlink via NIO, falling back to an NTFS junction only when an ACL-only non-POSIX filesystem forbids unprivileged symlinks. */
    public static Path createDirectoryLink(Path link, Path target) throws IOException, InterruptedException {
        try {
            Files.createSymbolicLink(link, target);
            return link;
        } catch (UnsupportedOperationException | IOException e) {
            if (!Files.getFileStore(target).supportsFileAttributeView("acl")
                || FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                throw e;
            }
            return createNtfsJunction(link, target);
        }
    }

    /** Creates an unprivileged Windows NTFS junction through the single isolated fixture boundary. */
    public static Path createNtfsJunction(Path link, Path target) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toAbsolutePath().toString(), target.toAbsolutePath().toString())
            .redirectErrorStream(true)
            .start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as("mklink /J output: %s", out).isZero();
        return link;
    }
}
