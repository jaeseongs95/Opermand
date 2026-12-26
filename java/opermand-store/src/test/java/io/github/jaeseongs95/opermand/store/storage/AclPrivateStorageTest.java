package io.github.jaeseongs95.opermand.store.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Tests what the rule makes on a file store with an access control list (an NTFS volume), and that it leaves what exists as it is. The tests change real
 * ACLs of real folders and files, no mock: what Windows does with inherited entries, with the account names and with the entries that are added afterward is what is
 * asserted. Java SE API: <a href="https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/nio/file/attribute/AclFileAttributeView.html">AclFileAttributeView</a>
 */
@VeridgerKind("SEC")
@Tag("fs-acl")
class AclPrivateStorageTest {

    private final AclPrivateStorage rule = new AclPrivateStorage();

    @TempDir
    Path directory;

    @BeforeEach
    void onlyWhereTheFileStoreHasAnAcl() throws IOException {
        TestStorage.requireAbility("acl", rule.supports(Files.getFileStore(directory)),
            "the file store of the test folder has no acl view (it is a posix store); a run on a machine with ACLs states -Pportal.test.require=acl and fails instead of skipping");
    }

    private AclFileAttributeView view(Path path) {
        return Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    }

    private Set<UserPrincipal> allowedPrincipals(Path path) throws IOException {
        Set<UserPrincipal> allowed = new HashSet<>();
        for (AclEntry entry : view(path).getAcl()) {
            if (entry.type() == AclEntryType.ALLOW) {
                allowed.add(entry.principal());
            }
        }
        return allowed;
    }

    /** The principals that may be in the list of a private path: its owner and (optionally) the system account resolved by well-known SID S-1-5-18. */
    private Set<UserPrincipal> ownerAndSystem(Path path) throws IOException {
        Set<UserPrincipal> expected = new HashSet<>();
        expected.add(view(path).getOwner());
        expected.add(TestStorage.lookupBySid(path, "S-1-5-18"));
        return expected;
    }

    private void write(Path file, String text) throws IOException {
        try (FileChannel channel = rule.open(file, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            ByteBuffer buffer = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
            while (buffer.hasRemaining()) {
                assertThat(channel.write(buffer)).isPositive();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0550")
    @Test
    @DisplayName("a folder made by the rule is private: its list allows the owner and the system account and nobody else")
    void aNewFolderIsOwnerOnly() throws IOException {
        Path folder = directory.resolve("private");

        rule.createFolder(folder);

        assertThat(allowedPrincipals(folder)).isNotEmpty().isSubsetOf(ownerAndSystem(folder));
        TestStorage.assertOwnerOnly(folder);
        assertThat(allowedPrincipals(folder)).doesNotContain(TestStorage.outsider(folder));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0551")
    @Test
    @DisplayName("the missing parents of a folder are private too, even below a folder whose rights let others in")
    void newParentsAreOwnerOnlyBelowAnOpenFolder() throws IOException {
        Path open = Files.createDirectory(directory.resolve("open"));
        TestStorage.openUp(open);
        TestStorage.assertTheOpenEntryIsInherited(open); // the condition is real: a plain file below this folder has the entry for others
        Path folder = open.resolve("outer").resolve("inner");

        rule.createFolder(folder);

        TestStorage.assertOwnerOnly(folder);
        TestStorage.assertOwnerOnly(folder.getParent());
        assertThat(allowedPrincipals(folder.getParent())).doesNotContain(TestStorage.outsider(folder));
        // Neither made for them nor inherited: an implementation that keeps the inherited list and only adds the owner's entries has the entry for others here and fails.
        TestStorage.assertNoEntryForOthers(folder);
        TestStorage.assertNoEntryForOthers(folder.getParent());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0552")
    @Test
    @DisplayName("a folder that exists is left as it is by createFolder, whoever may use it")
    void anExistingFolderIsNotChanged() throws IOException {
        Path existing = Files.createDirectory(directory.resolve("existing"));
        TestStorage.openUp(existing);
        List<AclEntry> before = view(existing).getAcl();

        rule.createFolder(existing);

        assertThat(view(existing).getAcl()).isEqualTo(before);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0553")
    @Test
    @DisplayName("a file made by the rule is private even in a folder whose rights let others in; its bytes are written and read by the owner")
    void aNewFileIsOwnerOnlyEvenWhereTheFolderIsOpen() throws IOException {
        Path open = Files.createDirectory(directory.resolve("open"));
        TestStorage.openUp(open);
        TestStorage.assertTheOpenEntryIsInherited(open); // the condition is real: a plain file below this folder has the entry for others
        Path file = open.resolve("payload.part");

        write(file, "payload");

        assertThat(allowedPrincipals(file)).isNotEmpty().isSubsetOf(ownerAndSystem(file));
        TestStorage.assertOwnerOnly(file);
        TestStorage.assertNoEntryForOthers(file); // an implementation that keeps the inherited list and only adds the owner's entries has the entry for others here and fails
        assertThat(Files.readAllBytes(file)).isEqualTo("payload".getBytes(StandardCharsets.UTF_8));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0554")
    @Test
    @DisplayName("what is made in a folder of the rule inherits a private list (the inherited entries are the owner's)")
    void whatIsMadeInAPrivateFolderInheritsItsList() throws IOException {
        Path folder = directory.resolve("inherits");
        rule.createFolder(folder);

        Path child = Files.createFile(folder.resolve("made-by-a-plain-call"));
        Path subfolder = Files.createDirectory(folder.resolve("sub"));

        assertThat(allowedPrincipals(child)).isSubsetOf(ownerAndSystem(child));
        assertThat(allowedPrincipals(subfolder)).isSubsetOf(ownerAndSystem(subfolder));
        TestStorage.assertOwnerOnly(child);
        TestStorage.assertOwnerOnly(subfolder);
    }

    /** A folder in which nothing can be made private, and that the account can still change and delete (see {@link TestStorage#forbidChangingTheListOfWhatIsMadeIn}). */
    private Path folderThatForbidsChangingTheList() throws IOException {
        Path parent = Files.createDirectory(directory.resolve("no-write-dac"));
        TestStorage.forbidChangingTheListOfWhatIsMadeIn(parent);
        return parent;
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0555")
    @Test
    @DisplayName("when the list of a new folder cannot be set, every folder that the call created is removed and the answer is UnsafeStorageException (a real denial of the right to change the list); the denial is not undone and the account still deletes the folder it made")
    void aFolderWhoseListCannotBeSetIsRemoved() throws IOException {
        Path parent = folderThatForbidsChangingTheList();
        try {
            Path inner = parent.resolve("outer").resolve("inner");

            assertThatThrownBy(() -> rule.createFolder(inner)).isInstanceOf(UnsafeStorageException.class).hasMessageContaining("could not be made private");

            assertThat(Files.exists(parent.resolve("outer"), LinkOption.NOFOLLOW_LINKS)).isFalse();
        } finally {
            TestStorage.deleteTree(parent); // without undoing the denial: what a test that dies before its cleanup has to be able to rely on
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0556")
    @Test
    @DisplayName("when the list of a new file cannot be set, the file is closed and removed and the answer is UnsafeStorageException (a real denial of the right to change the list)")
    void aFileWhoseListCannotBeSetIsRemoved() throws IOException {
        Path parent = folderThatForbidsChangingTheList();
        try {
            Path file = parent.resolve("payload.part");

            assertThatThrownBy(() -> {
                try (FileChannel opened = rule.open(file, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                    throw new AssertionError("expected open() to fail" + ", got " + opened);
                }
            }).isInstanceOf(UnsafeStorageException.class);

            assertThat(Files.exists(file, LinkOption.NOFOLLOW_LINKS)).isFalse();
        } finally {
            TestStorage.deleteTree(parent);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0557")
    @Test
    @Tag("fs-acl-delete-blocked")
    @DisplayName("a folder and a file that cannot be removed again are named in the message and stay (nothing is claimed to be removed that was not); the owner gives the rights back and deletes them afterwards")
    void whatCannotBeRemovedAgainIsNamed() throws IOException {
        Path parent = Files.createDirectory(directory.resolve("no-delete"));
        TestStorage.forbidDeletingWhatIsMadeIn(parent);
        try {
            TestStorage.assumeDeletingIsBlockedIn(parent);
            Path outer = parent.resolve("outer");
            assertThatThrownBy(() -> rule.createFolder(outer)).isInstanceOfSatisfying(UnsafeStorageException.class,
                e -> assertThat(e).hasMessageContaining("could not be made private").hasMessageContaining(outer.toString()).hasMessageContaining("could not be removed again"));
            assertThat(Files.exists(outer, LinkOption.NOFOLLOW_LINKS)).as("the folder that could not be removed stays").isTrue();

            Path file = parent.resolve("payload.part");
            assertThatThrownBy(() -> {
                try (FileChannel opened = rule.open(file, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                    throw new AssertionError("expected open() to fail" + ", got " + opened);
                }
            }).isInstanceOfSatisfying(UnsafeStorageException.class,
                e -> assertThat(e).hasMessageContaining(file.toString()).hasMessageContaining("could not be removed again"));
            assertThat(Files.exists(file, LinkOption.NOFOLLOW_LINKS)).isTrue();
        } finally {
            TestStorage.undoTheDenial(parent); // gives the owner DELETE_CHILD back: what the folder holds can be deleted again
            TestStorage.deleteTree(parent);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0558")
    @Test
    @DisplayName("the folder that forbids changing the list is never locked itself: with the denial still in place, the account deletes it with what was made below it (the proof for a test that dies before its cleanup)")
    void theAccountDeletesAFolderThatStillHasTheDenial() throws IOException {
        Path parent = folderThatForbidsChangingTheList();
        Path child = Files.createDirectory(parent.resolve("outer"));
        Files.writeString(Files.createDirectory(child.resolve("inner")).resolve("payload.part"), "bytes");
        assertThatThrownBy(() -> TestStorage.undoTheDenial(child)).as("what is made below the folder has the denial").isInstanceOf(IOException.class);

        TestStorage.deleteTree(parent);

        assertThat(Files.exists(parent, LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0559")
    @Test
    @DisplayName("when the denial is undone the same call makes the folder private, and the folder and what is below it are deleted afterwards (the control of the denial tests)")
    void theCallWorksWhenTheDenialIsUndone() throws IOException {
        Path parent = folderThatForbidsChangingTheList();
        TestStorage.undoTheDenial(parent);
        try {
            Path inner = parent.resolve("outer").resolve("inner");

            rule.createFolder(inner);

            TestStorage.assertOwnerOnly(inner);
        } finally {
            TestStorage.deleteTree(parent);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0560")
    @Test
    @DisplayName("an entry for Everyone (or Users) on an existing file is left as it is and the file is opened, written and read")
    void anExistingFileThatOthersCanUseIsOpenedAsItIs() throws IOException {
        Path folder = directory.resolve("folder");
        rule.createFolder(folder);
        Path file = folder.resolve("payload.part");
        write(file, "bytes");
        TestStorage.openUp(file);
        List<AclEntry> before = view(file).getAcl();

        try (FileChannel channel = rule.open(file, Set.of(StandardOpenOption.WRITE, StandardOpenOption.APPEND))) {
            ByteBuffer buffer = ByteBuffer.wrap("+more".getBytes(StandardCharsets.UTF_8));
            while (buffer.hasRemaining()) {
                assertThat(channel.write(buffer)).isPositive();
            }
        }

        assertThat(view(file).getAcl()).isEqualTo(before);
        assertThat(Files.readString(file)).isEqualTo("bytes+more");
    }
}
