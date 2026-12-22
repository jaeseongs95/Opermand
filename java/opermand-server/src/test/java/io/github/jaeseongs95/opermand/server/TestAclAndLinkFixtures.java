package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.Closeable;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ExecutionException;

/**
 * OS-neutral filesystem test fixtures for {@code opermand-server} using standard Java NIO views and EAFP link creation.
 */
public final class TestAclAndLinkFixtures {

    static final int MAX_MKLINK_OUTPUT_BYTES = 64 * 1024;
    private static final String UNSAFE_CMD_CHARS = "&|^<>%!\"();,=";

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
            Path ancestor = existingAncestor(target);
            if (!Files.getFileStore(ancestor).supportsFileAttributeView("acl")
                || FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                throw e;
            }
            return createNtfsJunction(link, target);
        }
    }

    static Path existingAncestor(Path path) {
        Path cursor = path.toAbsolutePath().normalize();
        while (cursor != null
            && !Files.isDirectory(cursor, LinkOption.NOFOLLOW_LINKS)
            && !Files.isRegularFile(cursor, LinkOption.NOFOLLOW_LINKS)) {
            cursor = cursor.getParent();
        }
        if (cursor == null) {
            throw new IllegalArgumentException("No existing ancestor directory found for " + path);
        }
        return cursor;
    }

    /** Creates an unprivileged Windows NTFS junction through the single isolated fixture boundary. */
    public static Path createNtfsJunction(Path link, Path target) throws IOException, InterruptedException {
        String safeLink = requireSafeCmdPath(link, "junction");
        String safeTarget = requireSafeCmdPath(target, "target");
        String cmdExe = resolveCmdExecutable();
        Process p = new ProcessBuilder(cmdExe, "/d", "/c", "mklink", "/J", safeLink, safeTarget)
            .redirectErrorStream(true)
            .start();
        FutureTask<BoundedOutput> drainTask = new FutureTask<>(() -> {
            try (InputStream in = p.getInputStream()) {
                return readBoundedOutput(in, MAX_MKLINK_OUTPUT_BYTES);
            }
        });
        Thread drainer = Thread.ofVirtual().start(drainTask);
        try {
            p.getOutputStream().close();
            boolean finished = p.waitFor(10, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(2, TimeUnit.SECONDS);
                drainTask.cancel(true);
            }
            String out = awaitDrainedOutput(drainTask, finished);
            assertThat(finished).as("mklink /J timed out; output: %s", out).isTrue();
            assertThat(p.exitValue()).as("mklink /J output: %s", out).isZero();
            assertThat(Files.exists(link, LinkOption.NOFOLLOW_LINKS))
                .as("mklink /J did not create junction at %s; output: %s", link, out)
                .isTrue();
            BasicFileAttributes attrs = Files.readAttributes(link, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            assertThat(attrs.isOther() || attrs.isSymbolicLink())
                .as("mklink /J target at %s is not a reparse point/link", link)
                .isTrue();
            return link;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ex;
        } finally {
            if (p.isAlive()) {
                p.destroyForcibly();
                waitForQuietly(p, 2L, TimeUnit.SECONDS);
            }
            drainTask.cancel(true);
            drainer.interrupt();
            closeQuietly(p.getOutputStream());
            closeQuietly(p.getInputStream());
            closeQuietly(p.getErrorStream());
            joinQuietly(drainer, 2_000L);
        }
    }

    record BoundedOutput(String text, boolean truncated) {
    }

    static BoundedOutput readBoundedOutput(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 4096));
        byte[] buf = new byte[4096];
        boolean truncated = false;
        int read;
        while (!Thread.currentThread().isInterrupted() && (read = in.read(buf)) >= 0) {
            int remaining = maxBytes - out.size();
            if (remaining > 0) {
                int toWrite = Math.min(read, remaining);
                out.write(buf, 0, toWrite);
                if (read > remaining) {
                    truncated = true;
                }
            } else if (read > 0) {
                truncated = true;
            }
        }
        String text = out.toString(StandardCharsets.UTF_8);
        if (truncated) {
            text = text + "\n...[truncated at " + maxBytes + " bytes]";
        }
        return new BoundedOutput(text, truncated);
    }

    private static String awaitDrainedOutput(FutureTask<BoundedOutput> drainTask, boolean finished) {
        if (!finished) {
            return "";
        }
        try {
            return drainTask.get(2L, TimeUnit.SECONDS).text();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return "";
        } catch (ExecutionException | TimeoutException | java.util.concurrent.CancellationException ex) {
            return "";
        }
    }

    static String requireSafeCmdPath(Path path, String role) {
        String text = path.toAbsolutePath().normalize().toString();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c <= 0x1F || c == 0x7F || UNSAFE_CMD_CHARS.indexOf(c) >= 0) {
                throw new IllegalArgumentException(
                    "Refusing unsafe cmd.exe character in " + role + " path at index " + i);
            }
        }
        return text;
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

    private static void waitForQuietly(Process process, long timeout, TimeUnit unit) {
        try {
            process.waitFor(timeout, unit);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinQuietly(Thread thread, long timeoutMillis) {
        try {
            thread.join(timeoutMillis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Best-effort test helper stream cleanup.
        }
    }
}
