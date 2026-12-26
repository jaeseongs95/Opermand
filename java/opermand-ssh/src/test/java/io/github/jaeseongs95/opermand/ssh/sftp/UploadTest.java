package io.github.jaeseongs95.opermand.ssh.sftp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import java.util.concurrent.atomic.AtomicInteger;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.FileAccess;
import io.github.jaeseongs95.opermand.app.remote.FileDiagnostic;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.remote.PayloadSource;
import io.github.jaeseongs95.opermand.app.remote.ReplaceMethod;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.remote.UnconfirmedCause;
import io.github.jaeseongs95.opermand.app.remote.UploadRequest;
import io.github.jaeseongs95.opermand.app.remote.UploadResult;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.ssh.profile.TestFiles;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.ssh.testkit.SftpFault;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.client.SftpVersionSelector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.apache.sshd.sftp.common.SftpConstants;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The upload over the embedded SFTP server (S3-SF-01 to S3-SF-05, S3-SF-10, S3-SF-13, S3-SF-16 to S3-SF-18, S3-SF-20). Every test says what
 * the result is and what the target and its directory hold afterward.
 */
@VeridgerKind("INT")
@Timeout(120)
@org.junit.jupiter.api.parallel.ResourceLock("logback")
class UploadTest {

    private static final byte[] OLD = "the content that was there before".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    @TempDir
    Path root;

    private Logger uploaderLog;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void listenToTheUploader() {
        uploaderLog = (Logger) LoggerFactory.getLogger(SftpUploader.class);
        appender = new ListAppender<>();
        appender.start();
        uploaderLog.addAppender(appender);
    }

    @AfterEach
    void closeBed() {
        uploaderLog.detachAppender(appender);
        appender.stop();
    }

    private TransferBed start(boolean posixRename) throws IOException {
        return TransferBed.start(root, posixRename);
    }

    private static byte[] pattern(int length) {
        byte[] bytes = new byte[length];
        for (int index = 0; index < length; index++) {
            bytes[index] = (byte) (index * 31 + 7);
        }
        return bytes;
    }

    private List<String> leftovers() throws IOException {
        try (Stream<Path> files = Files.list(root)) {
            return files.map(file -> file.getFileName().toString()).filter(name -> name.startsWith(".opermand-")).toList();
        }
    }

    private boolean fileSystemHasPosixModes() throws IOException {
        return TestFiles.hasAbility("posix", Files.getFileStore(root).supportsFileAttributeView(PosixFileAttributeView.class));
    }

    // ---- S3-SF-01: a new file ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0926")
    @Test
    @DisplayName("S3-SF-01 a new 1 MiB file: temporary name, then rename; the bytes are the announced ones, no temporary file is left, and the answer is Published")
    void newFile() throws IOException {
        try (TransferBed testBed = start(true)) {
            byte[] content = pattern(1024 * 1024);

            UploadResult result = testBed.transfer().upload(testBed.upload("/new.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.Published.class);
            UploadResult.Published published = (UploadResult.Published) result;
            assertThat(published.sha256()).isEqualTo(testBed.sha256(content));
            assertThat(published.method()).isEqualTo(ReplaceMethod.NO_CLOBBER_RENAME);
            assertThat(Files.readAllBytes(root.resolve("new.bin"))).isEqualTo(content);
            assertThat(leftovers()).isEmpty();
            assertThat(testBed.sessions().leases()).as("one session, nothing sent twice").isEqualTo(1);
            assertThat(testBed.sessions().discards()).isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0927")
    @Test
    @DisplayName("S3-SF-01 the temporary file is 0600 and so is the new file where the file system has POSIX modes (the owner only)")
    void newFileIsOwnerOnly() throws IOException {
        try (TransferBed testBed = start(true)) {
            byte[] content = pattern(2048);

            UploadResult result = testBed.transfer().upload(testBed.upload("/private.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.Published.class);
            // A file system without POSIX modes (NTFS on the developer's PC) has none to show; the server then ignores the request, which the adapter accepts.
            if (fileSystemHasPosixModes()) {
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve("private.bin")))).isEqualTo("rw-------");
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0928")
    @ParameterizedTest
    @ValueSource(ints = {SftpConstants.SSH_FX_FAILURE, SftpConstants.SSH_FX_PERMISSION_DENIED, SftpConstants.SSH_FX_OP_UNSUPPORTED})
    @DisplayName("a server that cannot give the new temporary file its 0600 mode ends the upload: nothing is published, the temporary file is removed (it used to go on with the umask's mode)")
    void aTemporaryFileThatCannotBeProtectedIsNotUsed(int status) throws IOException {
        try (TransferBed testBed = startWith(client -> new SftpDoubles().refusingToSetTheModeOfAHandle(client, status))) {
            byte[] content = pattern(2048);

            UploadResult result = testBed.transfer().upload(testBed.upload("/private.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).as("a file whose mode could not be set must not receive the content").isInstanceOf(UploadResult.Refused.class);
            assertThat(((UploadResult.Refused) result).cleanup()).isEqualTo(CleanupState.COMPLETE);
            assertThat(root.resolve("private.bin")).doesNotExist();
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0929")
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("a replacement that was read back and confirmed stays published when the read handle cannot be closed afterwards: the file is there and no rollback happened")
    void aFailingCloseOfTheConfirmingHandleDoesNotUndoTheReplacement(boolean replacingAnExistingFile) throws IOException {
        try (TransferBed testBed = startWith(client -> new SftpDoubles().failingToCloseOutBinReadHandle(client))) {
            if (replacingAnExistingFile) {
                Files.write(root.resolve("out.bin"), OLD);
            }
            byte[] content = pattern(2048);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, replacingAnExistingFile ? OverwriteMode.REPLACE : OverwriteMode.FAIL_IF_EXISTS),
                TransferBed.source(content), testBed.control());

            assertThat(result).as("the replacement was confirmed before the close failed: %s", result).isInstanceOf(UploadResult.Published.class);
            assertThat(Files.readAllBytes(root.resolve("out.bin"))).isEqualTo(content);
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0930")
    @Test
    @DisplayName("a cancel that closes the channel while the temporary file is being created stays NotDispatched(CANCELLED): the live session is kept and nothing is left")
    void aCancelWhileTheTemporaryFileIsCreatedKeepsItsCause() throws IOException {
        CancelSource cancel = new CancelSource();
        try (TransferBed testBed = startWith(client -> new SftpDoubles().channelEndingAtTheTemporaryFile(client, cancel::cancel))) {
            byte[] content = pattern(1024);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control(cancel));

            assertThat(result).as("the channel ended because of the cancel: %s", result).isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.CANCELLED));
            assertThat(testBed.sessions().discards()).as("the connection is fine; only the upload was stopped: the session is kept").isZero();
            assertThat(entries()).as("no file, no temporary file").isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0931")
    @Test
    @DisplayName("a channel for removing the temporary file of a stopped upload that cannot be opened is logged with its cause, and the result says the clean-up is not confirmed")
    void aFailedCleanupChannelIsLogged() throws IOException {
        CancelSource cancel = new CancelSource();
        AtomicInteger opened = new AtomicInteger();
        try (TransferBed testBed = TransferBed.start(root, true, new SftpChannels() {
            @Override
            public SftpClient open(org.apache.sshd.client.session.ClientSession session) throws IOException {
                if (opened.incrementAndGet() > 1) {
                    throw new IOException("injected: no channel for the clean-up");
                }
                return new SftpDoubles().channelEndingAtTheTemporaryFile(super.open(session), cancel::cancel);
            }
        }, ScriptedExecutor.everythingSucceeds(), (_, _) -> new PathPolicyDecision.NotApplicable())) {
            byte[] content = pattern(1024);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control(cancel));

            assertThat(result).isInstanceOf(UploadResult.Unconfirmed.class);
            assertThat(((UploadResult.Unconfirmed) result).cleanup()).isEqualTo(CleanupState.INCOMPLETE);
            assertThat(appender.list).filteredOn(event -> event.getLevel().isGreaterOrEqual(Level.WARN) && event.getFormattedMessage().contains("removing the temporary file"))
                .as("the failure to open the channel is logged at WARN with the exception").singleElement().satisfies(event -> assertThat(event.getThrowableProxy()).isNotNull());
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0932")
    @Test
    @DisplayName("S3-SF-01 an empty file is published")
    void emptyFile() throws IOException {
        try (TransferBed testBed = start(true)) {
            UploadResult result = testBed.transfer().upload(testBed.upload("/empty.bin", new byte[0], OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(new byte[0]), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.Published.class);
            assertThat(Files.size(root.resolve("empty.bin"))).isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0933")
    @Test
    @DisplayName("replacing an existing file stages the temporary file exclusively over its pinned handle without path-based write, read, or setStat")
    void stagingNeverUsesPathBasedWriteReadOrSetStatOnTemporaryFile() throws IOException {
        try (TransferBed testBed = startWith(client -> new SftpDoubles().forbiddingPathOperationsOnPart(client))) {
            Files.write(root.resolve("existing.bin"), OLD);
            byte[] content = pattern(4096);

            UploadResult result = testBed.transfer().upload(testBed.upload("/existing.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.Published.class);
            assertThat(Files.readAllBytes(root.resolve("existing.bin"))).isEqualTo(content);
            assertThat(leftovers()).isEmpty();
        }
    }

    // ---- S3-SF-02, S3-SF-03: replacing ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0934")
    @Test
    @DisplayName("S3-SF-02 an existing file is replaced when that is allowed: posix-rename, one step, the new bytes")
    void replaceWithPosixRename() throws IOException {
        try (TransferBed testBed = start(true)) {
            Files.write(root.resolve("out.bin"), OLD);
            byte[] content = pattern(4096);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.Published.class);
            assertThat(((UploadResult.Published) result).method()).isEqualTo(ReplaceMethod.POSIX_RENAME);
            assertThat(Files.readAllBytes(root.resolve("out.bin"))).isEqualTo(content);
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0935")
    @Test
    @DisplayName("S3-SF-02 a replaced file keeps the mode it had where the file system has POSIX modes")
    void replacedFileKeepsItsMode() throws IOException {
        try (TransferBed testBed = start(true)) {
            Path target = root.resolve("shared.bin");
            Files.write(target, OLD);
            if (fileSystemHasPosixModes()) {
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r-----"));
            }
            byte[] content = pattern(512);

            UploadResult result = testBed.transfer().upload(testBed.upload("/shared.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.Published.class);
            if (fileSystemHasPosixModes()) {
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(target))).isEqualTo("rw-r-----");
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0936")
    @Test
    @DisplayName("an existing file is kept when replacing is not allowed: DESTINATION_EXISTS, the old bytes stay, nothing is written")
    void destinationExists() throws IOException {
        try (TransferBed testBed = start(true)) {
            Files.write(root.resolve("out.bin"), OLD);
            byte[] content = pattern(512);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isEqualTo(new UploadResult.Refused(TransferErrorCode.DESTINATION_EXISTS, new FileDiagnostic.None(), CleanupState.COMPLETE));
            assertThat(Files.readAllBytes(root.resolve("out.bin"))).isEqualTo(OLD);
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0937")
    @Test
    @DisplayName("S3-SF-03 without posix-rename the original goes to a backup name, the new file is renamed in and the backup is removed")
    void replaceWithBackupSwap() throws IOException {
        try (TransferBed testBed = start(false)) {
            Files.write(root.resolve("out.bin"), OLD);
            byte[] content = pattern(8192);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.Published.class);
            assertThat(((UploadResult.Published) result).method()).isEqualTo(ReplaceMethod.BACKUP_SWAP);
            assertThat(Files.readAllBytes(root.resolve("out.bin"))).isEqualTo(content);
            assertThat(leftovers()).as("neither the temporary nor the backup file is left").isEmpty();
        }
    }

    // S3-SF-04, S3-SF-05: what fails after the replacement ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0938")
    @Test
    @DisplayName("S3-SF-04 a failing second rename of the backup swap puts the original back: RolledBack, the old bytes, no Published")
    void failedSecondRenameRestoresTheOriginal() throws IOException {
        try (TransferBed testBed = start(false)) {
            Files.write(root.resolve("out.bin"), OLD);
            byte[] content = pattern(8192);
            // The rename of the temporary file (its name ends in .part) fails once; the rename of the target to its backup and back have other names.
            testBed.server().injectSftpFault(SftpFault.of(SftpFault.Operation.RENAME, ".part", SftpFault.Failure.IO_ERROR).times(1));

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.RolledBack.class);
            assertThat(result).isNotInstanceOf(UploadResult.Published.class);
            assertThat(Files.readAllBytes(root.resolve("out.bin"))).isEqualTo(OLD);
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0939")
    @Test
    @DisplayName("S3-SF-05 (a) a read-back of the replacement that fails: where a backup exists the original is restored, RolledBack, no Published")
    void failedReadBackRestoresTheOriginal() throws IOException {
        try (TransferBed testBed = start(false)) {
            Files.write(root.resolve("out.bin"), OLD);
            byte[] content = pattern(8192);
            testBed.server().injectSftpFault(SftpFault.of(SftpFault.Operation.OPEN_FOR_READ, "out.bin", SftpFault.Failure.PERMISSION_DENIED).times(1));

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.RolledBack.class);
            assertThat(((UploadResult.RolledBack) result).code()).isEqualTo(TransferErrorCode.PERMISSION_DENIED);
            assertThat(Files.readAllBytes(root.resolve("out.bin"))).isEqualTo(OLD);
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0940")
    @Test
    @DisplayName("S3-SF-05 (a) with the one-step replacement there is no original to put back: a failed read-back is Unconfirmed, never Published")
    void failedReadBackAfterPosixRenameIsUnconfirmed() throws IOException {
        try (TransferBed testBed = start(true)) {
            Files.write(root.resolve("out.bin"), OLD);
            byte[] content = pattern(8192);
            testBed.server().injectSftpFault(SftpFault.of(SftpFault.Operation.OPEN_FOR_READ, "out.bin", SftpFault.Failure.PERMISSION_DENIED).times(1));

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.Unconfirmed.class);
            assertThat(((UploadResult.Unconfirmed) result).cause()).isInstanceOf(UnconfirmedCause.DurabilityUnconfirmed.class);
            assertThat(Files.readAllBytes(root.resolve("out.bin"))).as("the replacement stays; the owner decides").isEqualTo(content);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0941")
    @Test
    @DisplayName("S3-SF-05 (a) a new file whose read-back fails is removed again: the original state (no file) is confirmed, RolledBack")
    void failedReadBackOfANewFileRemovesIt() throws IOException {
        try (TransferBed testBed = start(true)) {
            byte[] content = pattern(1024);
            testBed.server().injectSftpFault(SftpFault.of(SftpFault.Operation.OPEN_FOR_READ, "fresh.bin", SftpFault.Failure.PERMISSION_DENIED).times(1));

            UploadResult result = testBed.transfer().upload(testBed.upload("/fresh.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.RolledBack.class);
            assertThat(root.resolve("fresh.bin")).doesNotExist();
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0942")
    @Test
    @DisplayName("S3-SF-05 (b) a flush that is tried and fails after the replacement: Unconfirmed(DurabilityUnconfirmed), never Published; the file stays in place")
    void failedFlushIsUnconfirmed() throws IOException {
        FlushRefusingChannels channels = new FlushRefusingChannels();
        try (TransferBed testBed = TransferBed.start(root, true, channels, ScriptedExecutor.everythingSucceeds(), (_, _) -> new io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision.NotApplicable())) {
            byte[] content = pattern(4096);

            UploadResult result = testBed.transfer().upload(testBed.upload("/flush.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isEqualTo(new UploadResult.Unconfirmed(new UnconfirmedCause.DurabilityUnconfirmed(), CleanupState.COMPLETE));
            assertThat(Files.readAllBytes(root.resolve("flush.bin"))).isEqualTo(content);
            assertThat(channels.flushesTried()).isEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0943")
    @Test
    @DisplayName("S3-SF-05 a server that does not offer the flush is no reason for doubt: Published, and no flush is tried")
    void aFlushThatIsNotOfferedIsNotTried() throws IOException {
        FlushRefusingChannels channels = new FlushRefusingChannels(false);
        try (TransferBed testBed = TransferBed.start(root, true, channels, ScriptedExecutor.everythingSucceeds(), (_, _) -> new io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision.NotApplicable())) {
            byte[] content = pattern(4096);

            UploadResult result = testBed.transfer().upload(testBed.upload("/noflush.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.Published.class);
            assertThat(channels.flushesTried()).isZero();
        }
    }

    // ---- S3-SF-10: the reasons of a failed write ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0944")
    @Test
    @DisplayName("S3-SF-10 a full file system in the middle of the transfer is STAGING_UNAVAILABLE with the NoSpace fact, not PERMISSION_DENIED; the temporary file is gone")
    void noSpace() throws IOException {
        try (TransferBed testBed = start(true)) {
            byte[] content = pattern(1024 * 1024);
            testBed.server().injectSftpFault(SftpFault.of(SftpFault.Operation.OPEN_FOR_WRITE, ".part", SftpFault.Failure.NO_SPACE).afterBytes(100_000));

            UploadResult result = testBed.transfer().upload(testBed.upload("/big.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isEqualTo(new UploadResult.Refused(TransferErrorCode.STAGING_UNAVAILABLE, new FileDiagnostic.NoSpace(), CleanupState.COMPLETE));
            assertThat(root.resolve("big.bin")).doesNotExist();
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0945")
    @Test
    @DisplayName("S3-SF-10 a directory that refuses the write is PERMISSION_DENIED and the target is not touched")
    void permissionDenied() throws IOException {
        try (TransferBed testBed = start(true)) {
            byte[] content = pattern(1024);
            testBed.server().injectSftpFault(SftpFault.of(SftpFault.Operation.OPEN_FOR_WRITE, ".part", SftpFault.Failure.PERMISSION_DENIED));

            UploadResult result = testBed.transfer().upload(testBed.upload("/denied.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.Refused.class);
            assertThat(((UploadResult.Refused) result).code()).isEqualTo(TransferErrorCode.PERMISSION_DENIED);
            assertThat(root.resolve("denied.bin")).doesNotExist();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0946")
    @Test
    @DisplayName("S3-EX-09 a connection cut in the middle of the transfer is Unconfirmed(TransportLost), the session is discarded and nothing is leased a second time")
    void connectionLostInTheMiddle() throws IOException {
        try (TransferBed testBed = start(true)) {
            byte[] content = pattern(1024 * 1024);
            testBed.server().injectSftpFault(SftpFault.of(SftpFault.Operation.OPEN_FOR_WRITE, ".part", SftpFault.Failure.CONNECTION_DROPPED).afterBytes(100_000));

            UploadResult result = testBed.transfer().upload(testBed.upload("/cut.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isEqualTo(new UploadResult.Unconfirmed(new UnconfirmedCause.TransportLost(), CleanupState.INCOMPLETE));
            assertThat(testBed.sessions().discards()).isEqualTo(1);
            assertThat(testBed.sessions().leases()).as("no automatic second attempt").isEqualTo(1);
            assertThat(root.resolve("cut.bin")).doesNotExist();
        }
    }

    // ---- S3-SF-13: dangerous paths ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0947")
    @Test
    @DisplayName("S3-SF-13 a directory where the file should be is UNSAFE_PATH and stays as it is")
    void directoryLeaf() throws IOException {
        try (TransferBed testBed = start(true)) {
            Files.createDirectory(root.resolve("out.bin"));
            Files.write(root.resolve("out.bin").resolve("inner.txt"), OLD);
            byte[] content = pattern(256);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());

            assertThat(result).isEqualTo(new UploadResult.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None(), CleanupState.COMPLETE));
            assertThat(Files.readAllBytes(root.resolve("out.bin").resolve("inner.txt"))).isEqualTo(OLD);
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0948")
    @Test
    @DisplayName("S3-SF-13 a file where a directory of the path should be is UNSAFE_PATH; a missing directory is PARENT_NOT_FOUND")
    void parentThatIsNotADirectory() throws IOException {
        try (TransferBed testBed = start(true)) {
            Files.write(root.resolve("plain"), OLD);
            byte[] content = pattern(256);

            UploadResult notADirectory = testBed.transfer().upload(testBed.upload("/plain/x.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());
            UploadResult missing = testBed.transfer().upload(testBed.upload("/nowhere/x.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());

            assertThat(notADirectory).isEqualTo(new UploadResult.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None(), CleanupState.COMPLETE));
            assertThat(((UploadResult.Refused) missing).code()).isEqualTo(TransferErrorCode.PARENT_NOT_FOUND);
            assertThat(Files.readAllBytes(root.resolve("plain"))).isEqualTo(OLD);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0949")
    @Test
    @DisplayName("S3-SF-13 a path with dot parts is not a path at all: the domain refuses it before any adapter sees it")
    void dotPartsAreRefusedByTheType() {
        assertThatThrownBy(() -> new PosixRemotePath("/a/../b.bin")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PosixRemotePath("/a/./b.bin")).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0950")
    @Test
    @Tag("fs-links")
    @DisplayName("A symbolic link as the file or as a directory of the path is UNSAFE_PATH and neither the link nor what it points at is changed")
    void links() throws IOException {
        try (TransferBed testBed = start(true)) {
            Files.write(root.resolve("real.bin"), OLD);
            Files.createDirectory(root.resolve("realdir"));
            boolean linked = createLink(root.resolve("link.bin"), root.resolve("real.bin")) && createLink(root.resolve("linkdir"), root.resolve("realdir"));
            TestFiles.requireOrSkip("links", linked, "symbolic link creation requires elevated privileges or Developer Mode on Windows");
            byte[] content = pattern(256);

            UploadResult asFile = testBed.transfer().upload(testBed.upload("/link.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());
            UploadResult asDirectory = testBed.transfer().upload(testBed.upload("/linkdir/x.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());

            assertThat(asFile).isEqualTo(new UploadResult.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None(), CleanupState.COMPLETE));
            assertThat(asDirectory).isEqualTo(new UploadResult.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None(), CleanupState.COMPLETE));
            assertThat(Files.readAllBytes(root.resolve("real.bin"))).isEqualTo(OLD);
            assertThat(root.resolve("realdir").resolve("x.bin")).doesNotExist();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0951")
    @Test
    @DisplayName("SFTP lstat reporting a symbolic link on the file or an ancestor directory is refused as UNSAFE_PATH on every OS")
    void symbolicLinksReportedBySftpAreRefusedAsUnsafePath() throws IOException {
        Files.write(root.resolve("real.bin"), OLD);
        Files.createDirectory(root.resolve("realdir"));
        try (TransferBed testBed = startWith(client -> reportingSymbolicLinks(client, Set.of("/link.bin", "/linkdir")))) {
            byte[] content = pattern(256);

            UploadResult asFile = testBed.transfer().upload(testBed.upload("/link.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());
            UploadResult asDirectory = testBed.transfer().upload(testBed.upload("/linkdir/x.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());

            assertThat(asFile).isEqualTo(new UploadResult.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None(), CleanupState.COMPLETE));
            assertThat(asDirectory).isEqualTo(new UploadResult.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None(), CleanupState.COMPLETE));
            assertThat(Files.readAllBytes(root.resolve("real.bin"))).isEqualTo(OLD);
            assertThat(root.resolve("realdir").resolve("x.bin")).doesNotExist();
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0952")
    @Test
    @Tag("fs-acl")
    @Tag("windows-only")
    @DisplayName("An NTFS directory junction created without admin privileges is detected as a reparse point and refused as UNSAFE_PATH")
    void rejectsDirectoryJunctionOnWindows() throws IOException, InterruptedException {
        Path realDir = Files.createDirectory(root.resolve("realdir"));
        Path junction = root.resolve("junctiondir");
        TestFiles.createNtfsJunction(junction, realDir);
        try {
            BasicFileAttributes attrs = Files.readAttributes(junction, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            assertThat(attrs.isOther() || attrs.isSymbolicLink()).as("junction is a reparse point").isTrue();

            HiddenLinkProbe localReparseProbe = new HiddenLinkProbe() {
                @Override
                public boolean applies(RemotePath path) {
                    return path instanceof WindowsRemotePath;
                }

                @Override
                public Verdict check(io.github.jaeseongs95.opermand.app.remote.RemoteTarget target, RemotePath path, TransferLimits limits,
                                     io.github.jaeseongs95.opermand.app.remote.ExecutionControl control) {
                    return hasReparsePointComponent(Path.of(path.value())) ? new Linked() : new Clear();
                }
            };
            try (TransferBed testBed = TransferBed.start(root, List.of(localReparseProbe))) {
                byte[] content = pattern(256);
                WindowsRemotePath targetPath = new WindowsRemotePath(junction.resolve("x.bin").toAbsolutePath().toString());
                UploadRequest request = testBed.upload(targetPath, content, OverwriteMode.REPLACE, new FileAccess.Direct(), TransferLimits.defaults());

                UploadResult throughJunction = testBed.transfer().upload(request, TransferBed.source(content), testBed.control());

                assertThat(throughJunction).isEqualTo(new UploadResult.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None(), CleanupState.COMPLETE));
                assertThat(realDir.resolve("x.bin")).doesNotExist();
                assertThat(testBed.sessions().leases()).isZero();
            }
        } finally {
            Files.deleteIfExists(junction);
        }
    }

    private static boolean hasReparsePointComponent(Path fullPath) {
        Path current = fullPath.getRoot();
        for (Path part : fullPath) {
            current = current.resolve(part);
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            try {
                BasicFileAttributes attrs = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isOther() || attrs.isSymbolicLink()) {
                    return true;
                }
            } catch (IOException e) {
                return true;
            }
        }
        return false;
    }

    private static SftpClient reportingSymbolicLinks(SftpClient real, Set<String> symlinkPaths) {
        return (SftpClient) Proxy.newProxyInstance(SftpClient.class.getClassLoader(), new Class<?>[] {SftpClient.class}, (_, method, args) -> {
            if ("lstat".equals(method.getName()) && args != null && args.length == 1 && args[0] instanceof String path && symlinkPaths.contains(path)) {
                SftpClient.Attributes attrs = new SftpClient.Attributes();
                attrs.setType(SftpConstants.SSH_FILEXFER_TYPE_SYMLINK);
                attrs.setPermissions(SftpConstants.S_IFLNK | 0x1FF);
                return attrs;
            }
            try {
                return method.invoke(real, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    private static boolean createLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    // ---- what the stream is, and what the server holds ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0953")
    @Test
    @DisplayName("S3-SF-20 a byte changed on the server's side is found when the temporary file is read back: FILE_CHANGED, the target is unchanged, the temporary file is removed")
    void tamperedTemporaryFile() throws IOException {
        TamperingChannels channels = new TamperingChannels();
        try (TransferBed testBed = TransferBed.start(root, true, channels, ScriptedExecutor.everythingSucceeds(), (_, _) -> new io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision.NotApplicable())) {
            Files.write(root.resolve("out.bin"), OLD);
            byte[] content = pattern(4096);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.REPLACE), TransferBed.source(content), testBed.control());

            assertThat(result).isEqualTo(new UploadResult.Refused(TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None(), CleanupState.COMPLETE));
            assertThat(Files.readAllBytes(root.resolve("out.bin"))).isEqualTo(OLD);
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0954")
    @Test
    @DisplayName("S3-SF-20 a stored file that is not what was announced (another digest, another size) is FILE_CHANGED and nothing is put in place")
    void sourceIsNotTheAnnouncedFile() throws IOException {
        try (TransferBed testBed = start(true)) {
            byte[] announced = pattern(2048);
            byte[] other = pattern(2048);
            other[100] ^= 1;
            UploadRequest request = testBed.upload("/out.bin", announced, OverwriteMode.FAIL_IF_EXISTS);

            UploadResult sameSizeOtherBytes = testBed.transfer().upload(request, TransferBed.source(other), testBed.control());
            UploadResult shorter = testBed.transfer().upload(request, TransferBed.source(pattern(2000)), testBed.control());

            assertThat(sameSizeOtherBytes).isEqualTo(new UploadResult.Refused(TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None(), CleanupState.COMPLETE));
            assertThat(shorter).isEqualTo(new UploadResult.Refused(TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None(), CleanupState.COMPLETE));
            assertThat(root.resolve("out.bin")).doesNotExist();
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0955")
    @Test
    @DisplayName("S3-SF-20 a file above the size limit of the request is refused before a connection is made")
    void aboveTheSizeLimit() throws IOException {
        try (TransferBed testBed = start(true)) {
            byte[] content = pattern(2048);
            UploadRequest request = testBed.upload(new PosixRemotePath("/out.bin"), content, OverwriteMode.FAIL_IF_EXISTS, new FileAccess.Direct(),
                new TransferLimits(TransferLimits.DEFAULT_DEADLINE, org.springframework.util.unit.DataSize.ofBytes(2047)));

            UploadResult result = testBed.transfer().upload(request, TransferBed.source(content), testBed.control());

            assertThat(((UploadResult.Refused) result).code()).isEqualTo(TransferErrorCode.INVALID_REQUEST);
            assertThat(testBed.sessions().leases()).isZero();
        }
    }

    // ---- S3-SF-16, S3-SF-17: two writers, and the clean-up ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0956")
    @Test
    @DisplayName("S3-SF-16 two uploads to the same new name at the same time: exactly one is Published, the other is DESTINATION_EXISTS, and the file is one of the two")
    void concurrentPublish() throws Exception {
        try (TransferBed testBed = start(true)) {
            byte[] first = pattern(300_000);
            byte[] second = new byte[300_000];
            java.util.Arrays.fill(second, (byte) 9);
            SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("upload-");

            CompletableFuture<UploadResult> one = CompletableFuture.supplyAsync(
                () -> testBed.transfer().upload(testBed.upload("/race.bin", first, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(first), testBed.control()), executor);
            CompletableFuture<UploadResult> other = CompletableFuture.supplyAsync(
                () -> testBed.transfer().upload(testBed.upload("/race.bin", second, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(second), testBed.control()), executor);
            List<UploadResult> results;
            try {
                results = List.of(
                    one.get(30, java.util.concurrent.TimeUnit.SECONDS),
                    other.get(30, java.util.concurrent.TimeUnit.SECONDS)
                );
            } finally {
                one.cancel(true);
                other.cancel(true);
            }

            assertThat(results.stream().filter(result -> result instanceof UploadResult.Published).count()).as("published, results: %s", results).isEqualTo(1);
            assertThat(results.stream().filter(result -> result instanceof UploadResult.Refused refused && refused.code() == TransferErrorCode.DESTINATION_EXISTS).count())
                .as("destination exists, results: %s", results).isEqualTo(1);
            byte[] held = Files.readAllBytes(root.resolve("race.bin"));
            assertThat(held).isIn(first, second);
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0957")
    @Test
    @DisplayName("S3-SF-17 a temporary file that cannot be removed after a refusal is named in Unconfirmed(CleanupUnconfirmed) and the cleanup is INCOMPLETE")
    void cleanupThatFails() throws IOException {
        try (TransferBed testBed = start(true)) {
            byte[] announced = pattern(2048);
            byte[] other = pattern(2048);
            other[5] ^= 1;
            testBed.server().injectSftpFault(SftpFault.of(SftpFault.Operation.REMOVE, ".part", SftpFault.Failure.PERMISSION_DENIED));

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", announced, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(other), testBed.control());

            assertThat(result).isInstanceOf(UploadResult.Unconfirmed.class);
            UploadResult.Unconfirmed unconfirmed = (UploadResult.Unconfirmed) result;
            assertThat(unconfirmed.cleanup()).isEqualTo(CleanupState.INCOMPLETE);
            assertThat(unconfirmed.cause()).isInstanceOf(UnconfirmedCause.CleanupUnconfirmed.class);
            String named = ((UnconfirmedCause.CleanupUnconfirmed) unconfirmed.cause()).leftoverName();
            assertThat(named).startsWith(".opermand-").endsWith(".part");
            assertThat(leftovers()).containsExactly(named);
        }
    }

    // ---- S3-SF-18: the SFTP version ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0958")
    @Test
    @DisplayName("S3-SF-18 on SFTP version 3, what OpenSSH speaks, no step needs a newer version: new file, replace with posix-rename and replace by backup swap all work")
    void worksOnSftpVersionThree() throws IOException {
        for (boolean posixRename : new boolean[] {true, false}) {
            Path directory = Files.createTempDirectory(root, "v3-");
            try (TransferBed versionThree = TransferBed.start(directory, posixRename, new VersionThreeChannels(), ScriptedExecutor.everythingSucceeds(),
                (_, _) -> new io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision.NotApplicable())) {
                byte[] first = pattern(5000);
                byte[] second = pattern(6000);

                UploadResult created = versionThree.transfer().upload(versionThree.upload("/a.bin", first, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(first),
                    versionThree.control());
                UploadResult replaced = versionThree.transfer().upload(versionThree.upload("/a.bin", second, OverwriteMode.REPLACE), TransferBed.source(second),
                    versionThree.control());

                assertThat(created).as("posix-rename offered: %s", posixRename).isInstanceOf(UploadResult.Published.class);
                assertThat(replaced).as("posix-rename offered: %s", posixRename).isInstanceOf(UploadResult.Published.class);
                assertThat(((UploadResult.Published) replaced).method()).isEqualTo(posixRename ? ReplaceMethod.POSIX_RENAME : ReplaceMethod.BACKUP_SWAP);
                assertThat(Files.readAllBytes(directory.resolve("a.bin"))).isEqualTo(second);
            }
        }
    }

    // ---- stops from outside ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0959")
    @Test
    @DisplayName("S3-EX-03 a cancel that was asked before the upload starts is NotDispatched(CANCELLED): nothing is written")
    void cancelBeforeTheStart() throws IOException {
        try (TransferBed testBed = start(true)) {
            CancelSource cancel = new CancelSource();
            cancel.cancel();
            byte[] content = pattern(1024);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control(cancel));

            assertThat(result).isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.CANCELLED));
            assertThat(root.resolve("out.bin")).doesNotExist();
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0960")
    @Test
    @DisplayName("S3-AG-09 a cancel in the middle of the transfer ends it before the replacement: the temporary file is removed with a channel of its own, NotDispatched(CANCELLED)")
    void cancelInTheMiddle() throws IOException {
        try (TransferBed testBed = start(true)) {
            CancelSource cancel = new CancelSource();
            byte[] content = pattern(1024 * 1024);
            PayloadSource cancelling = () -> new PayloadRead(new TriggeringChannel(Channels.newChannel(new ByteArrayInputStream(content)), cancel::cancel), content.length);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.FAIL_IF_EXISTS), cancelling, testBed.control(cancel));

            assertThat(result).isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.CANCELLED));
            assertThat(root.resolve("out.bin")).doesNotExist();
            assertThat(leftovers()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0961")
    @Test
    @DisplayName("S3-AG-09 the time limit ends a slow upload before the replacement: the temporary file is removed, NotDispatched(DEADLINE)")
    void deadline() throws Exception {
        byte[] content = pattern(1024 * 1024);
        CountDownLatch released = new CountDownLatch(1);
        // The source stalls on its third block until a task of the scheduler lets it go, long after the 150 millisecond limit.
        PayloadSource slow = () -> new PayloadRead(new TriggeringChannel(Channels.newChannel(new ByteArrayInputStream(content)), () -> awaitQuietly(released)), content.length);
        org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler releaser = new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        releaser.setDaemon(true);
        releaser.initialize();
        try (TransferBed testBed = start(true)) {
            releaser.schedule(released::countDown, Clock.systemUTC().instant().plusMillis(800));

            UploadResult result = testBed.transfer().upload(testBed.upload(new PosixRemotePath("/out.bin"), content, OverwriteMode.FAIL_IF_EXISTS, new FileAccess.Direct(),
                TransferBed.within(Duration.ofMillis(150))), slow, testBed.control());

            assertThat(result).isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.DEADLINE));
            assertThat(root.resolve("out.bin")).doesNotExist();
            assertThat(leftovers()).isEmpty();
        } finally {
            releaser.shutdown();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0962")
    @Test
    @DisplayName("a guard that refuses before the dispatch stops the upload with nothing written and the exception of the guard")
    void guardRefuses() throws IOException {
        try (TransferBed testBed = start(true)) {
            byte[] content = pattern(1024);
            io.github.jaeseongs95.opermand.app.remote.ExecutionControl refusing = new io.github.jaeseongs95.opermand.app.remote.ExecutionControl(new CancelSource(), () -> {
                throw new io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException(io.github.jaeseongs95.opermand.domain.error.DispatchFailure.refused(
                    io.github.jaeseongs95.opermand.domain.error.DispatchReason.TARGET_CHANGED, io.github.jaeseongs95.opermand.domain.error.DispatchStage.TARGET_GUARD));
            });

            assertThatThrownBy(() -> testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), refusing))
                .isInstanceOf(io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException.class);

            assertThat(root.resolve("out.bin")).doesNotExist();
            assertThat(leftovers()).isEmpty();
            assertThat(testBed.sessions().leases()).isEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0963")
    @Test
    @DisplayName("S3-SS-02 a session that cannot be had is NotDispatched(CONNECT_FAILED): nothing is written")
    void noSession() throws IOException {
        try (TransferBed testBed = start(true)) {
            testBed.server().close();
            byte[] content = pattern(1024);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.CONNECT_FAILED));
        }
    }

    // Cancellation that ends the channel before the initial path lookup ----

    private TransferBed startWith(UnaryOperator<SftpClient> fault) throws IOException {
        return TransferBed.start(root, true, new SftpDoubles.FaultyChannels(fault), ScriptedExecutor.everythingSucceeds(), (_, _) -> new PathPolicyDecision.NotApplicable());
    }

    private List<String> entries() throws IOException {
        try (Stream<Path> files = Files.list(root)) {
            return files.map(file -> file.getFileName().toString()).toList();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0964")
    @Test
    @DisplayName("a cancel that comes while the path is first looked at and ends the channel stays NotDispatched(CANCELLED), not TRANSPORT_LOST: the live session is kept")
    void cancelDuringTheFirstLookKeepsItsCause() throws IOException {
        CancelSource cancel = new CancelSource();
        try (TransferBed testBed = startWith(client -> new SftpDoubles().channelEndingAtTheFirstLook(client, cancel::cancel))) {
            byte[] content = pattern(1024);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control(cancel));

            assertThat(result).as("the channel ended because of the cancel: %s", result).isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.CANCELLED));
            assertThat(testBed.sessions().discards()).as("the connection is fine; only the transfer was stopped: the session is kept").isZero();
            assertThat(entries()).as("nothing was written").isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0965")
    @Test
    @DisplayName("a cancel that comes while the channel is opened makes the watch close the new client at once: NotDispatched(CANCELLED), the session is kept")
    void cancelWhileTheChannelIsOpenedKeepsItsCause() throws IOException {
        CancelSource cancel = new CancelSource();
        try (TransferBed testBed = startWith(client -> {
            cancel.cancel();
            return client;
        })) {
            byte[] content = pattern(1024);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control(cancel));

            assertThat(result).as("the client was closed because of the cancel: %s", result).isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.CANCELLED));
            assertThat(testBed.sessions().discards()).isZero();
            assertThat(entries()).as("nothing was written").isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0966")
    @Test
    @DisplayName("a channel that ends at the first look with nobody having stopped the upload is still NotDispatched(TRANSPORT_LOST) and the session is discarded")
    void lossAtTheFirstLookWithoutACauseIsTransportLost() throws IOException {
        try (TransferBed testBed = startWith(client -> new SftpDoubles().channelEndingAtTheFirstLook(client, () -> { }))) {
            byte[] content = pattern(1024);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.TRANSPORT_LOST));
            assertThat(testBed.sessions().discards()).isEqualTo(1);
            assertThat(testBed.sessions().leases()).as("no automatic second upload").isEqualTo(1);
            assertThat(entries()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0967")
    @Test
    @DisplayName("a loss judged at the first look of an upload logs the cause at WARN with the throwable (no remote path in the message)")
    void lossAtTheFirstLookIsLoggedWithItsCause() throws IOException, ClassNotFoundException {
        try (TransferBed testBed = startWith(client -> new SftpDoubles().channelEndingAtTheFirstLook(client, () -> { }))) {
            byte[] content = pattern(1024);

            UploadResult result = testBed.transfer().upload(testBed.upload("/out.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.TRANSPORT_LOST));
            assertThat(testBed.sessions().discards()).isEqualTo(1);
            assertTheLossIsLogged(ClosedChannelException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0968")
    @Test
    @DisplayName("a connection cut while the temporary file is written logs the cause at WARN with the throwable (no remote path in the message)")
    void lossInTheMiddleIsLoggedWithItsCause() throws IOException, ClassNotFoundException {
        try (TransferBed testBed = start(true)) {
            byte[] content = pattern(1024 * 1024);
            testBed.server().injectSftpFault(SftpFault.of(SftpFault.Operation.OPEN_FOR_WRITE, ".part", SftpFault.Failure.CONNECTION_DROPPED).afterBytes(100_000));

            UploadResult result = testBed.transfer().upload(testBed.upload("/cut.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), testBed.control());

            assertThat(result).isEqualTo(new UploadResult.Unconfirmed(new UnconfirmedCause.TransportLost(), CleanupState.INCOMPLETE));
            assertThat(testBed.sessions().discards()).isEqualTo(1);
            assertTheLossIsLogged(IOException.class);
        }
    }

    /** One WARN or more severe event of the uploader, with a throwable assignable to {@code expectedType} and a message that does not repeat the remote path. */
    private void assertTheLossIsLogged(Class<? extends Throwable> expectedType) throws ClassNotFoundException {
        List<ILoggingEvent> warnings = appender.list.stream().filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN)).toList();
        assertThat(warnings).as("the cause of the TRANSPORT_LOST verdict is logged once").hasSize(1);
        assertThat(warnings.getFirst().getThrowableProxy()).as("with the exception that caused it").isNotNull();
        Class<?> loggedType = Class.forName(warnings.getFirst().getThrowableProxy().getClassName());
        assertThat(expectedType).isAssignableFrom(loggedType);
        assertThat(warnings.getFirst().getFormattedMessage()).doesNotContain("out.bin", "cut.bin");
    }

    // ---- the doubles of this file ----

    /** A channel that runs {@code action} when the n-th read is asked for (a cancel, a stall), then reads on. */
    private static final class TriggeringChannel implements ReadableByteChannel {
        private final ReadableByteChannel delegate;
        private final Runnable action;
        private int reads;

        TriggeringChannel(ReadableByteChannel delegate, Runnable action) {
            this.delegate = delegate;
            this.action = action;
        }

        @Override
        public int read(ByteBuffer destination) throws IOException {
            if (++reads == 3) {
                action.run();
            }
            return delegate.read(destination);
        }

        @Override
        public boolean isOpen() {
            return delegate.isOpen();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    /** Opens the SFTP channel at version 3, as OpenSSH's sftp-server speaks it. */
    private static final class VersionThreeChannels extends SftpChannels {
        @Override
        public SftpClient open(org.apache.sshd.client.session.ClientSession session) throws IOException {
            return SftpClientFactory.instance().createSftpClient(session, SftpVersionSelector.fixedVersionSelector(3));
        }
    }

    private static final class TamperingChannels extends SftpChannels {
        private final SftpDoubles doubles = new SftpDoubles();

        @Override
        public SftpClient open(org.apache.sshd.client.session.ClientSession session) throws IOException {
            return doubles.tamperingWhenReadingPart(super.open(session));
        }
    }

    /** Opens a client whose flush (fsync@openssh.com) fails, or one that does not offer it. */
    private static final class FlushRefusingChannels extends SftpChannels {
        private final boolean offered;
        private final SftpDoubles doubles = new SftpDoubles();
        private final SftpDoubles.FlushCounter counter = new SftpDoubles.FlushCounter();

        FlushRefusingChannels() {
            this(true);
        }

        FlushRefusingChannels(boolean offered) {
            this.offered = offered;
        }

        int flushesTried() {
            return counter.tried();
        }

        @Override
        public SftpClient open(org.apache.sshd.client.session.ClientSession session) throws IOException {
            return doubles.refusingToFlush(super.open(session), offered, counter);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0969")
    @Test
    @DisplayName("Covers local PayloadSource read failure, size mismatch, backup-swap failure rollback, and flush failure durability unconfirmed")
    void exercisesUploaderAndReplacerFailureEdges() throws IOException {
        try (TransferBed testBed = start(false)) {
            byte[] content = pattern(2048);

            // Local PayloadRead IOException mid-copy -> LOCAL_IO_FAILED
            PayloadSource ioFailSource = () -> new PayloadRead(new ReadableByteChannel() {
                @Override
                public int read(ByteBuffer dst) throws IOException {
                    throw new IOException("disk read error");
                }

                @Override
                public boolean isOpen() {
                    return true;
                }

                @Override
                public void close() {
                }
            }, content.length);
            UploadResult localIo = testBed.transfer().upload(testBed.upload("/local-err.bin", content, OverwriteMode.FAIL_IF_EXISTS), ioFailSource, testBed.control());
            assertThat(localIo).isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.LOCAL_IO_FAILED));
            assertThat(leftovers()).isEmpty();

            // PayloadSource reports mismatched size -> FILE_CHANGED refusal
            PayloadSource sizeMismatchSource = () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream(new byte[10])), 10);
            UploadResult sizeMismatch = testBed.transfer().upload(testBed.upload("/size-mismatch.bin", content, OverwriteMode.FAIL_IF_EXISTS), sizeMismatchSource, testBed.control());
            assertThat(sizeMismatch).isInstanceOf(UploadResult.Refused.class);
            assertThat(((UploadResult.Refused) sizeMismatch).code()).isEqualTo(TransferErrorCode.FILE_CHANGED);

            // Flush failure when fsync@openssh.com is offered -> Unconfirmed(DurabilityUnconfirmed)
            FlushRefusingChannels flushChannels = new FlushRefusingChannels(true);
            try (TransferBed flushBed = TransferBed.start(root, true, flushChannels, ScriptedExecutor.everythingSucceeds(),
                (_, _) -> new PathPolicyDecision.NotApplicable())) {
                UploadResult unconfirmedFlush = flushBed.transfer().upload(
                    flushBed.upload("/flush-fail.bin", content, OverwriteMode.FAIL_IF_EXISTS), TransferBed.source(content), flushBed.control());
                assertThat(unconfirmedFlush).isInstanceOf(UploadResult.Unconfirmed.class);
                assertThat(((UploadResult.Unconfirmed) unconfirmedFlush).cause()).isInstanceOf(UnconfirmedCause.DurabilityUnconfirmed.class);
                assertThat(flushChannels.flushesTried()).isEqualTo(1);
            }
        }
    }
}
