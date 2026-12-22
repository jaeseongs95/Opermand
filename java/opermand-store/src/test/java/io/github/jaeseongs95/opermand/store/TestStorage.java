package io.github.jaeseongs95.opermand.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileStore;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.jspecify.annotations.NonNull;

import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;

/**
 * What the file tests of the store need to stand in for the product's wiring: the {@link PrivateStorages} with both rules, a way to open a folder or a file to other
 * accounts (the product does not refuse what exists, decision, so the tests make wide paths on purpose), and the check that a path that the product created is
 * private to its owner. That check is a test tool: the product does not look at who may use an existing path.
 */
public final class TestStorage {

    private static final Set<PosixFilePermission> GROUP_AND_OTHERS = Set.of(PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
        PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE);
    private static final Set<AclEntryPermission> DATA_ACCESS = EnumSet.of(AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA,
        AclEntryPermission.WRITE_ACL, AclEntryPermission.WRITE_OWNER);

    private TestStorage() {
    }

    /**
     * Asserts that a file-system ability ({@code posix}, {@code links}, or {@code acl}) is available when a test tagged {@code fs-<ability>} runs.
     * Tests for unsupported abilities are excluded by Gradle via JUnit Platform tags instead of skipped via {@code Assumptions.assumeTrue}.
     */
    public static void requireAbility(String ability, boolean available, String message) {
        assertThat(available).as("this test requires file-system ability '%s' (%s)", ability, message).isTrue();
    }

    private static final Pattern SID_PATTERN = Pattern.compile("S-1-[0-9]+(-[0-9]+)+");
    private static final long SID_TIMEOUT_SECONDS = 5L;
    private static final long JUNCTION_TIMEOUT_SECONDS = 10L;
    private static final int MAX_STREAM_BYTES = 64 * 1024;
    private static final Pattern CMD_META_PATTERN = Pattern.compile("[&|^<>%!\"();,=\\x00-\\x1F\\x7F]");
    private static final Map<String, String> SID_ACCOUNT_CACHE = new ConcurrentHashMap<>();

    /** Captured stdout and stderr (each bounded to 64 KiB) from a SID lookup subprocess probe. */
    public record SidLookupProbeResult(String stdout, String stderr) {
    }

    /** Both rules, in the order of the product ({@code @Order}): permission bits first. */
    public static PrivateStorages rules() {
        return new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
    }

    /**
     * Resolves a Windows well-known SID to its localized {@code NTAccount} name via .NET {@code SecurityIdentifier.Translate} with separated stdout/stderr, a 5-second timeout,
     * no silent English fallback, and no caching of failures.
     */
    public static String resolveWellKnownSid(String sid) {
        if (sid == null || !SID_PATTERN.matcher(sid).matches()) {
            throw new IllegalArgumentException("Invalid Windows SID: " + sid);
        }
        String cached = SID_ACCOUNT_CACHE.get(sid);
        if (cached != null) {
            return cached;
        }
        String resolved = translateWellKnownSid(sid, false).stdout();
        SID_ACCOUNT_CACHE.put(sid, resolved);
        return resolved;
    }

    /**
     * Resolves a well-known SID bypassing the cache while forcing a fixed stderr diagnostic line, returning both
     * separated streams so tests can prove stderr was genuinely emitted and remained isolated from stdout.
     */
    public static SidLookupProbeResult resolveWellKnownSidUncachedWithStderrProbeResult(String sid) {
        if (sid == null || !SID_PATTERN.matcher(sid).matches()) {
            throw new IllegalArgumentException("Invalid Windows SID: " + sid);
        }
        return translateWellKnownSid(sid, true);
    }

    /** Resolves a Windows well-known SID to a {@link UserPrincipal} on the path's file system. */
    public static UserPrincipal lookupBySid(Path anyPath, String sid) throws IOException {
        String account = resolveWellKnownSid(sid);
        return anyPath.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(account);
    }

    private static SidLookupProbeResult translateWellKnownSid(String sid, boolean emitStderrProbe) {
        Process process;
        try {
            String preamble = emitStderrProbe ? "[Console]::Error.WriteLine('noise-on-stderr'); " : "";
            process = new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-Command",
                "[Console]::OutputEncoding=[Text.Encoding]::UTF8; " + preamble
                    + "(New-Object System.Security.Principal.SecurityIdentifier('" + sid
                    + "')).Translate([System.Security.Principal.NTAccount]).Value")
                .redirectErrorStream(false)
                .start();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to invoke Windows SID translation for " + sid, e);
        }
        StreamCollector stdoutCollector = startStreamCollector(process.getInputStream(), "sid-stdout");
        StreamCollector stderrCollector = startStreamCollector(process.getErrorStream(), "sid-stderr");
        try {
            closeQuietly(process.getOutputStream());
            if (!process.waitFor(SID_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                throw new IllegalStateException("Timed out translating Windows SID " + sid + " after " + SID_TIMEOUT_SECONDS + "s");
            }
            String stdout = stdoutCollector.await("stdout for SID " + sid).trim();
            String stderr = stderrCollector.await("stderr for SID " + sid).trim();
            int exit = process.exitValue();
            if (exit != 0 || stdout.isEmpty() || stdout.contains("\n") || stdout.contains("\r")) {
                throw new IllegalStateException("Failed to translate Windows SID " + sid + " (exit=" + exit + ", stderr=" + stderr + ")");
            }
            return new SidLookupProbeResult(stdout, stderr);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while translating Windows SID " + sid, e);
        } finally {
            cleanupProcessAndCollectors(process, stdoutCollector, stderrCollector);
        }
    }

    /** Reads {@code in} as UTF-8 while capping retained bytes to 64 KiB and draining excess bytes to avoid pipe deadlocks. */
    public static String readStreamUtf8(InputStream in) {
        try (in) {
            ByteArrayOutputStream retained = new ByteArrayOutputStream(1024);
            byte[] buffer = new byte[4096];
            boolean truncated = false;
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted()) {
                    truncated = true;
                    break;
                }
                int remaining = MAX_STREAM_BYTES - retained.size();
                if (remaining > 0) {
                    int toCopy = Math.min(read, remaining);
                    retained.write(buffer, 0, toCopy);
                    if (toCopy < read) {
                        truncated = true;
                    }
                } else {
                    truncated = true;
                }
            }
            String text = retained.toString(StandardCharsets.UTF_8);
            return truncated ? text + "\n...[truncated after " + MAX_STREAM_BYTES + " bytes]" : text;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read helper process stream", e);
        }
    }

    private static UserPrincipal ownerRights(Path anyPath) throws IOException {
        return lookupBySid(anyPath, "S-1-3-4");
    }

    /**
     * A principal that the product must not let in, looked up by well-known Windows SID S-1-1-0 (Everyone).
     */
    public static UserPrincipal outsider(Path anyPath) throws IOException {
        return lookupBySid(anyPath, "S-1-1-0");
    }

    /**
     * Lets everybody read and write the folder or the file: group and others bits on a posix store, an ALLOW entry for {@link #outsider} on an acl store. On a folder of an acl
     * store the entry is inheritable (FILE_INHERIT, DIRECTORY_INHERIT), so what is made in the folder by a plain call inherits it, which is how a volume that hands Users or
     * Authenticated Users modify rights to every folder behaves; {@link #assertTheOpenEntryIsInherited} checks that this condition is real.
     */
    public static void openUp(Path path) throws IOException {
        FileStore store = Files.getFileStore(path);
        if (store.supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(Files.isDirectory(path) ? "rwxrwxrwx" : "rw-rw-rw-"));
        } else if (store.supportsFileAttributeView("acl")) {
            AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
            List<AclEntry> acl = new ArrayList<>(view.getAcl());
            AclEntry.Builder entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(outsider(path))
                .setPermissions(AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA, AclEntryPermission.READ_ATTRIBUTES,
                    AclEntryPermission.READ_ACL, AclEntryPermission.SYNCHRONIZE);
            if (Files.isDirectory(path)) {
                entry.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
            }
            acl.addFirst(entry.build());
            view.setAcl(acl);
        } else {
            throw new IllegalStateException("The file store has neither the posix nor the acl view");
        }
    }

    /**
     * The precondition of on an acl store: a file made in the opened-up folder by a plain call inherits the entry of {@link #outsider}. Without it a test that
     * asserts "the created path has no entry for others" would pass for an implementation that only adds owner entries to the inherited list. A posix store has nothing to inherit.
     */
    public static void assertTheOpenEntryIsInherited(Path openFolder) throws IOException {
        if (!Files.getFileStore(openFolder).supportsFileAttributeView("acl")) {
            return;
        }
        UserPrincipal outsider = outsider(openFolder);
        Path plain = Files.createFile(openFolder.resolve("made-by-a-plain-call-" + System.nanoTime()));
        try {
            assertThat(Files.getFileAttributeView(plain, AclFileAttributeView.class).getAcl()).as("the plain file in %s inherits the entry for others", openFolder)
                .anyMatch(entry -> entry.principal().equals(outsider));
        } finally {
            Files.delete(plain);
        }
    }

    /**
     * Fails the test when the access control list of the path has an entry for {@link #outsider} (the group that the opened-up parent granted), whether the entry was made for
     * the path or inherited from its parent: an implementation that keeps the inherited list and only adds the owner's entries fails here. A posix store is checked by its bits.
     */
    public static void assertNoEntryForOthers(Path path) throws IOException {
        if (Files.getFileStore(path).supportsFileAttributeView("acl")) {
            UserPrincipal outsider = outsider(path);
            assertThat(Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).getAcl()).as("the list of %s", path)
                .noneMatch(entry -> entry.principal().equals(outsider));
        } else {
            assertOwnerOnly(path);
        }
    }

    /**
     * Makes the existing folder one in which nothing can be made private: its list gets an entry that denies the owner-rights group (the well-known S-1-3-4, the implicit rights
     * of the owner) the right to change the list and the owner, and that entry is INHERIT_ONLY, so it applies to what is made in the folder and not to the folder itself. The
     * second entry is full control for the owner, which includes deleting children. The folder itself is therefore never locked: the account that made it can change its list,
     * undo the denial ({@link #undoTheDenial}) or delete the folder and everything below it without undoing anything ({@link #deleteTree}), which is what keeps a test that dies
     * before its cleanup from leaving a folder that nobody can delete. Acl stores only.
     */
    public static void forbidChangingTheListOfWhatIsMadeIn(Path folder) throws IOException {
        UserPrincipal ownerRights = ownerRights(folder);
        AclFileAttributeView view = Files.getFileAttributeView(folder, AclFileAttributeView.class);
        List<AclEntry> acl = List.of(
            AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(ownerRights).setPermissions(AclEntryPermission.WRITE_ACL, AclEntryPermission.WRITE_OWNER)
                .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.INHERIT_ONLY).build(),
            AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(view.getOwner()).setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT).build());
        view.setAcl(acl);
    }

    /**
     * Like {@link #forbidChangingTheListOfWhatIsMadeIn} and, in addition, nothing made in the folder can be deleted by the owner: the full control of the owner leaves out DELETE
     * and DELETE_CHILD, so a call that made something and has to remove it again fails to remove it. The folder itself can still be changed by its owner:
     * {@link #undoTheDenial} gives the full control back (DELETE_CHILD included), after which {@link #deleteTree} deletes everything. Acl stores only.
     */
    public static void forbidDeletingWhatIsMadeIn(Path folder) throws IOException {
        UserPrincipal ownerRights = ownerRights(folder);
        AclFileAttributeView view = Files.getFileAttributeView(folder, AclFileAttributeView.class);
        Set<AclEntryPermission> withoutDelete = EnumSet.complementOf(EnumSet.of(AclEntryPermission.DELETE, AclEntryPermission.DELETE_CHILD));
        List<AclEntry> acl = List.of(
            AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(ownerRights).setPermissions(AclEntryPermission.WRITE_ACL, AclEntryPermission.WRITE_OWNER)
                .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.INHERIT_ONLY).build(),
            AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(view.getOwner()).setPermissions(withoutDelete)
                .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT).build());
        view.setAcl(acl);
    }

    /**
     * Asserts that deletion is blocked in a folder prepared by {@link #forbidDeletingWhatIsMadeIn}: a probe file is created
     * and deleted, and the test fails if the current account bypassed the ACL restriction (tests requiring a non-bypassing
     * account are tagged {@code fs-acl-delete-blocked} and selected by Gradle rather than skipped via {@code Assumptions}).
     */
    public static void assumeDeletingIsBlockedIn(Path folder) throws IOException {
        Path probe = Files.createFile(folder.resolve("probe-" + System.nanoTime()));
        boolean blocked;
        try {
            Files.delete(probe);
            blocked = false;
        } catch (IOException e) {
            blocked = true;
        }
        assertThat(blocked).as("this test is tagged fs-acl-delete-blocked and requires a non-bypassing account").isTrue();
    }

    /** Takes the denial of {@link #forbidChangingTheListOfWhatIsMadeIn} away again: the list of the folder is full control for the owner, inheritable. What was made in it before keeps what it inherited. */
    public static void undoTheDenial(Path folder) throws IOException {
        AclFileAttributeView view = Files.getFileAttributeView(folder, AclFileAttributeView.class);
        view.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(view.getOwner()).setPermissions(EnumSet.allOf(AclEntryPermission.class))
            .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT).build()));
    }

    /** Deletes the folder and everything below it, following no link, and fails the test when something stays: the proof that the account can delete what it made. */
    public static void deleteTree(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public @NonNull FileVisitResult visitFile(@NonNull Path file, @NonNull BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public @NonNull FileVisitResult postVisitDirectory(@NonNull Path folder, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(folder);
                return FileVisitResult.CONTINUE;
            }
        });
        assertThat(Files.exists(root, LinkOption.NOFOLLOW_LINKS)).as("%s is deleted", root).isFalse();
    }

    /**
     * Fails the test when somebody besides the owner (and, on an acl store, the system account and the Administrators group) may use the path: group or others bits on a
     * posix store, an ALLOW entry that gives data access or the right to change the list or the owner to another principal on an acl store. Principals are compared as
     * objects, not by name, which differs between the languages of Windows.
     */
    public static void assertOwnerOnly(Path path) throws IOException {
        FileStore store = Files.getFileStore(path);
        if (store.supportsFileAttributeView("posix")) {
            assertThat(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)).as("the permissions of %s", path).doesNotContainAnyElementsOf(GROUP_AND_OTHERS);
            return;
        }
        AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        assertThat(view).as("the acl view of %s", path).isNotNull();
        Set<UserPrincipal> allowed = new HashSet<>();
        allowed.add(view.getOwner());
        allowed.add(lookupBySid(path, "S-1-5-18"));
        allowed.add(lookupBySid(path, "S-1-5-32-544"));
        for (AclEntry entry : view.getAcl()) {
            if (entry.type() == AclEntryType.ALLOW && entry.permissions().stream().anyMatch(DATA_ACCESS::contains)) {
                assertThat(allowed).as("the entry %s of %s", entry, path).contains(entry.principal());
            }
        }
    }

    /**
     * A readable, non-empty regular file that the account of the test does not own, found near the top of the roots of the file system of the machine (a system file: owned
     * by root on Linux, by the system on Windows). Fails the test when none is found, so the test never passes by not running.
     */
    public static Path foreignOwnedFile() throws IOException {
        Path probe = Files.createTempFile("portal-owner-probe", ".tmp");
        UserPrincipal me;
        try {
            me = Files.getOwner(probe);
        } finally {
            Files.delete(probe);
        }
        for (Path root : FileSystems.getDefault().getRootDirectories()) {
            Optional<Path> found = foreignFileNear(root, me);
            if (found.isPresent()) {
                // Written to the standard output of the test (it is in the JUnit XML of the run), so that a CI log shows which system file stood in for a key of another owner.
                System.out.println("the file of another owner is " + found.get() + " (owner " + Files.getOwner(found.get()).getName() + ")");
                return found.get();
            }
        }
        throw new IllegalStateException("No readable non-empty file owned by another account was found near the top of any root of the file system");
    }

    private static final Set<String> EXCLUDED_STORE_TYPES = Set.of(
        "proc", "sysfs", "devtmpfs", "devpts", "tmpfs", "cgroup", "cgroup2",
        "debugfs", "tracefs", "securityfs", "pstore", "mqueue", "hugetlbfs",
        "autofs", "fusectl", "configfs", "efivarfs", "bpf",
        "nfs", "nfs4", "cifs", "smb3", "sshfs", "9p");
    private static final Set<String> OVERLAY_STORE_TYPES = Set.of("overlay", "overlayfs");
    private static final Set<String> EXCLUDED_ROOT_DIRS = Set.of("proc", "sys", "dev", "run", "mnt", "media");

    private static boolean isOverlayStore(FileStore store) {
        String type = store.type();
        return type != null && OVERLAY_STORE_TYPES.contains(type.toLowerCase(Locale.ROOT));
    }

    static boolean isCandidateStore(FileStore entryStore, FileStore rootStore, boolean regularFile) {
        String entryType = entryStore.type();
        if (entryType != null && EXCLUDED_STORE_TYPES.contains(entryType.toLowerCase(Locale.ROOT))) {
            return false;
        }
        if (entryStore.equals(rootStore)) {
            return true;
        }
        return regularFile && isOverlayStore(rootStore);
    }

    private static boolean onStoreOf(Path entry, FileStore rootStore) {
        boolean regularFile = Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS);
        try {
            return isCandidateStore(Files.getFileStore(entry), rootStore, regularFile);
        } catch (IOException e) {
            // In Linux OverlayFS containers, unmodified lower-layer regular files report the backing filesystem's st_dev,
            // which may not appear in the container's mount table and causes Files.getFileStore to throw IOException.
            return regularFile && isOverlayStore(rootStore) && !(e instanceof AccessDeniedException);
        }
    }

    private static boolean isExcludedRootDirectory(Path folder, Path root, Path entry) {
        if (!folder.equals(root)) {
            return false;
        }
        Path name = entry.getFileName();
        return name != null && EXCLUDED_ROOT_DIRS.contains(name.toString());
    }

    private static Optional<Path> foreignFileNear(Path root, UserPrincipal me) {
        FileStore rootStore;
        try {
            rootStore = Files.getFileStore(root);
        } catch (IOException e) {
            return Optional.empty(); // a root that cannot be read (an empty drive) has no such file
        }
        Deque<Path> folders = new ArrayDeque<>(List.of(root));
        for (int visited = 0; !folders.isEmpty() && visited < 400; visited++) {
            Path folder = folders.poll();
            List<Path> entries;
            try (Stream<Path> listed = Files.list(folder)) {
                entries = listed.toList();
            } catch (IOException e) {
                continue; // a folder that the account may not list is not where the file is; the next folder is tried
            }
            for (Path entry : entries) {
                if (isExcludedRootDirectory(folder, root, entry)) {
                    continue;
                }
                if (!onStoreOf(entry, rootStore)) {
                    continue; // a virtual or network file system (proc, sys, tmpfs, a mounted share) is not a candidate
                }
                if (isForeignReadableFile(entry, me)) {
                    return Optional.of(entry);
                }
                if (folder.getNameCount() < 2 && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    folders.add(entry);
                }
            }
        }
        return Optional.empty();
    }

    private static boolean isForeignReadableFile(Path entry, UserPrincipal me) {
        try {
            return Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(entry) && Files.size(entry) > 0 && !me.equals(Files.getOwner(entry));
        } catch (IOException e) {
            return false; // an entry whose size or owner cannot be read is not a candidate
        }
    }

    /** Creates a directory symlink via NIO, falling back to an NTFS junction only when an ACL-only non-POSIX filesystem forbids unprivileged symlinks. */
    public static Path createDirectoryLink(Path link, Path target) throws IOException, InterruptedException {
        try {
            Files.createSymbolicLink(link, target);
            return link;
        } catch (UnsupportedOperationException | IOException e) {
            FileStore store = fileStoreOfExistingAncestor(target);
            if (store == null || !store.supportsFileAttributeView("acl")
                || FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                throw e;
            }
            return createNtfsJunction(link, target);
        }
    }

    public static FileStore fileStoreOfExistingAncestor(Path path) throws IOException {
        for (Path cursor = path.toAbsolutePath().normalize(); cursor != null; cursor = cursor.getParent()) {
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                return Files.getFileStore(cursor);
            }
        }
        return null;
    }

    /** Creates an unprivileged Windows NTFS junction through the single isolated fixture boundary. */
    public static Path createNtfsJunction(Path link, Path target) throws IOException, InterruptedException {
        Path absLink = link.toAbsolutePath();
        Path absTarget = target.toAbsolutePath();
        rejectCmdMetacharacters(absLink.toString(), "link");
        rejectCmdMetacharacters(absLink.normalize().toString(), "link");
        rejectCmdMetacharacters(absTarget.toString(), "target");
        String linkStr = absLink.normalize().toString();
        String targetStr = absTarget.normalize().toString();
        rejectCmdMetacharacters(targetStr, "target");
        Path cmdExe = resolveCmdExecutable(System.getenv("SystemRoot"));
        Process p = new ProcessBuilder(cmdExe.toString(), "/d", "/c", "mklink", "/J", linkStr, targetStr)
            .redirectErrorStream(false)
            .start();
        StreamCollector stdoutCollector = startStreamCollector(p.getInputStream(), "mklink-stdout");
        StreamCollector stderrCollector = startStreamCollector(p.getErrorStream(), "mklink-stderr");
        try {
            closeQuietly(p.getOutputStream());
            boolean finished = p.waitFor(JUNCTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(2, TimeUnit.SECONDS);
                throw new IOException("mklink /J timed out after " + JUNCTION_TIMEOUT_SECONDS + "s (stdout="
                    + stdoutCollector.awaitBestEffort() + ", stderr=" + stderrCollector.awaitBestEffort() + ")");
            }
            String out = stdoutCollector.awaitBestEffort();
            String err = stderrCollector.awaitBestEffort();
            if (p.exitValue() != 0) {
                throw new IOException("mklink /J failed (exit=" + p.exitValue() + ", stdout=" + out + ", stderr=" + err + ")");
            }
            BasicFileAttributes attrs = Files.readAttributes(absLink, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isOther() && !attrs.isSymbolicLink()) {
                throw new IOException("mklink /J exited 0 but did not create a junction or link at " + absLink);
            }
            return link;
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            cleanupProcessAndCollectors(p, stdoutCollector, stderrCollector);
        }
    }

    private static void rejectCmdMetacharacters(String value, String label) {
        if (CMD_META_PATTERN.matcher(value).find()) {
            throw new IllegalArgumentException("Refusing to pass cmd.exe metacharacter in junction " + label + " path: " + value);
        }
    }

    public static Path resolveCmdExecutable(String systemRoot) throws IOException {
        if (systemRoot == null || systemRoot.isBlank()) {
            throw new IOException("SystemRoot environment variable is unset; refusing PATH lookup for cmd.exe");
        }
        rejectCmdMetacharacters(systemRoot, "SystemRoot");
        Path rootPath = Path.of(systemRoot);
        if (!rootPath.isAbsolute()) {
            throw new IOException("SystemRoot environment variable must be an absolute path: " + systemRoot);
        }
        Path candidate = rootPath.resolve("System32").resolve("cmd.exe").toAbsolutePath().normalize();
        rejectCmdMetacharacters(candidate.toString(), "cmd.exe");
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("cmd.exe not found at expected system path: " + candidate);
        }
        return candidate;
    }

    private static final class StreamCollector {
        private final Thread thread;
        private final AtomicReference<String> value = new AtomicReference<>("");
        private final AtomicReference<RuntimeException> error = new AtomicReference<>();

        private StreamCollector(Thread thread) {
            this.thread = thread;
        }

        String await(String streamLabel) {
            try {
                thread.join(2_000L);
            } catch (InterruptedException e) {
                thread.interrupt();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for " + streamLabel, e);
            }
            if (thread.isAlive()) {
                thread.interrupt();
                throw new IllegalStateException("Timed out waiting for " + streamLabel);
            }
            RuntimeException failure = error.get();
            if (failure != null) {
                throw new IllegalStateException("Failed reading " + streamLabel, failure);
            }
            return value.get();
        }

        String awaitBestEffort() {
            try {
                thread.join(2_000L);
            } catch (InterruptedException e) {
                thread.interrupt();
                Thread.currentThread().interrupt();
                return "<interrupted>";
            }
            if (thread.isAlive()) {
                thread.interrupt();
                return "<stream-read-timeout>";
            }
            RuntimeException failure = error.get();
            return failure != null ? "<unavailable: " + failure.getClass().getSimpleName() + ">" : value.get();
        }

        void cancelAndJoin() {
            thread.interrupt();
            if (!thread.isAlive()) {
                return;
            }
            boolean wasInterrupted = Thread.interrupted();
            try {
                thread.join(2_000L);
            } catch (InterruptedException e) {
                wasInterrupted = true;
            } finally {
                if (wasInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static StreamCollector startStreamCollector(InputStream stream, String name) {
        AtomicReference<StreamCollector> holder = new AtomicReference<>();
        Thread thread = Thread.ofVirtual().name(name).start(() -> {
            StreamCollector collector = holder.get();
            try {
                String text = readStreamUtf8(stream);
                if (collector != null) {
                    collector.value.set(text);
                }
            } catch (RuntimeException ex) {
                if (collector != null) {
                    collector.error.set(ex);
                }
            }
        });
        StreamCollector collector = new StreamCollector(thread);
        holder.set(collector);
        return collector;
    }

    private static void cleanupProcessAndCollectors(Process process, StreamCollector stdoutCollector, StreamCollector stderrCollector) {
        if (process.isAlive()) {
            process.destroyForcibly();
            boolean wasInterrupted = Thread.interrupted();
            try {
                process.waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                wasInterrupted = true;
            } finally {
                if (wasInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        closeQuietly(process.getOutputStream());
        closeQuietly(process.getInputStream());
        closeQuietly(process.getErrorStream());
        stdoutCollector.cancelAndJoin();
        stderrCollector.cancelAndJoin();
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Best-effort test helper stream cleanup.
        }
    }
}
