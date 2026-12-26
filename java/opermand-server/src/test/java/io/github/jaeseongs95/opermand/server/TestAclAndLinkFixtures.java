package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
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

import io.github.jaeseongs95.opermand.testing.TestFsLinks;

/**
 * OS-neutral ACL test fixtures for {@code opermand-server}; directory-link and NTFS junction operations delegate to {@link TestFsLinks}.
 */
public final class TestAclAndLinkFixtures {

    static final int MAX_MKLINK_OUTPUT_BYTES = TestFsLinks.MAX_MKLINK_OUTPUT_BYTES;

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

    public static Path createDirectoryLink(Path link, Path target) throws IOException, InterruptedException {
        return TestFsLinks.createDirectoryLink(link, target);
    }

    static Path existingAncestor(Path path) {
        return TestFsLinks.existingAncestor(path);
    }

    public static Path createNtfsJunction(Path link, Path target) throws IOException, InterruptedException {
        return TestFsLinks.createNtfsJunction(link, target);
    }

    record BoundedOutput(String text, boolean truncated) {
    }

    static BoundedOutput readBoundedOutput(InputStream in, int maxBytes) throws IOException {
        TestFsLinks.BoundedOutput result = TestFsLinks.readBoundedOutput(in, maxBytes);
        return new BoundedOutput(result.text(), result.truncated());
    }

    static String requireSafeCmdPath(Path path, String role) {
        return TestFsLinks.validateJunctionPath(path, role);
    }

    static String resolveCmdExecutable() {
        return resolveCmdExecutable(System.getenv("SystemRoot"), System.getenv("WINDIR"));
    }

    static String resolveCmdExecutable(String systemRootEnv, String windirEnv) {
        String systemRoot = (systemRootEnv != null && !systemRootEnv.isBlank()) ? systemRootEnv : windirEnv;
        if (systemRoot == null || systemRoot.isBlank()) {
            throw new IllegalStateException("SystemRoot is not set; refusing bare cmd.exe lookup");
        }
        Path candidate = Path.of(systemRoot, "System32", "cmd.exe");
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("cmd.exe not found as a regular non-link file at " + candidate);
        }
        return candidate.toAbsolutePath().normalize().toString();
    }
}
