package io.github.jaeseongs95.opermand.ssh.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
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
import org.jspecify.annotations.Nullable;

import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;

/**
 * What the file tests of the profile and host key packages need to stand in for the product's wiring: the {@link PrivateFiles} with both rules, a way to open a path to
 * other accounts (the product does not refuse what exists, decision, so the tests make wide paths on purpose), the check that a path that the product created is
 * private to its owner (a test tool: the product does not look at who may use an existing path), and a file that another account owns. Both file store kinds are served by
 * the same calls, so a test runs on a volume with permission bits and on an NTFS volume without a condition (the choice is made by what the file store offers, as in the
 * product).
 */
public final class TestFiles {

    private static final Set<PosixFilePermission> GROUP_AND_OTHERS = Set.of(PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
        PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE);
    private static final Set<AclEntryPermission> DATA_ACCESS = EnumSet.of(AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA,
        AclEntryPermission.WRITE_ACL, AclEntryPermission.WRITE_OWNER);

    private TestFiles() {
    }

    /**
     * Asserts that a file-system ability ({@code posix}, {@code links}, or {@code acl}) is available when a test tagged {@code fs-<ability>} runs.
     * Tests for unsupported abilities are excluded by Gradle via JUnit Platform tags instead of skipped via {@code Assumptions.assumeTrue}.
     */
    public static void requireOrSkip(String ability, boolean available, String message) {
        assertThat(available).as("this test requires file-system ability '%s' (%s)", ability, message).isTrue();
    }

    /**
     * Whether the machine has an ability of the file system, for a test that checks one thing where it has it and another where it has not (a mode is read back where the
     * file system has permission bits, and the answer says that it cannot be where it has none): the test then runs one of its two sides on every machine, and a side is not
     * skipped. A run that names the ability in {@code portal.test.require} (the Linux CI: {@code posix,links}) fails here when the machine lacks it, instead of quietly taking
     * the side for machines without it.
     *
     * @param ability {@code posix}, {@code links} or {@code acl}
     * @param available whether the machine has it
     * @return {@code available}
     */
    public static boolean hasAbility(String ability, boolean available) {
        String required = System.getProperty("portal.test.require", "");
        if (List.of(required.split(",")).contains(ability)) {
            assertThat(available).as("this run requires the ability '%s' of the file system, and the machine lacks it", ability).isTrue();
        }
        return available;
    }

    /** Tries to make {@code link} a symbolic link to {@code target}; false where the file store or the account may not (a Windows user token), which {@link #requireOrSkip} turns into a skip or a failure. */
    public static boolean canLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    private static final Pattern SID_PATTERN = Pattern.compile("S-1-[0-9]+(-[0-9]+)+");
    private static final long SID_TIMEOUT_SECONDS = 5L;
    private static final int MAX_HELPER_OUTPUT_BYTES = 64 * 1024;
    private static final Map<String, String> SID_ACCOUNT_CACHE = new ConcurrentHashMap<>();

    /** The creator with both rules, in the order of the product. */
    public static PrivateFiles privateFiles() {
        return new PrivateFiles(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
    }

    /**
     * Resolves a Windows well-known SID to its localized {@code NTAccount} name with separated stdout/stderr, 5s timeout, no silent English fallback, and no failure caching
     * .
     */
    public static String resolveWellKnownSid(String sid) {
        if (sid == null || !SID_PATTERN.matcher(sid).matches()) {
            throw new IllegalArgumentException("Invalid Windows SID: " + sid);
        }
        String cached = SID_ACCOUNT_CACHE.get(sid);
        if (cached != null) {
            return cached;
        }
        String resolved = translateWellKnownSid(sid);
        SID_ACCOUNT_CACHE.put(sid, resolved);
        return resolved;
    }

    public static UserPrincipal lookupBySid(Path anyPath, String sid) throws IOException {
        String account = resolveWellKnownSid(sid);
        return anyPath.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(account);
    }

    private static String translateWellKnownSid(String sid) {
        try {
            String powershell = resolveWindowsSystemExecutable("System32", "WindowsPowerShell", "v1.0", "powershell.exe");
            HelperProcessStreams result = runHelperProcessSeparateStreams(
                new ProcessBuilder(powershell, "-NoProfile", "-NonInteractive", "-Command",
                    "[Console]::OutputEncoding=[Text.Encoding]::UTF8; (New-Object System.Security.Principal.SecurityIdentifier('" + sid
                        + "')).Translate([System.Security.Principal.NTAccount]).Value"),
                new byte[0],
                SID_TIMEOUT_SECONDS
            );
            if (!result.finished()) {
                throw new IllegalStateException("Timed out translating Windows SID " + sid + " after " + SID_TIMEOUT_SECONDS + "s");
            }
            String stdout = result.stdout().trim();
            String stderr = result.stderr().trim();
            if (result.exitCode() != 0 || stdout.isEmpty() || stdout.contains("\n") || stdout.contains("\r")) {
                throw new IllegalStateException("Failed to translate Windows SID " + sid + " (exit=" + result.exitCode() + ", stderr=" + stderr + ")");
            }
            return stdout;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while translating Windows SID " + sid, e);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to invoke Windows SID translation for " + sid, e);
        }
    }

    private static String readStreamBoundedUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        boolean truncated = false;
        int read;
        while ((read = in.read(chunk)) >= 0) {
            if (read == 0) {
                continue;
            }
            int remaining = MAX_HELPER_OUTPUT_BYTES - buffer.size();
            if (remaining > 0) {
                int toCopy = Math.min(remaining, read);
                buffer.write(chunk, 0, toCopy);
                if (toCopy < read) {
                    truncated = true;
                }
            } else {
                truncated = true;
            }
        }
        String text = buffer.toString(StandardCharsets.UTF_8);
        return truncated ? text + "\n<truncated>" : text;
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
     * Lets other accounts read and write the folder or the file: group and others bits on a posix store, an ALLOW entry for {@link #outsider} on an acl store. On a folder of an
     * acl store the entry is inheritable (FILE_INHERIT, DIRECTORY_INHERIT), so what is made in the folder by a plain call inherits it, which is how a volume that hands Users or
     * Authenticated Users modify rights to every folder behaves; {@link #assertTheOpenEntryIsInherited} checks that this condition is real.
     */
    public static void openUp(Path path) throws IOException {
        FileStore store = Files.getFileStore(path);
        if (store.supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(Files.isDirectory(path) ? "rwxrwxrwx" : "rw-rw-rw-"));
        } else {
            AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
            List<AclEntry> acl = new ArrayList<>(view.getAcl());
            AclEntry.Builder entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(outsider(path))
                .setPermissions(AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA, AclEntryPermission.READ_DATA, AclEntryPermission.READ_ATTRIBUTES,
                    AclEntryPermission.READ_ACL, AclEntryPermission.SYNCHRONIZE);
            if (Files.isDirectory(path)) {
                entry.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
            }
            acl.addFirst(entry.build());
            view.setAcl(acl);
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
     * The precondition of a test that needs a removal to fail in a folder made by {@link #forbidDeletingWhatIsMadeIn}: a probe file is made in the folder and deleted. An account
     * that bypasses the delete rights of the list (an elevated administrator token, which a CI runner has) deletes it, and then the test is skipped, because no removal can be made
     * to fail for that account; for an account that does not bypass them the deletion fails, the probe stays in the folder and the test goes on (the cleanup of the test removes it
     * after giving the rights back). This is a skip on a fact about the account, not about the file system, so the property {@code portal.test.require} does not turn it into a failure.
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
            public @NonNull FileVisitResult postVisitDirectory(@NonNull Path folder, @Nullable IOException failure) throws IOException {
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
     * posix store, an ALLOW entry that gives data access or the right to change the list or the owner to another principal on an acl store.
     */
    public static void assertOwnerOnly(Path path) throws IOException {
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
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
     * A readable, non-empty UTF-8 text file (under 100 kB) that the account of the test does not own, found near the top of the roots of the file system of the machine (a
     * system file: owned by root on Linux, by the system on Windows). Fails the test when none is found, so the test never passes by not running.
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
        throw new IllegalStateException("No readable non-empty text file owned by another account was found near the top of any root of the file system");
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
            return Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(entry) && Files.size(entry) > 0 && Files.size(entry) < 100_000
                && !me.equals(Files.getOwner(entry)) && !Files.readString(entry, StandardCharsets.UTF_8).isEmpty();
        } catch (IOException e) {
            return false; // an entry whose size, owner or text cannot be read is not a candidate
        }
    }

    /**
     * Creates an NTFS directory junction without administrator privileges on Windows-only tests.
     */
    public static void createNtfsJunction(Path junction, Path target) throws IOException, InterruptedException {
        String safeJunction = requireSafeCmdPath(junction, "junction");
        String safeTarget = requireSafeCmdPath(target, "target");
        // Resolve FileStore through the nearest existing ancestor so dangling targets do not fail with NoSuchFileException.
        assertThat(nearestExistingAncestorStore(junction)).as("file store for junction %s", junction).isNotNull();
        assertThat(nearestExistingAncestorStore(target)).as("file store for target %s", target).isNotNull();
        String cmdExe = resolveWindowsSystemExecutable("System32", "cmd.exe");
        HelperProcessResult result = runHelperProcess(
            new ProcessBuilder(cmdExe, "/d", "/c", "mklink", "/J", safeJunction, safeTarget),
            new byte[0],
            10
        );
        assertThat(result.finished()).as("mklink /J completed within timeout: %s", result.output()).isTrue();
        assertThat(result.exitCode()).as("mklink /J succeeded: %s", result.output()).isZero();
    }

    private static FileStore nearestExistingAncestorStore(Path path) throws IOException {
        Path current = path.toAbsolutePath().normalize();
        while (current != null) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                return Files.getFileStore(current);
            }
            current = current.getParent();
        }
        throw new IOException("No existing ancestor directory found for path: " + path);
    }

    public static String requireSafeCmdPath(Path path, String role) {
        String text = path.toAbsolutePath().normalize().toString();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c <= 0x1F || c == 0x7F || "&|^<>%!\"();,=".indexOf(c) >= 0) {
                throw new IllegalArgumentException(
                    "Refusing unsafe cmd.exe character in " + role + " path at index " + i);
            }
        }
        return text;
    }

    public static String resolveWindowsSystemExecutable(String... relativeSegments) {
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot == null || systemRoot.isBlank()) {
            throw new IllegalStateException("Windows SystemRoot environment variable is missing or blank");
        }
        Path root = Path.of(systemRoot);
        if (!root.isAbsolute()) {
            throw new IllegalStateException("Windows SystemRoot must be an absolute path: " + systemRoot);
        }
        Path candidate = root;
        for (String segment : relativeSegments) {
            candidate = candidate.resolve(segment);
        }
        candidate = candidate.normalize();
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Windows system executable unavailable: " + candidate);
        }
        return candidate.toAbsolutePath().toString();
    }

    /** Outcome of a bounded local test helper process whose combined stdout/stderr was drained asynchronously. */
    public record HelperProcessResult(boolean finished, int exitCode, String output) {
    }

    /** Outcome of a bounded local test helper process with separated stdout and stderr streams. */
    public record HelperProcessStreams(boolean finished, int exitCode, String stdout, String stderr) {
    }

    /**
     * Runs a local test helper process with separate bounded (64 KiB) stdout/stderr reader threads, bounded {@code waitFor},
     * and guaranteed {@code destroyForcibly()}, stream close, thread interrupt/join, and interrupt-flag restoration.
     */
    public static HelperProcessResult runHelperProcess(ProcessBuilder builder, byte[] stdinBytes, long timeoutSeconds)
        throws IOException, InterruptedException {
        HelperProcessStreams streams = runHelperProcessSeparateStreams(builder, stdinBytes, timeoutSeconds);
        String combined = streams.stderr().isEmpty()
            ? streams.stdout()
            : (streams.stdout().isEmpty() ? streams.stderr() : streams.stdout() + "\n" + streams.stderr());
        return new HelperProcessResult(streams.finished(), streams.exitCode(), combined);
    }

    /**
     * Runs a local test helper process with separate bounded (64 KiB) stdout and stderr reader threads.
     */
    public static HelperProcessStreams runHelperProcessSeparateStreams(ProcessBuilder builder, byte[] stdinBytes, long timeoutSeconds)
        throws IOException, InterruptedException {
        Process process = builder.redirectErrorStream(false).start();
        AtomicReference<String> stdoutRef = new AtomicReference<>("");
        AtomicReference<String> stderrRef = new AtomicReference<>("");
        AtomicReference<String> stdoutErr = new AtomicReference<>();
        AtomicReference<String> stderrErr = new AtomicReference<>();
        Thread stdoutThread = startBoundedReader("helper-stdout", process.getInputStream(), stdoutRef, stdoutErr);
        Thread stderrThread = startBoundedReader("helper-stderr", process.getErrorStream(), stderrRef, stderrErr);
        boolean interrupted = false;
        try {
            try (OutputStream stdin = process.getOutputStream()) {
                if (stdinBytes.length > 0) {
                    stdin.write(stdinBytes);
                    stdin.flush();
                }
            } catch (IOException ignoredWhenChildClosedEarly) {
                // Child may exit before consuming stdin; exit code and stderr carry the outcome.
            }
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
            return new HelperProcessStreams(finished, finished ? process.exitValue() : -1,
                joinReader(stdoutThread, stdoutRef, stdoutErr),
                joinReader(stderrThread, stderrRef, stderrErr));
        } catch (InterruptedException e) {
            interrupted = true;
            process.destroyForcibly();
            throw e;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                try {
                    process.waitFor(2, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    interrupted = true;
                }
            }
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            stdoutThread.interrupt();
            stderrThread.interrupt();
            try {
                stdoutThread.join(2000);
            } catch (InterruptedException _) {
                interrupted = true;
            }
            try {
                stderrThread.join(2000);
            } catch (InterruptedException _) {
                interrupted = true;
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static Thread startBoundedReader(String name, InputStream stream, AtomicReference<String> out, AtomicReference<String> err) {
        Thread thread = new Thread(() -> {
            try (InputStream in = stream) {
                out.set(readStreamBoundedUtf8(in));
            } catch (IOException e) {
                err.set("<stream read error: " + e.getMessage() + ">");
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static String joinReader(Thread thread, AtomicReference<String> out, AtomicReference<String> err) {
        try {
            thread.join(2000);
        } catch (InterruptedException _) {
            thread.interrupt();
            Thread.currentThread().interrupt();
        }
        String failure = err.get();
        return failure != null ? failure : out.get();
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException _) {
            // Best-effort unblock of bounded reader thread during teardown.
        }
    }
}
