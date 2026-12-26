package io.github.jaeseongs95.opermand.ssh.sftp;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.DownloadRequest;
import io.github.jaeseongs95.opermand.app.remote.DownloadResult;
import io.github.jaeseongs95.opermand.app.remote.ElevationPlan;
import io.github.jaeseongs95.opermand.app.remote.ElevationRequest;
import io.github.jaeseongs95.opermand.app.remote.ElevationResult;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.FileAccess;
import io.github.jaeseongs95.opermand.app.remote.FileMode;
import io.github.jaeseongs95.opermand.app.remote.FixedRemoteCommand;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.remote.PayloadSink;
import io.github.jaeseongs95.opermand.app.remote.PayloadSource;
import io.github.jaeseongs95.opermand.app.remote.PermissionRequest;
import io.github.jaeseongs95.opermand.app.remote.PermissionResult;
import io.github.jaeseongs95.opermand.app.remote.PermissionSupport;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.SinkResult;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.remote.UnconfirmedCause;
import io.github.jaeseongs95.opermand.app.remote.UploadRequest;
import io.github.jaeseongs95.opermand.app.remote.UploadResult;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.FileTime;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.channel.exception.SshChannelOpenException;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHPosixRenameExtension;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.apache.sshd.sftp.common.extensions.openssh.PosixRenameExtensionParser;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class SftpReplacerAndTransferBoundaryTest {

    private static final RemoteTarget TARGET = new RemoteTarget(
        new TargetId("sftp-host"), TargetRevision.of("a".repeat(64)), new ProfileAlias("writer"), AccessMode.READ_WRITE);
    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final byte[] PAYLOAD = "hello".getBytes(StandardCharsets.UTF_8);
    private static final Digest DIGEST = new Sha256Digester().digest(PAYLOAD);
    private static final SftpLocation LOC = new SftpLocation(new PosixRemotePath("/work/file.txt"));

    private final SftpFailureClassifier classifier = new SftpFailureClassifier();
    private final RemotePathChecker checker = new RemotePathChecker((id, p) -> new PathPolicyDecision.NotApplicable(), classifier);
    private final AtomicReplacer replacer = new AtomicReplacer(checker, classifier, new SecureRandom(), FIXED_CLOCK);

    @FunctionalInterface
    private interface StubMethod {
        Object invoke(Object proxy, Method method, Object[] args) throws Throwable;
    }

    private static SftpClient sftpProxy(StubMethod handler) {
        return (SftpClient) Proxy.newProxyInstance(
            SftpClient.class.getClassLoader(),
            new Class<?>[] {SftpClient.class},
            (p, m, a) -> switch (m.getName()) {
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-sftp-client";
                default -> handler.invoke(p, m, a);
            });
    }

    private static SftpClient.Attributes regularAttrs(long size, long mtimeMillis, int perms) {
        SftpClient.Attributes a = new SftpClient.Attributes();
        a.setType(SftpConstants.SSH_FILEXFER_TYPE_REGULAR);
        a.setPermissions(SftpConstants.S_IFREG | perms);
        a.setSize(size);
        a.setModifyTime(FileTime.fromMillis(mtimeMillis));
        return a;
    }

    private static SftpClient.Attributes dirAttrs() {
        SftpClient.Attributes a = new SftpClient.Attributes();
        a.setType(SftpConstants.SSH_FILEXFER_TYPE_DIRECTORY);
        a.setPermissions(SftpConstants.S_IFDIR | 0x1ED);
        return a;
    }

    private static SftpClient.CloseableHandle dummyHandle() {
        return new SftpClient.CloseableHandle("/work/file.txt", new byte[] {1}) {
            @Override public boolean isOpen() { return true; }
            @Override public void close() {}
        };
    }

    private static TaskScheduler noopScheduler() {
        return new TaskScheduler() {
            @Override public @NonNull ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
                return (ScheduledFuture<?>) Proxy.newProxyInstance(
                    ScheduledFuture.class.getClassLoader(),
                    new Class<?>[] {ScheduledFuture.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "cancel" -> true;
                        case "equals" -> p == a[0];
                        case "hashCode" -> System.identityHashCode(p);
                        case "toString" -> "stub-future";
                        default -> null;
                    });
            }
            @Override public @Nullable ScheduledFuture<?> schedule(@NonNull Runnable t, @NonNull Trigger tr) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable t, @NonNull Instant s, @NonNull Duration p) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable t, @NonNull Duration p) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable t, @NonNull Instant s, @NonNull Duration d) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable t, @NonNull Duration d) { throw new UnsupportedOperationException(); }
        };
    }

    private static ClientSession stubSession() {
        return (ClientSession) Proxy.newProxyInstance(
            ClientSession.class.getClassLoader(),
            new Class<?>[] {ClientSession.class},
            (p, m, a) -> switch (m.getName()) {
                case "isOpen" -> true;
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-session";
                default -> null;
            });
    }

    private static SessionSource leaseSource(AtomicInteger discards, AtomicInteger rejected) {
        return (target, cancel) -> new SessionAcquisition.Acquired(new SessionLease() {
            private final ClientSession session = stubSession();
            @Override public ClientSession session() { return session; }
            @Override public void openRejected() { rejected.incrementAndGet(); }
            @Override public void discard() { discards.incrementAndGet(); }
            @Override public void close() {}
        });
    }

    // ---- AtomicReplacer boundary tests ----

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4263")
    @Test
    @DisplayName("AtomicReplacer handles pre-replace inspect failures, unchanged checks, and rename failure paths")
    void atomicReplacerPreReplaceAndRenameFailures() {
        LeafState origState = LeafState.of(regularAttrs(5, 1000, 0x1A4));
        PathInspection origPresent = new PathInspection.Present(origState);
        PathInspection origAbsent = new PathInspection.Absent();

        // 1. Pre-replace inspect Lost -> Unconfirmed(TransportLost)
        SftpClient lostClient = sftpProxy((p, m, a) -> {
            if ("lstat".equals(m.getName())) {
                throw new IOException("eof");
            }
            return null;
        });
        assertThat(replacer.replace(new ReplaceJob(lostClient, LOC, ".opermand-t.part", origAbsent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isEqualTo(new UploadResult.Unconfirmed(new UnconfirmedCause.TransportLost(), CleanupState.INCOMPLETE));

        // 2. Pre-replace inspect Refused + remove temp fails -> CleanupUnconfirmed
        SftpClient refusedClient = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "denied");
            case "remove" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "cannot remove");
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(refusedClient, LOC, ".opermand-t.part", origAbsent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isEqualTo(new UploadResult.Unconfirmed(new UnconfirmedCause.CleanupUnconfirmed(".opermand-t.part"), CleanupState.INCOMPLETE));

        // 3. !unchanged: Absent -> Present with FAIL_IF_EXISTS (DESTINATION_EXISTS) vs REPLACE (FILE_CHANGED)
        SftpClient nowPresent = sftpProxy((p, m, a) -> {
            if ("lstat".equals(m.getName())) {
                return ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            }
            return null;
        });
        assertThat(replacer.replace(new ReplaceJob(nowPresent, LOC, ".opermand-t.part", origAbsent, OverwriteMode.FAIL_IF_EXISTS, 5, DIGEST)))
            .isInstanceOfSatisfying(UploadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.DESTINATION_EXISTS));
        assertThat(replacer.replace(new ReplaceJob(nowPresent, LOC, ".opermand-t.part", origAbsent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isInstanceOfSatisfying(UploadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.FILE_CHANGED));

        // 4. posixRename throws IOException (TRANSPORT_LOST) -> Unconfirmed(TransportLost)
        OpenSSHPosixRenameExtension failingPosix = (OpenSSHPosixRenameExtension) Proxy.newProxyInstance(
            OpenSSHPosixRenameExtension.class.getClassLoader(),
            new Class<?>[] {OpenSSHPosixRenameExtension.class},
            (p, m, a) -> switch (m.getName()) {
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-failing-posix-rename";
                default -> throw new IOException("eof");
            });
        SftpClient posixFailClient = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "getServerExtensions" -> new java.util.TreeMap<>(Map.of(PosixRenameExtensionParser.NAME, new byte[0]));
            case "getExtension" -> failingPosix;
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(posixFailClient, LOC, ".opermand-t.part", origPresent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isEqualTo(new UploadResult.Unconfirmed(new UnconfirmedCause.TransportLost(), CleanupState.INCOMPLETE));

        // 6. noClobberRename fails with PLAIN_FAILURE: targetExists true (REPLACE -> FILE_CHANGED), and targetExists false -> falls back to classifier
        AtomicInteger lstatCalls = new AtomicInteger();
        SftpClient renameFailTargetAppeared = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("file.txt")) {
                    if (lstatCalls.incrementAndGet() == 1) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield regularAttrs(5, 1000, 0x1A4);
                }
                yield dirAttrs();
            }
            case "rename" -> throw new SftpException(SftpConstants.SSH_FX_FAILURE, "exists");
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(renameFailTargetAppeared, LOC, ".opermand-t.part", origAbsent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isInstanceOfSatisfying(UploadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.FILE_CHANGED));

        lstatCalls.set(0);
        assertThat(replacer.replace(new ReplaceJob(renameFailTargetAppeared, LOC, ".opermand-t.part", origAbsent, OverwriteMode.FAIL_IF_EXISTS, 5, DIGEST)))
            .isInstanceOfSatisfying(UploadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.DESTINATION_EXISTS));

        SftpClient renameFailNoTarget = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                if (((String) a[0]).endsWith("file.txt")) {
                    throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                }
                yield dirAttrs();
            }
            case "rename" -> throw new SftpException(SftpConstants.SSH_FX_FILE_ALREADY_EXISTS, "strange");
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(renameFailNoTarget, LOC, ".opermand-t.part", origAbsent, OverwriteMode.FAIL_IF_EXISTS, 5, DIGEST)))
            .isInstanceOf(UploadResult.Refused.class);

        // 7. renameFailed probe distinguishes transport loss and permission denied from SSH_FX_NO_SUCH_FILE
        AtomicInteger probeLostCalls = new AtomicInteger();
        SftpClient renameFailProbeLost = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                if (((String) a[0]).endsWith("file.txt")) {
                    if (probeLostCalls.incrementAndGet() == 1) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    throw new IOException("connection dropped during target probe");
                }
                yield dirAttrs();
            }
            case "rename" -> throw new SftpException(SftpConstants.SSH_FX_FAILURE, "exists");
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(renameFailProbeLost, LOC, ".opermand-t.part", origAbsent, OverwriteMode.FAIL_IF_EXISTS, 5, DIGEST)))
            .isEqualTo(new UploadResult.Unconfirmed(new UnconfirmedCause.TransportLost(), CleanupState.INCOMPLETE));

        AtomicInteger probeDeniedCalls = new AtomicInteger();
        SftpClient renameFailProbeDenied = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                if (((String) a[0]).endsWith("file.txt")) {
                    if (probeDeniedCalls.incrementAndGet() == 1) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "stat denied");
                }
                yield dirAttrs();
            }
            case "rename" -> throw new SftpException(SftpConstants.SSH_FX_FILE_ALREADY_EXISTS, "exists");
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(renameFailProbeDenied, LOC, ".opermand-t.part", origAbsent, OverwriteMode.FAIL_IF_EXISTS, 5, DIGEST)))
            .isInstanceOfSatisfying(UploadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.PERMISSION_DENIED));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4264")
    @Test
    @DisplayName("AtomicReplacer backupSwap, confirm, removeNewFile, and restoreFromBackup cover all failure and cleanup branches")
    void atomicReplacerBackupSwapConfirmAndRestoreBranches() {
        LeafState origState = LeafState.of(regularAttrs(5, 1000, 0x1A4));
        PathInspection origPresent = new PathInspection.Present(origState);
        PathInspection origAbsent = new PathInspection.Absent();

        // 1. backupSwap first rename fails -> renameFailed
        SftpClient firstRenameFail = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "getServerExtensions" -> new java.util.TreeMap<String, byte[]>();
            case "rename" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "no rename");
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(firstRenameFail, LOC, ".opermand-t.part", origPresent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isInstanceOfSatisfying(UploadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.PERMISSION_DENIED));

        // 2. backupSwap second rename fails with IOException (Lost) -> Unconfirmed(RestoreUnconfirmed)
        AtomicInteger renameCount1 = new AtomicInteger();
        SftpClient secondRenameLost = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "getServerExtensions" -> new java.util.TreeMap<String, byte[]>();
            case "rename" -> {
                if (renameCount1.incrementAndGet() == 2) {
                    throw new IOException("eof");
                }
                yield null;
            }
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(secondRenameLost, LOC, ".opermand-t.part", origPresent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isInstanceOfSatisfying(UploadResult.Unconfirmed.class, u ->
                assertThat(u.cause()).isInstanceOf(UnconfirmedCause.RestoreUnconfirmed.class));

        // 3. backupSwap succeeds, confirm lstat returns IOException (Lost) -> Unconfirmed(RestoreUnconfirmed)
        AtomicInteger lstatCount2 = new AtomicInteger();
        SftpClient confirmLostWithBackup = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("file.txt")) {
                    if (lstatCount2.incrementAndGet() == 1) {
                        yield regularAttrs(5, 1000, 0x1A4);
                    }
                    throw new IOException("lost on confirm");
                }
                yield dirAttrs();
            }
            case "getServerExtensions" -> new java.util.TreeMap<String, byte[]>();
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(confirmLostWithBackup, LOC, ".opermand-t.part", origPresent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isInstanceOfSatisfying(UploadResult.Unconfirmed.class, u ->
                assertThat(u.cause()).isInstanceOf(UnconfirmedCause.RestoreUnconfirmed.class));

        // 4. backupSwap succeeds, confirm succeeds, removing backup fails -> Unconfirmed(CleanupUnconfirmed)
        SftpClient backupCleanupFails = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "getServerExtensions" -> new java.util.TreeMap<String, byte[]>();
            case "open" -> dummyHandle();
            case "stat" -> regularAttrs(5, 1000, 0x1A4);
            case "remove" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "cannot remove backup");
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(backupCleanupFails, LOC, ".opermand-t.part", origPresent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isInstanceOfSatisfying(UploadResult.Unconfirmed.class, u ->
                assertThat(u.cause()).isInstanceOf(UnconfirmedCause.CleanupUnconfirmed.class));

        // 5. noClobberRename: confirm lstat returns non-regular -> removeNewFile fails -> Unconfirmed(DurabilityUnconfirmed)
        AtomicInteger lstat3 = new AtomicInteger();
        SftpClient nonRegAndRemoveFails = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("file.txt")) {
                    if (lstat3.incrementAndGet() == 1) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield dirAttrs();
                }
                yield dirAttrs();
            }
            case "remove" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "cannot remove");
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(nonRegAndRemoveFails, LOC, ".opermand-t.part", origAbsent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isEqualTo(new UploadResult.Unconfirmed(new UnconfirmedCause.DurabilityUnconfirmed(), CleanupState.INCOMPLETE));

        // 6. confirm lstat size mismatch -> removeNewFile succeeds -> RolledBack
        AtomicInteger lstat4 = new AtomicInteger();
        SftpClient sizeMismatchNew = sftpProxy((p, m, a) -> {
            if ("lstat".equals(m.getName())) {
                String path = (String) a[0];
                if (path.endsWith("file.txt")) {
                    int c = lstat4.incrementAndGet();
                    if (c == 1 || c == 3) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    return regularAttrs(99, 1000, 0x1A4);
                }
                return dirAttrs();
            }
            return null;
        });
        assertThat(replacer.replace(new ReplaceJob(sizeMismatchNew, LOC, ".opermand-t.part", origAbsent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isInstanceOf(UploadResult.RolledBack.class);

        // 7. confirm handle stat size mismatch & handle stat IOException
        AtomicInteger lstat5 = new AtomicInteger();
        SftpClient handleStatWrongSize = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("file.txt")) {
                    int c = lstat5.incrementAndGet();
                    if (c == 1 || c == 3) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield regularAttrs(5, 1000, 0x1A4);
                }
                yield dirAttrs();
            }
            case "open" -> dummyHandle();
            case "stat" -> regularAttrs(99, 1000, 0x1A4);
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(handleStatWrongSize, LOC, ".opermand-t.part", origAbsent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isInstanceOf(UploadResult.RolledBack.class);

        AtomicInteger lstat6 = new AtomicInteger();
        SftpClient handleStatIoErr = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("file.txt")) {
                    if (lstat6.incrementAndGet() == 1) {
                        throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                    }
                    yield regularAttrs(5, 1000, 0x1A4);
                }
                yield dirAttrs();
            }
            case "open" -> dummyHandle();
            case "stat" -> throw new IOException("eof on stat");
            default -> null;
        });
        assertThat(replacer.replace(new ReplaceJob(handleStatIoErr, LOC, ".opermand-t.part", origAbsent, OverwriteMode.REPLACE, 5, DIGEST)))
            .isEqualTo(new UploadResult.Unconfirmed(new UnconfirmedCause.TransportLost(), CleanupState.INCOMPLETE));

        // 8. restoreFromBackup failure paths:
        //    8a) remove(file) throws PERMISSION_DENIED -> RestoreUnconfirmed
        //    8b) rename(backup, file) throws IOException -> RestoreUnconfirmed
        //    8c) inspect after restore mismatches -> RestoreUnconfirmed
        //    8d) remove(temp) fails after restore -> CleanupUnconfirmed
        for (String mode : List.of("removeFail", "renameFail", "inspectMismatch", "tempRemoveFail")) {
            AtomicInteger ren = new AtomicInteger();
            AtomicInteger lst = new AtomicInteger();
            SftpClient client = sftpProxy((p, m, a) -> switch (m.getName()) {
                case "lstat" -> {
                    String path = (String) a[0];
                    if (path.endsWith("file.txt")) {
                        int c = lst.incrementAndGet();
                        if (c == 1) {
                            yield regularAttrs(5, 1000, 0x1A4);
                        }
                        yield "inspectMismatch".equals(mode) ? regularAttrs(9, 2000, 0x1A4) : regularAttrs(5, 1000, 0x1A4);
                    }
                    yield dirAttrs();
                }
                case "getServerExtensions" -> new java.util.TreeMap<String, byte[]>();
                case "rename" -> {
                    int c = ren.incrementAndGet();
                    if (c == 2) {
                        throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "refused");
                    }
                    if (c == 3 && "renameFail".equals(mode)) {
                        throw new IOException("restore rename failed");
                    }
                    yield null;
                }
                case "remove" -> {
                    String path = (String) a[0];
                    if (path.endsWith("file.txt") && "removeFail".equals(mode)) {
                        throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "cannot remove");
                    }
                    if (path.endsWith(".part") && "tempRemoveFail".equals(mode)) {
                        throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "cannot remove temp");
                    }
                    yield null;
                }
                default -> null;
            });
            UploadResult res = replacer.replace(new ReplaceJob(client, LOC, ".opermand-t.part", origPresent, OverwriteMode.REPLACE, 5, DIGEST));
            assertThat(res).as(mode).isInstanceOfSatisfying(UploadResult.Unconfirmed.class, u -> {
                if ("tempRemoveFail".equals(mode)) {
                    assertThat(u.cause()).isInstanceOf(UnconfirmedCause.CleanupUnconfirmed.class);
                } else {
                    assertThat(u.cause()).isInstanceOf(UnconfirmedCause.RestoreUnconfirmed.class);
                }
            });
        }
    }

    // ---- MinaRemoteFileTransfer boundary tests ----

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4265")
    @Test
    @DisplayName("MinaRemoteFileTransfer covers elevation plan routing, hidden link verdicts, and elevated/direct chmod failures")
    void minaRemoteFileTransferRoutingAndPermissionsBoundaries() {
        AtomicReference<ElevationResult> adminResult = new AtomicReference<>(new ElevationResult.Granted());
        AtomicReference<HiddenLinkProbe.Verdict> linkVerdict = new AtomicReference<>(new HiddenLinkProbe.Clear());
        AtomicReference<SftpClient> sftpClientRef = new AtomicReference<>();
        AtomicReference<SudoSftpChannels.Opening> sudoOpeningRef = new AtomicReference<>();
        AtomicReference<IOException> plainOpenFailure = new AtomicReference<>();
        AtomicInteger discards = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        ElevationProbe stubElevProbe = new ElevationProbe((r, s, c) -> { throw new AssertionError(); }, TargetLookup.NotRegistered::new) {
            @Override public ElevationResult check(ElevationRequest request, ExecutionControl control) {
                return adminResult.get();
            }
        };
        SftpChannels stubChannels = new SftpChannels() {
            @Override public SftpClient open(ClientSession session) throws IOException {
                if (plainOpenFailure.get() != null) {
                    throw plainOpenFailure.get();
                }
                return sftpClientRef.get();
            }
        };
        SudoSftpChannels stubSudo = new SudoSftpChannels(stubChannels, classifier) {
            @Override public Opening open(ClientSession session, RemoteTarget target, TransferWatch watch) {
                return sudoOpeningRef.get();
            }
        };
        HiddenLinkProbe stubProbe = new HiddenLinkProbe() {
            @Override public boolean applies(RemotePath path) { return true; }
            @Override public Verdict check(RemoteTarget t, RemotePath p, TransferLimits l, ExecutionControl c) { return linkVerdict.get(); }
        };

        SftpUploader uploader = new SftpUploader(checker, replacer, classifier, stubChannels, new SpaceProbe());
        SftpDownloader downloader = new SftpDownloader(checker, classifier, stubChannels);
        MinaRemoteFileTransfer transfer = new MinaRemoteFileTransfer(
            leaseSource(discards, rejected), stubChannels, checker, uploader, downloader, classifier,
            stubSudo, stubElevProbe, noopScheduler(), FIXED_CLOCK, List.of(stubProbe));

        ExecutionControl ctrl = new ExecutionControl(new CancelSource(), () -> { });
        PayloadSource src = () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream(PAYLOAD)), PAYLOAD.length);
        PayloadSink sink = chunk -> new SinkResult.Accepted();
        PosixRemotePath path = new PosixRemotePath("/work/file.txt");
        ElevationPlan.WindowsAdministratorCheck winPlan = new ElevationPlan.WindowsAdministratorCheck(new FixedRemoteCommand("whoami", "whoami"));

        // 1. HiddenLinkProbe.Unverified for download and applyPermissions
        linkVerdict.set(new HiddenLinkProbe.Unverified());
        assertThat(transfer.download(new DownloadRequest(TARGET, path, new FileAccess.Direct(), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults()), sink, ctrl))
            .isInstanceOfSatisfying(DownloadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.INVALID_REQUEST));
        assertThat(transfer.applyPermissions(new PermissionRequest(TARGET, path, new FileMode(0x180),
            new PermissionSupport.Supported(), new FileAccess.Direct(), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults()), ctrl))
            .isInstanceOfSatisfying(PermissionResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.INVALID_REQUEST));
        linkVerdict.set(new HiddenLinkProbe.Clear());

        // 2. Upload with WindowsAdministratorCheck (NotApplicable, Unavailable) & NotSupported
        adminResult.set(new ElevationResult.NotApplicable(TargetOs.LINUX));
        assertThat(transfer.upload(new UploadRequest(TARGET, path, PAYLOAD.length, DIGEST, OverwriteMode.REPLACE,
            new FileAccess.Elevated(winPlan), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults()), src, ctrl))
            .isInstanceOfSatisfying(UploadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.INVALID_REQUEST));

        adminResult.set(new ElevationResult.Unavailable(TransferFailureCause.DEADLINE));
        assertThat(transfer.upload(new UploadRequest(TARGET, path, PAYLOAD.length, DIGEST, OverwriteMode.REPLACE,
            new FileAccess.Elevated(winPlan), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults()), src, ctrl))
            .isEqualTo(new UploadResult.NotDispatched(TransferFailureCause.DEADLINE));

        // 3. Download with WindowsAdministratorCheck (Denied, NotApplicable, Unavailable, Granted -> Refused via SFTP)
        adminResult.set(new ElevationResult.Denied());
        assertThat(transfer.download(new DownloadRequest(TARGET, path, new FileAccess.Elevated(winPlan), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults()), sink, ctrl))
            .isInstanceOfSatisfying(DownloadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.PERMISSION_DENIED));

        adminResult.set(new ElevationResult.NotApplicable(TargetOs.LINUX));
        assertThat(transfer.download(new DownloadRequest(TARGET, path, new FileAccess.Elevated(winPlan), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults()), sink, ctrl))
            .isInstanceOfSatisfying(DownloadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.INVALID_REQUEST));

        adminResult.set(new ElevationResult.Unavailable(TransferFailureCause.CANCELLED));
        assertThat(transfer.download(new DownloadRequest(TARGET, path, new FileAccess.Elevated(winPlan), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults()), sink, ctrl))
            .isEqualTo(new DownloadResult.Failed(TransferFailureCause.CANCELLED));

        adminResult.set(new ElevationResult.Granted());
        sftpClientRef.set(sftpProxy((p, m, a) -> {
            if ("lstat".equals(m.getName())) {
                if (((String) a[0]).endsWith("file.txt")) {
                    throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "absent");
                }
                return dirAttrs();
            }
            return null;
        }));
        assertThat(transfer.download(new DownloadRequest(TARGET, path, new FileAccess.Elevated(winPlan), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults()), sink, ctrl))
            .isInstanceOfSatisfying(DownloadResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.FILE_NOT_FOUND));

        // 4. applyPermissions with WindowsAdministratorCheck
        assertThat(transfer.applyPermissions(new PermissionRequest(TARGET, path, new FileMode(0x180), new PermissionSupport.Supported(),
            new FileAccess.Elevated(winPlan), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults()), ctrl))
            .isInstanceOfSatisfying(PermissionResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.INVALID_REQUEST));

        // 5. Direct setPermissions: setStat throws SftpException (Refusal), IOException (Lost), readBack non-regular, readBack bits mismatch, readBack IOException (Lost)
        PermissionRequest directPerm = new PermissionRequest(TARGET, path, new FileMode(0x180),
            new PermissionSupport.Supported(), new FileAccess.Direct(), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults());

        sftpClientRef.set(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "setStat" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "no chmod");
            default -> null;
        }));
        assertThat(transfer.applyPermissions(directPerm, ctrl))
            .isInstanceOfSatisfying(PermissionResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.PERMISSION_DENIED));

        sftpClientRef.set(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "setStat" -> throw new IOException("eof");
            default -> null;
        }));
        assertThat(transfer.applyPermissions(directPerm, ctrl)).isInstanceOf(PermissionResult.Unconfirmed.class);

        AtomicInteger lstatCount = new AtomicInteger();
        sftpClientRef.set(sftpProxy((p, m, a) -> {
            if ("lstat".equals(m.getName())) {
                if (((String) a[0]).endsWith("file.txt")) {
                    return lstatCount.incrementAndGet() == 1 ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
                }
                return dirAttrs();
            }
            return null;
        }));
        assertThat(transfer.applyPermissions(directPerm, ctrl))
            .isInstanceOfSatisfying(PermissionResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.UNSAFE_PATH));

        lstatCount.set(0);
        sftpClientRef.set(sftpProxy((p, m, a) -> {
            if ("lstat".equals(m.getName())) {
                if (((String) a[0]).endsWith("file.txt")) {
                    return regularAttrs(5, 1000, 0x1A4);
                }
                return dirAttrs();
            }
            return null;
        }));
        assertThat(transfer.applyPermissions(directPerm, ctrl))
            .isInstanceOfSatisfying(PermissionResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.INVALID_REQUEST));

        lstatCount.set(0);
        sftpClientRef.set(sftpProxy((p, m, a) -> {
            if ("lstat".equals(m.getName())) {
                if (((String) a[0]).endsWith("file.txt")) {
                    if (lstatCount.incrementAndGet() == 1) {
                        return regularAttrs(5, 1000, 0x1A4);
                    }
                    throw new IOException("lost on readback");
                }
                return dirAttrs();
            }
            return null;
        }));
        assertThat(transfer.applyPermissions(directPerm, ctrl)).isInstanceOf(PermissionResult.Unconfirmed.class);

        // 6. Elevated setPermissions matrix (handle open/stat/non-regular/changed/setStat/readBack/Applied)
        PermissionRequest elevPerm = new PermissionRequest(TARGET, path, new FileMode(0x180),
            new PermissionSupport.Supported(),
            new FileAccess.Elevated(new ElevationPlan.SudoNonInteractive(new FixedRemoteCommand("sudo-probe", "sudo -n true"))),
            new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults());

        // 6a. open throws Refusal and Lost
        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "open" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "no open");
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, ctrl))
            .isInstanceOfSatisfying(PermissionResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.PERMISSION_DENIED));

        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "open" -> throw new IOException("eof open");
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, ctrl))
            .isEqualTo(new PermissionResult.NotDispatched(TransferFailureCause.TRANSPORT_LOST));

        // 6b. fstat throws Refusal, Lost, returns non-regular, returns changed state
        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "open" -> dummyHandle();
            case "stat" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "no stat");
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, ctrl))
            .isInstanceOfSatisfying(PermissionResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.PERMISSION_DENIED));

        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "open" -> dummyHandle();
            case "stat" -> throw new IOException("eof stat");
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, ctrl))
            .isEqualTo(new PermissionResult.NotDispatched(TransferFailureCause.TRANSPORT_LOST));

        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "open" -> dummyHandle();
            case "stat" -> dirAttrs();
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, ctrl))
            .isInstanceOfSatisfying(PermissionResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.UNSAFE_PATH));

        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "open" -> dummyHandle();
            case "stat" -> regularAttrs(9, 1000, 0x1A4);
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, ctrl))
            .isInstanceOfSatisfying(PermissionResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.FILE_CHANGED));

        // 6c. fsetstat throws Refusal, Lost; post-fsetstat fstat throws IOException; post-fsetstat bits mismatch; and full success -> Applied
        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "open" -> dummyHandle();
            case "stat" -> regularAttrs(5, 1000, 0x1A4);
            case "setStat" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "no fsetstat");
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, ctrl))
            .isInstanceOfSatisfying(PermissionResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.PERMISSION_DENIED));

        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "open" -> dummyHandle();
            case "stat" -> regularAttrs(5, 1000, 0x1A4);
            case "setStat" -> throw new IOException("eof fsetstat");
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, ctrl)).isInstanceOf(PermissionResult.Unconfirmed.class);

        AtomicInteger fstatCall = new AtomicInteger();
        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "open" -> dummyHandle();
            case "stat" -> {
                if (fstatCall.incrementAndGet() == 1) {
                    yield regularAttrs(5, 1000, 0x1A4);
                }
                throw new IOException("eof second fstat");
            }
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, ctrl)).isInstanceOf(PermissionResult.Unconfirmed.class);

        AtomicInteger fstatOk = new AtomicInteger();
        AtomicInteger lstatOk = new AtomicInteger();
        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                if (((String) a[0]).endsWith("file.txt")) {
                    yield lstatOk.incrementAndGet() == 1 ? regularAttrs(5, 1000, 0x1A4) : regularAttrs(5, 1000, 0x180);
                }
                yield dirAttrs();
            }
            case "open" -> dummyHandle();
            case "stat" -> fstatOk.incrementAndGet() == 1 ? regularAttrs(5, 1000, 0x1A4) : regularAttrs(5, 1000, 0x180);
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, ctrl)).isEqualTo(new PermissionResult.Applied());

        // 7. attempt() openRejected on sudo ChannelFailed(true) and plain SshChannelOpenException, plus NoServer refusal on permissionsOver
        sudoOpeningRef.set(new SudoSftpChannels.Opening.NoServer());
        assertThat(transfer.applyPermissions(elevPerm, ctrl))
            .isInstanceOfSatisfying(PermissionResult.Refused.class, r -> assertThat(r.code()).isEqualTo(TransferErrorCode.INVALID_REQUEST));

        // 8. Watch canceled right after inspect (direct), during elevated open, during elevated fstat, and right before elevated disarm -> NotDispatched(CANCELLED)
        CancelSource cancelAfterInspect = new CancelSource();
        AtomicInteger directSetStatCalls = new AtomicInteger();
        sftpClientRef.set(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                if (((String) a[0]).endsWith("file.txt")) {
                    cancelAfterInspect.cancel();
                    yield regularAttrs(5, 1000, 0x1A4);
                }
                yield dirAttrs();
            }
            case "setStat" -> {
                directSetStatCalls.incrementAndGet();
                throw new IOException("channel already closed");
            }
            default -> null;
        }));
        assertThat(transfer.applyPermissions(directPerm, new ExecutionControl(cancelAfterInspect, () -> { })))
            .isEqualTo(new PermissionResult.NotDispatched(TransferFailureCause.CANCELLED));
        assertThat(directSetStatCalls.get()).isZero();

        CancelSource cancelInElevOpen = new CancelSource();
        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "open" -> {
                cancelInElevOpen.cancel();
                throw new IOException("closed by cancel");
            }
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, new ExecutionControl(cancelInElevOpen, () -> { })))
            .isEqualTo(new PermissionResult.NotDispatched(TransferFailureCause.CANCELLED));

        CancelSource cancelInElevStat = new CancelSource();
        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "open" -> dummyHandle();
            case "stat" -> {
                cancelInElevStat.cancel();
                throw new IOException("closed by cancel");
            }
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, new ExecutionControl(cancelInElevStat, () -> { })))
            .isEqualTo(new PermissionResult.NotDispatched(TransferFailureCause.CANCELLED));

        CancelSource cancelBeforeElevDisarm = new CancelSource();
        AtomicInteger elevSetStatCalls = new AtomicInteger();
        sudoOpeningRef.set(new SudoSftpChannels.Opening.Opened(sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(5, 1000, 0x1A4) : dirAttrs();
            case "open" -> dummyHandle();
            case "stat" -> {
                cancelBeforeElevDisarm.cancel();
                yield regularAttrs(5, 1000, 0x1A4);
            }
            case "setStat" -> {
                elevSetStatCalls.incrementAndGet();
                throw new IOException("channel already closed");
            }
            default -> null;
        })));
        assertThat(transfer.applyPermissions(elevPerm, new ExecutionControl(cancelBeforeElevDisarm, () -> { })))
            .isEqualTo(new PermissionResult.NotDispatched(TransferFailureCause.CANCELLED));
        assertThat(elevSetStatCalls.get()).isZero();

        sudoOpeningRef.set(new SudoSftpChannels.Opening.ChannelFailed(true));
        assertThat(transfer.applyPermissions(elevPerm, ctrl))
            .isEqualTo(new PermissionResult.NotDispatched(TransferFailureCause.CHANNEL_OPEN_FAILED));

        plainOpenFailure.set(new IOException("open fail", new SshChannelOpenException(1, 2, "max")));
        assertThat(transfer.applyPermissions(directPerm, ctrl))
            .isEqualTo(new PermissionResult.NotDispatched(TransferFailureCause.CHANNEL_OPEN_FAILED));
        assertThat(rejected.get()).isEqualTo(2);
    }
}
