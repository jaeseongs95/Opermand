package io.github.jaeseongs95.opermand.ssh.sftp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.FileAccess;
import io.github.jaeseongs95.opermand.app.remote.FileDiagnostic;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.remote.PayloadSource;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.ReplaceMethod;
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
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class AtomicReplacerMetadataPreservingTest {

    private static final RemoteTarget TARGET = new RemoteTarget(
        new TargetId("win-host"), TargetRevision.of("a".repeat(64)), new ProfileAlias("writer"), AccessMode.READ_WRITE);
    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final byte[] PAYLOAD = "updated".getBytes(StandardCharsets.UTF_8);
    private static final Digest DIGEST = new Sha256Digester().digest(PAYLOAD);
    private static final SftpLocation WIN_LOC = new SftpLocation(new WindowsRemotePath("C:/work/file.txt"));
    private static final SftpLocation POSIX_LOC = new SftpLocation(new PosixRemotePath("/work/file.txt"));
    private static final String TEMP_NAME = ".opermand-0123456789abcdef.part";

    private final SftpFailureClassifier classifier = new SftpFailureClassifier();
    private final RemotePathChecker checker = new RemotePathChecker((id, path) -> new PathPolicyDecision.NotApplicable(), classifier);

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

    private static SftpClient.Attributes regularAttrs(long size, long mtimeMillis) {
        SftpClient.Attributes a = new SftpClient.Attributes();
        a.setType(SftpConstants.SSH_FILEXFER_TYPE_REGULAR);
        a.setPermissions(SftpConstants.S_IFREG | 0x1A4);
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

    private static SftpClient.CloseableHandle dummyHandle(String path) {
        return new SftpClient.CloseableHandle(path, new byte[] {1}) {
            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
                // test handle
            }
        };
    }

    private static TaskScheduler noopScheduler() {
        return new TaskScheduler() {
            @Override
            public @NonNull ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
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

            @Override
            public @Nullable ScheduledFuture<?> schedule(@NonNull Runnable t, @NonNull Trigger tr) {
                throw new IllegalStateException("unexpected schedule");
            }

            @Override
            public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable t, @NonNull Instant s, @NonNull Duration p) {
                throw new IllegalStateException("unexpected scheduleAtFixedRate");
            }

            @Override
            public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable t, @NonNull Duration p) {
                throw new IllegalStateException("unexpected scheduleAtFixedRate");
            }

            @Override
            public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable t, @NonNull Instant s, @NonNull Duration d) {
                throw new IllegalStateException("unexpected scheduleWithFixedDelay");
            }

            @Override
            public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable t, @NonNull Duration d) {
                throw new IllegalStateException("unexpected scheduleWithFixedDelay");
            }
        };
    }

    private static SessionLease stubLease() {
        ClientSession session = (ClientSession) Proxy.newProxyInstance(
            ClientSession.class.getClassLoader(),
            new Class<?>[] {ClientSession.class},
            (p, m, a) -> switch (m.getName()) {
                case "isOpen" -> true;
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-session";
                default -> null;
            });
        return new SessionLease() {
            @Override
            public ClientSession session() {
                return session;
            }

            @Override
            public void discard() {
                // test lease
            }

            @Override
            public void close() {
                // test lease
            }
        };
    }

    private static MetadataPreservingReplacer windowsStub(AtomicReference<String> capturedBackup,
                                                          java.util.function.Function<String, MetadataPreservingReplacer.Outcome> responder) {
        return new MetadataPreservingReplacer() {
            @Override
            public boolean applies(RemotePath path) {
                return path instanceof WindowsRemotePath;
            }

            @Override
            public Outcome replace(RemoteTarget target, RemotePath targetPath, String tempName, String backupName, TransferLimits limits) {
                capturedBackup.set(backupName);
                return responder.apply(backupName);
            }
        };
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0884")
    @Test
    @DisplayName("AtomicReplacer dispatches matching Windows overwrites to MetadataPreservingReplacer, confirms read-back, and removes the backup")
    void dispatchesToMetadataReplacerAndCleansUpBackup() {
        LeafState origState = LeafState.of(regularAttrs(4, 1000));
        PathInspection origPresent = new PathInspection.Present(origState);
        AtomicReference<String> capturedBackup = new AtomicReference<>();
        List<String> removedPaths = new ArrayList<>();
        AtomicInteger lstatCalls = new AtomicInteger();

        SftpClient client = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("file.txt")) {
                    yield lstatCalls.incrementAndGet() == 1 ? regularAttrs(4, 1000) : regularAttrs(PAYLOAD.length, 2000);
                }
                yield dirAttrs();
            }
            case "open" -> dummyHandle("/C:/work/file.txt");
            case "stat" -> regularAttrs(PAYLOAD.length, 2000);
            case "getServerExtensions" -> new TreeMap<String, byte[]>();
            case "remove" -> {
                removedPaths.add((String) a[0]);
                yield null;
            }
            case "rename" -> throw new AssertionError("SFTP rename must not be called when MetadataPreservingReplacer applies");
            default -> null;
        });

        AtomicReplacer replacer = new AtomicReplacer(checker, classifier, new SecureRandom(), FIXED_CLOCK,
            List.of(windowsStub(capturedBackup, bak -> new MetadataPreservingReplacer.Replaced(ReplaceMethod.WINDOWS_REPLACE_FILE))));

        UploadResult result = replacer.replace(
            new ReplaceJob(client, WIN_LOC, TEMP_NAME, origPresent, OverwriteMode.REPLACE, PAYLOAD.length, DIGEST, TARGET, TransferLimits.defaults()));

        assertThat(result).isEqualTo(new UploadResult.Published(DIGEST, NOW, ReplaceMethod.WINDOWS_REPLACE_FILE));
        assertThat(capturedBackup.get()).startsWith(".opermand-bak-");
        assertThat(removedPaths).containsExactly("/C:/work/" + capturedBackup.get());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0885")
    @Test
    @DisplayName("AtomicReplacer rolls back from backup when read-back confirmation fails after metadata-preserving replacement")
    void rollsBackFromBackupWhenReadBackFails() {
        LeafState origState = LeafState.of(regularAttrs(4, 1000));
        PathInspection origPresent = new PathInspection.Present(origState);
        AtomicReference<String> capturedBackup = new AtomicReference<>();
        List<String> renamedPairs = new ArrayList<>();
        AtomicInteger lstatCalls = new AtomicInteger();

        SftpClient client = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("file.txt")) {
                    int call = lstatCalls.incrementAndGet();
                    if (call == 2) {
                        yield regularAttrs(999, 2000); // confirmation size mismatch
                    }
                    yield regularAttrs(4, 1000);
                }
                yield dirAttrs();
            }
            case "rename" -> {
                renamedPairs.add(a[0] + " -> " + a[1]);
                yield null;
            }
            case "remove" -> {
                String path = (String) a[0];
                if (path.endsWith(".part")) {
                    throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "already replaced");
                }
                yield null;
            }
            default -> null;
        });

        AtomicReplacer replacer = new AtomicReplacer(checker, classifier, new SecureRandom(), FIXED_CLOCK,
            List.of(windowsStub(capturedBackup, bak -> new MetadataPreservingReplacer.Replaced(ReplaceMethod.WINDOWS_REPLACE_FILE))));

        UploadResult result = replacer.replace(
            new ReplaceJob(client, WIN_LOC, TEMP_NAME, origPresent, OverwriteMode.REPLACE, PAYLOAD.length, DIGEST, TARGET, TransferLimits.defaults()));

        assertThat(result).isInstanceOfSatisfying(UploadResult.RolledBack.class, rb ->
            assertThat(rb.code()).isEqualTo(TransferErrorCode.FILE_CHANGED));
        assertThat(renamedPairs).containsExactly("/C:/work/" + capturedBackup.get() + " -> /C:/work/file.txt");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0886")
    @Test
    @DisplayName("AtomicReplacer handles Refused (cleaning up temp file) and Unconfirmed outcomes from MetadataPreservingReplacer")
    void handlesRefusedAndUnconfirmedFromMetadataReplacer() {
        LeafState origState = LeafState.of(regularAttrs(4, 1000));
        PathInspection origPresent = new PathInspection.Present(origState);
        List<String> removed = new ArrayList<>();

        SftpClient client = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> ((String) a[0]).endsWith("file.txt") ? regularAttrs(4, 1000) : dirAttrs();
            case "remove" -> {
                removed.add((String) a[0]);
                yield null;
            }
            default -> null;
        });

        AtomicReplacer refusingReplacer = new AtomicReplacer(checker, classifier, new SecureRandom(), FIXED_CLOCK,
            List.of(windowsStub(new AtomicReference<>(),
                bak -> new MetadataPreservingReplacer.Refused(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.None()))));
        UploadResult refused = refusingReplacer.replace(
            new ReplaceJob(client, WIN_LOC, TEMP_NAME, origPresent, OverwriteMode.REPLACE, PAYLOAD.length, DIGEST, TARGET, TransferLimits.defaults()));
        assertThat(refused).isEqualTo(new UploadResult.Refused(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.None(), CleanupState.COMPLETE));
        assertThat(removed).containsExactly("/C:/work/" + TEMP_NAME);

        removed.clear();
        AtomicReference<String> unconfirmedBackup = new AtomicReference<>();
        AtomicReplacer unconfirmedReplacer = new AtomicReplacer(checker, classifier, new SecureRandom(), FIXED_CLOCK,
            List.of(windowsStub(unconfirmedBackup,
                bak -> new MetadataPreservingReplacer.Unconfirmed(new UnconfirmedCause.RestoreUnconfirmed(bak)))));
        UploadResult unconfirmed = unconfirmedReplacer.replace(
            new ReplaceJob(client, WIN_LOC, TEMP_NAME, origPresent, OverwriteMode.REPLACE, PAYLOAD.length, DIGEST, TARGET, TransferLimits.defaults()));
        assertThat(unconfirmed).isEqualTo(
            new UploadResult.Unconfirmed(new UnconfirmedCause.RestoreUnconfirmed(unconfirmedBackup.get()), CleanupState.INCOMPLETE));
        assertThat(removed).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0887")
    @Test
    @DisplayName("AtomicReplacer falls back to SFTP rename for POSIX paths, new files, and jobs without target or limits")
    void fallsBackWhenMetadataReplacerDoesNotApplyOrTargetLimitsAbsent() {
        LeafState origState = LeafState.of(regularAttrs(4, 1000));
        PathInspection origPresent = new PathInspection.Present(origState);
        AtomicInteger metadataCalls = new AtomicInteger();

        AtomicReplacer replacer = new AtomicReplacer(checker, classifier, new SecureRandom(), FIXED_CLOCK, List.of(countingWindowsOnlyReplacer(metadataCalls)));

        AtomicInteger lstatCalls = new AtomicInteger();
        SftpClient backupSwapClient = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("file.txt")) {
                    yield lstatCalls.incrementAndGet() % 2 == 1 ? regularAttrs(4, 1000) : regularAttrs(PAYLOAD.length, 2000);
                }
                yield dirAttrs();
            }
            case "getServerExtensions" -> new TreeMap<String, byte[]>();
            case "open" -> dummyHandle((String) a[0]);
            case "stat" -> regularAttrs(PAYLOAD.length, 2000);
            default -> null;
        });

        // 1. POSIX path does not match Windows metadata replacer -> BACKUP_SWAP
        UploadResult posixResult = replacer.replace(
            new ReplaceJob(backupSwapClient, POSIX_LOC, TEMP_NAME, origPresent, OverwriteMode.REPLACE, PAYLOAD.length, DIGEST, TARGET, TransferLimits.defaults()));
        assertThat(posixResult).isEqualTo(new UploadResult.Published(DIGEST, NOW, ReplaceMethod.BACKUP_SWAP));

        // 2. Windows path without target/limits (7-arg job) -> BACKUP_SWAP
        UploadResult noTargetResult = replacer.replace(
            new ReplaceJob(backupSwapClient, WIN_LOC, TEMP_NAME, origPresent, OverwriteMode.REPLACE, PAYLOAD.length, DIGEST));
        assertThat(noTargetResult).isEqualTo(new UploadResult.Published(DIGEST, NOW, ReplaceMethod.BACKUP_SWAP));

        // 3. Windows path with target present but limits null -> BACKUP_SWAP
        UploadResult noLimitsResult = replacer.replace(
            new ReplaceJob(backupSwapClient, WIN_LOC, TEMP_NAME, origPresent, OverwriteMode.REPLACE, PAYLOAD.length, DIGEST, TARGET, null));
        assertThat(noLimitsResult).isEqualTo(new UploadResult.Published(DIGEST, NOW, ReplaceMethod.BACKUP_SWAP));

        assertThat(metadataCalls.get()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0888")
    @Test
    @DisplayName("SftpUploader forwards target and limits in ReplaceJob so Windows overwrites invoke MetadataPreservingReplacer")
    void sftpUploaderForwardsTargetAndLimitsToMetadataReplacer() {
        AtomicReference<RemoteTarget> seenTarget = new AtomicReference<>();
        AtomicReference<RemotePath> seenPath = new AtomicReference<>();
        AtomicReference<String> seenTemp = new AtomicReference<>();
        AtomicReference<String> seenBackup = new AtomicReference<>();
        AtomicReference<TransferLimits> seenLimits = new AtomicReference<>();

        MetadataPreservingReplacer spyReplacer = new MetadataPreservingReplacer() {
            @Override
            public boolean applies(RemotePath path) {
                return path instanceof WindowsRemotePath;
            }

            @Override
            public Outcome replace(RemoteTarget target, RemotePath targetPath, String tempName, String backupName, TransferLimits limits) {
                seenTarget.set(target);
                seenPath.set(targetPath);
                seenTemp.set(tempName);
                seenBackup.set(backupName);
                seenLimits.set(limits);
                return new Replaced(ReplaceMethod.WINDOWS_REPLACE_FILE);
            }
        };

        AtomicReplacer replacer = new AtomicReplacer(checker, classifier, new SecureRandom(), FIXED_CLOCK, List.of(spyReplacer));
        SftpUploader uploader = new SftpUploader(checker, replacer, classifier, new SftpChannels(), new SpaceProbe());
        AtomicInteger lstatCalls = new AtomicInteger();

        SftpClient client = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("file.txt")) {
                    // Calls 1 & 2: initial inspect + pre-replace inspect (original size 4); Call 3: confirm read-back (new size)
                    yield lstatCalls.incrementAndGet() <= 2 ? regularAttrs(4, 1000) : regularAttrs(PAYLOAD.length, 2000);
                }
                yield dirAttrs();
            }
            case "open" -> dummyHandle((String) a[0]);
            case "read" -> {
                long offset = (Long) a[1];
                if (offset == 0) {
                    byte[] buf = (byte[]) a[2];
                    System.arraycopy(PAYLOAD, 0, buf, 0, PAYLOAD.length);
                    yield PAYLOAD.length;
                }
                yield -1;
            }
            case "stat" -> regularAttrs(PAYLOAD.length, 2000);
            case "getServerExtensions" -> new TreeMap<String, byte[]>(Map.of());
            default -> null;
        });

        TransferLimits limits = TransferLimits.defaults();
        UploadRequest request = new UploadRequest(TARGET, WIN_LOC.path(), PAYLOAD.length, DIGEST, OverwriteMode.REPLACE,
            new FileAccess.Direct(), new PathPolicyBinding.NoRootPolicy(), limits);
        PayloadSource source = () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream(PAYLOAD)), PAYLOAD.length);

        try (TransferWatch watch = new TransferWatch(noopScheduler(), FIXED_CLOCK, Duration.ofSeconds(10), new CancelSource())) {
            UploadResult result = uploader.upload(client, stubLease(), watch, request, source);
            assertThat(result).isEqualTo(new UploadResult.Published(DIGEST, NOW, ReplaceMethod.WINDOWS_REPLACE_FILE));
        }

        assertThat(seenTarget.get()).isEqualTo(TARGET);
        assertThat(seenPath.get()).isEqualTo(WIN_LOC.path());
        assertThat(seenTemp.get()).startsWith(".opermand-").endsWith(".part");
        assertThat(seenBackup.get()).startsWith(".opermand-bak-");
        assertThat(seenLimits.get()).isEqualTo(limits);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0889")
    @Test
    @DisplayName("MetadataPreservingReplacer outcome records and ReplaceJob validate their invariants")
    void validatesOutcomeRecordsAndReplaceJobInvariants() throws IOException {
        assertThatThrownBy(() -> new MetadataPreservingReplacer.Replaced(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new MetadataPreservingReplacer.Refused(null, new FileDiagnostic.None())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new MetadataPreservingReplacer.Refused(TransferErrorCode.UNSAFE_PATH, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new MetadataPreservingReplacer.Unconfirmed(null)).isInstanceOf(NullPointerException.class);

        try (SftpClient client = sftpProxy((p, m, a) -> null)) {
            assertThatThrownBy(() -> new ReplaceJob(client, WIN_LOC, TEMP_NAME, new PathInspection.Lost(new IOException("eof")),
                OverwriteMode.REPLACE, 1, DIGEST)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ReplaceJob(client, WIN_LOC, TEMP_NAME, new PathInspection.Absent(),
                OverwriteMode.REPLACE, -1, DIGEST)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static MetadataPreservingReplacer countingWindowsOnlyReplacer(AtomicInteger metadataCalls) {
        return new MetadataPreservingReplacer() {
            @Override
            public boolean applies(RemotePath path) {
                return path instanceof WindowsRemotePath;
            }

            @Override
            public Outcome replace(RemoteTarget target, RemotePath targetPath, String tempName, String backupName, TransferLimits limits) {
                metadataCalls.incrementAndGet();
                return new Replaced(ReplaceMethod.WINDOWS_REPLACE_FILE);
            }
        };
    }
}
