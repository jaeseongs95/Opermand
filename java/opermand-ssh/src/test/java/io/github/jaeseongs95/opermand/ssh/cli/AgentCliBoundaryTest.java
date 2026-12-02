package io.github.jaeseongs95.opermand.ssh.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.app.cli.RemoteStatus;
import io.github.jaeseongs95.opermand.app.output.StreamFrame;
import io.github.jaeseongs95.opermand.app.output.StreamKind;
import io.github.jaeseongs95.opermand.app.remote.AgentCliInstallRequest;
import io.github.jaeseongs95.opermand.app.remote.AgentCliInstallResult;
import io.github.jaeseongs95.opermand.app.remote.AgentCliPlan;
import io.github.jaeseongs95.opermand.app.remote.AgentCliRefusal;
import io.github.jaeseongs95.opermand.app.remote.AgentCliStatusRequest;
import io.github.jaeseongs95.opermand.app.remote.AgentCliStatusResult;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.CancelToken;
import io.github.jaeseongs95.opermand.app.remote.DownloadRequest;
import io.github.jaeseongs95.opermand.app.remote.DownloadResult;
import io.github.jaeseongs95.opermand.app.remote.ElevationRequest;
import io.github.jaeseongs95.opermand.app.remote.ElevationResult;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.remote.ExecutionReport;
import io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline;
import io.github.jaeseongs95.opermand.app.remote.FileDiagnostic;
import io.github.jaeseongs95.opermand.app.remote.LoginState;
import io.github.jaeseongs95.opermand.app.remote.PayloadSink;
import io.github.jaeseongs95.opermand.app.remote.PayloadSource;
import io.github.jaeseongs95.opermand.app.remote.PermissionRequest;
import io.github.jaeseongs95.opermand.app.remote.PermissionResult;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecutor;
import io.github.jaeseongs95.opermand.app.remote.RemoteFileTransfer;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.ReplaceMethod;
import io.github.jaeseongs95.opermand.app.remote.RestoreEvidence;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.remote.UnconfirmedCause;
import io.github.jaeseongs95.opermand.app.remote.UploadRequest;
import io.github.jaeseongs95.opermand.app.remote.UploadResult;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliProviderId;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentRelease;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.ssh.platform.AgentCliLayout;
import io.github.jaeseongs95.opermand.ssh.platform.LinuxTargetPlatform;
import io.github.jaeseongs95.opermand.ssh.platform.PlatformFixtures;
import io.github.jaeseongs95.opermand.ssh.platform.PosixCommandLineGrammar;
import io.github.jaeseongs95.opermand.ssh.platform.PythonSourceReceiver;
import io.github.jaeseongs95.opermand.ssh.platform.RemoteScripts;
import io.github.jaeseongs95.opermand.ssh.sftp.SessionAcquisition;
import io.github.jaeseongs95.opermand.ssh.sftp.SessionLease;
import io.github.jaeseongs95.opermand.ssh.sftp.SessionSource;
import io.github.jaeseongs95.opermand.ssh.sftp.SftpChannels;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHPosixRenameExtension;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.apache.sshd.sftp.common.extensions.openssh.PosixRenameExtensionParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class AgentCliBoundaryTest {

    private static final RemoteTarget TARGET = new RemoteTarget(
        new TargetId("cli-host"), TargetRevision.of("a".repeat(64)), new ProfileAlias("writer"), AccessMode.READ_WRITE);
    private static final byte[] TARBALL = "package-bytes-for-cli-tests".getBytes(StandardCharsets.UTF_8);
    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private final PlatformFixtures fixtures = new PlatformFixtures();
    private final RemoteScripts scripts = new RemoteScripts();
    private final LinuxTargetPlatform platform = new LinuxTargetPlatform(
        command -> {
            throw new IllegalStateException("not used");
        },
        new PosixCommandLineGrammar(),
        new PythonSourceReceiver(scripts, new Sha256Digester(), new tools.jackson.databind.json.JsonMapper()));

    private static String sha512Integrity(byte[] bytes) {
        try {
            return "sha512-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-512").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private AgentCliPlan plan() {
        AgentRelease release = fixtures.release(AgentCliProviderId.parse("claude"), sha512Integrity(TARBALL));
        return platform.agentCliPlan(fixtures.intent(release), release);
    }

    private String versionDir(AgentCliPlan plan) {
        return new AgentCliLayout(plan.provider(), plan.release()).versionDirectory();
    }

    private static PayloadSource payloadOf(byte[] bytes) {
        return () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream(bytes)), bytes.length);
    }

    private static ExecutionControl control() {
        return new ExecutionControl(new CancelSource(), () -> { });
    }

    private static ClientSession stubSession(boolean open) {
        return (ClientSession) Proxy.newProxyInstance(
            ClientSession.class.getClassLoader(),
            new Class<?>[] {ClientSession.class},
            (proxy, method, args) -> {
                if ("isOpen".equals(method.getName())) {
                    return open;
                }
                if ("close".equals(method.getName())) {
                    return null;
                }
                return null;
            });
    }

    private static SessionSource leaseSource(boolean sessionOpen, AtomicInteger discards) {
        return (target, cancel) -> new SessionAcquisition.Acquired(new SessionLease() {
            private final ClientSession session = stubSession(sessionOpen);

            @Override
            public ClientSession session() {
                return session;
            }

            @Override
            public void openAccepted() {
            }

            @Override
            public void openRejected() {
            }

            @Override
            public void discard() {
                discards.incrementAndGet();
            }

            @Override
            public void close() {
            }
        });
    }

    private static SftpClient sftpProxy(InvocationHandler handler) {
        return (SftpClient) Proxy.newProxyInstance(SftpClient.class.getClassLoader(), new Class<?>[] {SftpClient.class}, handler);
    }

    private static SftpClient.Attributes dirAttrs() {
        SftpClient.Attributes attrs = new SftpClient.Attributes();
        attrs.setType(SftpConstants.SSH_FILEXFER_TYPE_DIRECTORY);
        attrs.setPermissions(SftpConstants.S_IFDIR | 0755);
        return attrs;
    }

    private static SftpClient.Attributes fileAttrs() {
        SftpClient.Attributes attrs = new SftpClient.Attributes();
        attrs.setType(SftpConstants.SSH_FILEXFER_TYPE_REGULAR);
        attrs.setPermissions(SftpConstants.S_IFREG | 0644);
        return attrs;
    }

    private static SftpClient.Attributes symlinkAttrs() {
        SftpClient.Attributes attrs = new SftpClient.Attributes();
        attrs.setType(SftpConstants.SSH_FILEXFER_TYPE_SYMLINK);
        attrs.setPermissions(SftpConstants.S_IFLNK | 0777);
        return attrs;
    }

    private static RemoteFileTransfer fixedTransfer(UploadResult result) {
        return new RemoteFileTransfer() {
            @Override
            public UploadResult upload(UploadRequest request, PayloadSource source, ExecutionControl control) {
                return result != null ? result : new UploadResult.Published(request.sha256(), NOW, ReplaceMethod.POSIX_RENAME);
            }

            @Override
            public DownloadResult download(DownloadRequest request, PayloadSink sink, ExecutionControl control) {
                throw new UnsupportedOperationException();
            }

            @Override
            public PermissionResult applyPermissions(PermissionRequest request, ExecutionControl control) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ElevationResult checkElevation(ElevationRequest request, ExecutionControl control) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static SftpChannels channelsReturning(SftpClient client) {
        return new SftpChannels() {
            @Override
            public SftpClient open(ClientSession session) {
                return client;
            }
        };
    }

    private static SftpChannels channelsThrowing(IOException error) {
        return new SftpChannels() {
            @Override
            public SftpClient open(ClientSession session) throws IOException {
                throw error;
            }
        };
    }

    private static ExecutionOutcome outcome(
            ExecutionReason reason,
            io.github.jaeseongs95.opermand.domain.operation.RemoteState remoteState,
            ExitStatus exit,
            ExecutionFailure failure) {
        return new ExecutionOutcome(
            reason, remoteState, exit,
            io.github.jaeseongs95.opermand.domain.operation.SignalDelivery.NOT_SENT,
            io.github.jaeseongs95.opermand.domain.operation.CleanupState.COMPLETE,
            io.github.jaeseongs95.opermand.domain.operation.Reconciliation.NOT_REQUIRED,
            io.github.jaeseongs95.opermand.domain.operation.OutputState.NOT_REPORTED,
            io.github.jaeseongs95.opermand.domain.operation.CaptureState.NOT_REPORTED,
            new io.github.jaeseongs95.opermand.domain.operation.TimeoutMs.None(),
            new io.github.jaeseongs95.opermand.domain.operation.StreamCapture.NotCaptured(),
            new io.github.jaeseongs95.opermand.domain.operation.StreamCapture.NotCaptured(),
            failure,
            io.github.jaeseongs95.opermand.domain.operation.ResultFlag.FAILED,
            List.of(),
            new io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence.NoEvidence());
    }

    // ---- CurrentLink boundary tests ----

    @Test
    @DisplayName("CurrentLink reads symlinks, propagates non-missing pointer errors, and switches via symlink with posix-rename fallback")
    void currentLinkSymlinkReadSwitchAndFallbacks() throws IOException {
        AtomicBoolean posixRenameRefused = new AtomicBoolean(true);
        Map<String, String> symlinks = new HashMap<>();
        AtomicBoolean renamed = new AtomicBoolean();
        AtomicBoolean removedOld = new AtomicBoolean();

        OpenSSHPosixRenameExtension ext = (OpenSSHPosixRenameExtension) Proxy.newProxyInstance(
            OpenSSHPosixRenameExtension.class.getClassLoader(),
            new Class<?>[] {OpenSSHPosixRenameExtension.class},
            (p, m, a) -> {
                if ("posixRename".equals(m.getName())) {
                    if (posixRenameRefused.get()) {
                        throw new SftpException(SftpConstants.SSH_FX_OP_UNSUPPORTED, "refused");
                    }
                    symlinks.put((String) a[1], symlinks.remove(a[0]));
                    return null;
                }
                return null;
            });

        SftpClient client = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "readLink" -> {
                String val = symlinks.get(a[0]);
                if (val == null) {
                    throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "no link");
                }
                yield val;
            }
            case "symLink" -> {
                symlinks.put((String) a[0], (String) a[1]);
                yield null;
            }
            case "getServerExtensions" -> new java.util.TreeMap<>(Map.of(PosixRenameExtensionParser.NAME, new byte[0]));
            case "getExtension" -> ext;
            case "remove" -> {
                String path = (String) a[0];
                if (path.endsWith("/current")) {
                    removedOld.set(true);
                    throw new SftpException(SftpConstants.SSH_FX_FAILURE, "is dir");
                }
                throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_PATH, "missing");
            }
            case "rmdir" -> null;
            case "rename" -> {
                renamed.set(true);
                symlinks.put((String) a[1], symlinks.remove(a[0]));
                yield null;
            }
            default -> null;
        });

        CurrentLink link = new CurrentLink(client, "/home/u/.opermand/agent-cli/claude");
        link.switchTo("1.2.3-0123456789abcdef");
        assertThat(removedOld).isTrue();
        assertThat(renamed).isTrue();
        assertThat(link.read()).isEqualTo("1.2.3-0123456789abcdef");

        // Now posixRename succeeds directly
        posixRenameRefused.set(false);
        link.switchTo("2.0.0-fedcba9876543210");
        assertThat(link.read()).isEqualTo("2.0.0-fedcba9876543210");
    }

    @Test
    @DisplayName("CurrentLink propagates non-missing read/remove errors and handles rmdir missing fallback")
    void currentLinkErrorPropagationAndNoPosixExtension() throws IOException {
        // 1. read() non-missing SftpException on pointer file propagates
        SftpClient denyRead = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "readLink" -> throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "no link");
            case "read" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "denied");
            default -> null;
        });
        assertThatThrownBy(() -> new CurrentLink(denyRead, "/root").read()).isInstanceOf(SftpException.class);

        // 2. removeIfThere: remove throws FAILURE, rmdir throws PERMISSION_DENIED -> rethrows original exception
        SftpClient denyRmdir = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "remove" -> throw new SftpException(SftpConstants.SSH_FX_FAILURE, "remove failed");
            case "rmdir" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "rmdir denied");
            default -> null;
        });
        assertThatThrownBy(() -> new CurrentLink(denyRmdir, "/root").clear())
            .isInstanceOf(SftpException.class)
            .extracting(e -> ((SftpException) e).getStatus())
            .isEqualTo(SftpConstants.SSH_FX_FAILURE);

        // 3. No posix-rename extension + rmdir throws NO_SUCH_FILE (ignored)
        AtomicBoolean fileWritten = new AtomicBoolean();
        SftpClient noExt = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "remove" -> throw new SftpException(SftpConstants.SSH_FX_FAILURE, "err");
            case "rmdir" -> throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "gone");
            case "symLink" -> throw new SftpException(SftpConstants.SSH_FX_OP_UNSUPPORTED, "no symlink");
            case "write" -> new ByteArrayOutputStream() {
                @Override
                public void close() throws IOException {
                    fileWritten.set(true);
                    super.close();
                }
            };
            case "getServerExtensions" -> new java.util.TreeMap<String, byte[]>();
            case "rename" -> null;
            default -> null;
        });
        new CurrentLink(noExt, "/root").switchTo("1.0.0-0123456789abcdef");
        assertThat(fileWritten).isTrue();
    }

    // ---- AgentCliInstaller boundary tests ----

    @Test
    @DisplayName("install reports LOCAL_IO_FAILED when tarball payload cannot be opened")
    void installReportsLocalIoFailedWhenPayloadOpenThrows() {
        AgentCliInstaller installer = new AgentCliInstaller(
            (req, sink, ctrl) -> {
                throw new AssertionError();
            },
            fixedTransfer(null),
            (t, c) -> {
                throw new AssertionError();
            },
            channelsThrowing(new IOException("unused")),
            JsonMapper.builder().build(),
            FIXED_CLOCK);

        PayloadSource failing = () -> new PayloadRead(new java.nio.channels.ReadableByteChannel() {
            @Override public int read(java.nio.ByteBuffer dst) throws IOException { throw new IOException("disk error"); }
            @Override public boolean isOpen() { return true; }
            @Override public void close() {}
        }, 10);
        AgentCliInstallRequest req = new AgentCliInstallRequest(TARGET, plan(), failing, TransferLimits.defaults());
        assertThat(installer.install(req, control()))
            .isEqualTo(new AgentCliInstallResult.NotDispatched(TransferFailureCause.LOCAL_IO_FAILED));
    }

    @Test
    @DisplayName("install and status map channel-open and transport failures according to session liveness")
    void channelOpenAndTransportFailuresMapCleanly() {
        AtomicInteger discards = new AtomicInteger();
        SftpChannels failingOpen = channelsThrowing(new IOException("open failed"));
        AgentCliInstaller aliveInstaller = new AgentCliInstaller(
            (r, s, c) -> {
                throw new AssertionError();
            },
            fixedTransfer(null),
            leaseSource(true, discards),
            failingOpen,
            JsonMapper.builder().build(),
            FIXED_CLOCK);

        AgentCliInstallRequest installReq = new AgentCliInstallRequest(TARGET, plan(), payloadOf(TARBALL), TransferLimits.defaults());
        AgentCliStatusRequest statusReq = new AgentCliStatusRequest(TARGET, AgentCliProviderId.parse("claude"), ".claude/.credentials.json", ExecutionLimits.defaults());

        assertThat(aliveInstaller.install(installReq, control()))
            .isEqualTo(new AgentCliInstallResult.NotDispatched(TransferFailureCause.CHANNEL_OPEN_FAILED));
        assertThat(aliveInstaller.status(statusReq, control()))
            .isEqualTo(new AgentCliStatusResult.Failed(TransferFailureCause.CHANNEL_OPEN_FAILED));
        assertThat(discards.get()).isZero();

        // Now session is closed -> lease must be discarded and TRANSPORT_LOST returned
        AgentCliInstaller deadInstaller = new AgentCliInstaller(
            (r, s, c) -> {
                throw new AssertionError();
            },
            fixedTransfer(null),
            leaseSource(false, discards),
            failingOpen,
            JsonMapper.builder().build(),
            FIXED_CLOCK);
        assertThat(deadInstaller.install(installReq, control()))
            .isEqualTo(new AgentCliInstallResult.NotDispatched(TransferFailureCause.TRANSPORT_LOST));
        assertThat(deadInstaller.status(statusReq, control()))
            .isEqualTo(new AgentCliStatusResult.Failed(TransferFailureCause.TRANSPORT_LOST));
        assertThat(discards.get()).isEqualTo(2);

        // canonicalPath throws IOException inside run() and observe(), and closeQuietly throws IOException
        SftpClient brokenClient = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> throw new IOException("eof");
            case "close" -> throw new IOException("already closed");
            default -> null;
        });
        AgentCliInstaller brokenInstaller = new AgentCliInstaller(
            (r, s, c) -> {
                throw new AssertionError();
            },
            fixedTransfer(null),
            leaseSource(true, discards),
            channelsReturning(brokenClient),
            JsonMapper.builder().build(),
            FIXED_CLOCK);
        assertThat(brokenInstaller.install(installReq, control()))
            .isEqualTo(new AgentCliInstallResult.NotDispatched(TransferFailureCause.TRANSPORT_LOST));
        assertThat(brokenInstaller.status(statusReq, control()))
            .isEqualTo(new AgentCliStatusResult.Failed(TransferFailureCause.TRANSPORT_LOST));
        assertThat(discards.get()).isEqualTo(4);
    }

    @Test
    @DisplayName("status handles trailing slash home, unrecognised current pointer, NO_SUCH_PATH and permission-denied credential stat")
    void statusEdgeCases() {
        AtomicInteger discards = new AtomicInteger();
        AgentCliStatusRequest statusReq = new AgentCliStatusRequest(TARGET, AgentCliProviderId.parse("claude"), ".claude/.credentials.json", ExecutionLimits.defaults());

        // 1. Trailing slash home + non-matching version directory name
        SftpClient unrecognized = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> "/home/u/";
            case "readLink" -> "versions/not-a-semver-dir";
            default -> null;
        });
        AgentCliInstaller inst1 = new AgentCliInstaller((r, s, c) -> { throw new AssertionError(); }, fixedTransfer(null),
            leaseSource(true, discards), channelsReturning(unrecognized), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(inst1.status(statusReq, control())).isInstanceOfSatisfying(AgentCliStatusResult.Observed.class, obs -> {
            assertThat(obs.remote()).isInstanceOf(RemoteStatus.NotFound.class);
            assertThat(obs.login()).isEqualTo(LoginState.NOT_INSTALLED);
        });

        // 2. Valid version + credential stat throws SSH_FX_NO_SUCH_PATH -> SIGNED_OUT
        SftpClient noSuchPath = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> "/home/u";
            case "readLink" -> "versions/1.2.3-0123456789abcdef";
            case "stat" -> throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_PATH, "no path");
            default -> null;
        });
        AgentCliInstaller inst2 = new AgentCliInstaller((r, s, c) -> { throw new AssertionError(); }, fixedTransfer(null),
            leaseSource(true, discards), channelsReturning(noSuchPath), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(inst2.status(statusReq, control())).isInstanceOfSatisfying(AgentCliStatusResult.Observed.class, obs ->
            assertThat(obs.login()).isEqualTo(LoginState.SIGNED_OUT));

        // 3. Valid version + credential stat throws SSH_FX_PERMISSION_DENIED -> Failed(TRANSPORT_LOST)
        SftpClient denied = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> "/home/u";
            case "readLink" -> "versions/1.2.3-0123456789abcdef";
            case "stat" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "denied");
            default -> null;
        });
        AgentCliInstaller inst3 = new AgentCliInstaller((r, s, c) -> { throw new AssertionError(); }, fixedTransfer(null),
            leaseSource(true, discards), channelsReturning(denied), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(inst3.status(statusReq, control()))
            .isEqualTo(new AgentCliStatusResult.Failed(TransferFailureCause.TRANSPORT_LOST));
    }

    @Test
    @DisplayName("install handles directory creation failures, Windows drive path, upload results, and unpack failure causes")
    void installDirectoryUploadAndUnpackFailureBranches() {
        AgentCliPlan plan = plan();
        AgentCliInstallRequest installReq = new AgentCliInstallRequest(TARGET, plan, payloadOf(TARBALL), TransferLimits.defaults());
        AtomicInteger discards = new AtomicInteger();

        // 1. ensureDirectory finds regular file instead of directory -> failedBeforeUpload -> TRANSPORT_LOST (non-SftpException IOException)
        SftpClient nonDirParent = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> "/home/u";
            case "readLink", "read" -> throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            case "lstat" -> fileAttrs();
            default -> null;
        });
        AgentCliInstaller instNonDir = new AgentCliInstaller((r, s, c) -> { throw new AssertionError(); }, fixedTransfer(null),
            leaseSource(true, discards), channelsReturning(nonDirParent), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instNonDir.install(installReq, control()))
            .isEqualTo(new AgentCliInstallResult.NotDispatched(TransferFailureCause.TRANSPORT_LOST));

        // 2. mkdir throws SftpException -> failedBeforeUpload -> Refused
        SftpClient mkdirDenied = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> "/home/u/";
            case "readLink", "read", "lstat" -> throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            case "mkdir" -> throw new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "denied");
            default -> null;
        });
        AgentCliInstaller instMkdirDenied = new AgentCliInstaller((r, s, c) -> { throw new AssertionError(); }, fixedTransfer(null),
            leaseSource(true, discards), channelsReturning(mkdirDenied), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instMkdirDenied.install(installReq, control()))
            .isEqualTo(new AgentCliInstallResult.Refused(AgentCliRefusal.INSTALL_COMMAND_FAILED));

        // 3. Windows drive home (/C:/Users/u) + upload returns RolledBack -> Refused, and NotDispatched -> NotDispatched
        SftpClient winHome = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> "/C:/Users/u";
            case "readLink", "read" -> throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith(".partial")) {
                    throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_PATH, "none");
                }
                yield dirAttrs();
            }
            default -> null;
        });
        AgentCliInstaller instRolledBackUpload = new AgentCliInstaller((r, s, c) -> { throw new AssertionError(); },
            fixedTransfer(new UploadResult.RolledBack(TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None(), new RestoreEvidence(NOW))),
            leaseSource(true, discards), channelsReturning(winHome), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instRolledBackUpload.install(installReq, control()))
            .isEqualTo(new AgentCliInstallResult.Refused(AgentCliRefusal.INSTALL_COMMAND_FAILED));

        AgentCliInstaller instNotDispatchedUpload = new AgentCliInstaller((r, s, c) -> { throw new AssertionError(); },
            fixedTransfer(new UploadResult.NotDispatched(TransferFailureCause.CONNECT_FAILED)),
            leaseSource(true, discards), channelsReturning(winHome), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instNotDispatchedUpload.install(installReq, control()))
            .isEqualTo(new AgentCliInstallResult.NotDispatched(TransferFailureCause.CONNECT_FAILED));

        // 3b. removeTree lstat throws plain IOException -> abort returns CleanupUnconfirmed
        AtomicInteger partialLstats = new AtomicInteger();
        SftpClient ioLstatPartial = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> "/ab";
            case "readLink", "read" -> throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith(".partial") && partialLstats.incrementAndGet() >= 2) {
                    throw new IOException("eof during cleanup lstat");
                }
                yield dirAttrs();
            }
            default -> null;
        });
        AgentCliInstaller instCleanupIo = new AgentCliInstaller((r, s, c) -> { throw new AssertionError(); },
            fixedTransfer(new UploadResult.NotDispatched(TransferFailureCause.DEADLINE)),
            leaseSource(true, discards), channelsReturning(ioLstatPartial), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instCleanupIo.install(installReq, control()))
            .isInstanceOfSatisfying(AgentCliInstallResult.Unconfirmed.class, u ->
                assertThat(u.cause()).isInstanceOf(UnconfirmedCause.CleanupUnconfirmed.class));

        // 4. Unpack emits stdout + > 64KB stderr (exercises Collected truncation & errorTail) and exits non-zero
        RemoteExecutor noisyUnpack = (req, sink, ctrl) -> {
            sink.accept(new StreamFrame(StreamKind.STDOUT, "ignored".getBytes(StandardCharsets.UTF_8)));
            byte[] chunk = "E".repeat(40000).getBytes(StandardCharsets.UTF_8);
            sink.accept(new StreamFrame(StreamKind.STDERR, chunk));
            sink.accept(new StreamFrame(StreamKind.STDERR, chunk));
            sink.accept(new StreamFrame(StreamKind.STDERR, chunk));
            return new ExecutionReport(ExecutionOutcome.exited(2, List.of()), ExecutionTimeline.empty());
        };
        AgentCliInstaller instNoisy = new AgentCliInstaller(noisyUnpack, fixedTransfer(null),
            leaseSource(true, discards), channelsReturning(winHome), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instNoisy.install(installReq, control()))
            .isEqualTo(new AgentCliInstallResult.Refused(AgentCliRefusal.INSTALL_COMMAND_FAILED));

        // 5. Unpack non-exit outcomes map every ExecutionReason & SSH_CONNECT_FAILED
        ExecutionFailure connectFailure = new ExecutionFailure.Classified(ExecutionStage.SSH_CONNECT, ExecutionErrorCode.SSH_CONNECT_FAILED, RemoteOutcome.NOT_STARTED);
        ExecutionFailure ioFailure = new ExecutionFailure.Classified(ExecutionStage.SSH_EXECUTION, ExecutionErrorCode.SSH_EXECUTION_FAILED, RemoteOutcome.UNKNOWN);
        List<Map.Entry<ExecutionOutcome, TransferFailureCause>> outcomes = List.of(
            Map.entry(outcome(ExecutionReason.EXIT, io.github.jaeseongs95.opermand.domain.operation.RemoteState.NOT_DISPATCHED, new ExitStatus.NoExit(), connectFailure),
                TransferFailureCause.CONNECT_FAILED),
            Map.entry(ExecutionOutcome.notDispatched(ExecutionReason.CHANNEL_OPEN_FAILED, List.of()),
                TransferFailureCause.CHANNEL_OPEN_FAILED),
            Map.entry(ExecutionOutcome.notDispatched(ExecutionReason.DEADLINE, List.of()),
                TransferFailureCause.DEADLINE),
            Map.entry(ExecutionOutcome.notDispatched(ExecutionReason.CANCEL, List.of()),
                TransferFailureCause.CANCELLED),
            Map.entry(outcome(ExecutionReason.INPUT_FAILED, io.github.jaeseongs95.opermand.domain.operation.RemoteState.UNKNOWN, new ExitStatus.NoExit(), ioFailure),
                TransferFailureCause.LOCAL_IO_FAILED),
            Map.entry(outcome(ExecutionReason.EXIT, io.github.jaeseongs95.opermand.domain.operation.RemoteState.EXITED, new ExitStatus.Signaled("TERM"), new ExecutionFailure.Unclassified()),
                TransferFailureCause.TRANSPORT_LOST)
        );
        for (var entry : outcomes) {
            RemoteExecutor exec = (req, sink, ctrl) -> new ExecutionReport(entry.getKey(), ExecutionTimeline.empty());
            AgentCliInstaller inst = new AgentCliInstaller(exec, fixedTransfer(null),
                leaseSource(true, discards), channelsReturning(winHome), JsonMapper.builder().build(), FIXED_CLOCK);
            AgentCliInstallResult res = inst.install(installReq, control());
            if (entry.getKey().remoteState() == io.github.jaeseongs95.opermand.domain.operation.RemoteState.NOT_DISPATCHED) {
                assertThat(res).isEqualTo(new AgentCliInstallResult.NotDispatched(entry.getValue()));
            } else {
                assertThat(res).isInstanceOf(AgentCliInstallResult.Unconfirmed.class);
            }
        }
    }

    @Test
    @DisplayName("install handles cancel before rename, removeTree failures, rename failures, and switch/rollback failure states")
    void installPostUnpackRenameSwitchAndRollbackBranches() {
        AgentCliPlan plan = plan();
        String verDir = versionDir(plan);
        String pkgJson = "{\"version\":\"" + plan.release().version() + "\"}";
        AgentCliInstallRequest installReq = new AgentCliInstallRequest(TARGET, plan, payloadOf(TARBALL), TransferLimits.defaults());
        RemoteExecutor okUnpack = (r, s, c) -> new ExecutionReport(ExecutionOutcome.exited(0, List.of()), ExecutionTimeline.empty());
        AtomicInteger discards = new AtomicInteger();

        // 1. Cancel triggered during packageVersion read -> stopBefore after packageVersion returns NotDispatched(CANCELLED)
        CancelSource cancelMid = new CancelSource();
        SftpClient cancelClient = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> "/home/u";
            case "readLink" -> throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            case "read" -> {
                String path = (String) a[0];
                if (path.endsWith("package.json")) {
                    cancelMid.cancel();
                    yield new ByteArrayInputStream(pkgJson.getBytes(StandardCharsets.UTF_8));
                }
                throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            }
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith(".partial")) {
                    throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
                }
                yield dirAttrs();
            }
            default -> null;
        });
        AgentCliInstaller instCancel = new AgentCliInstaller(okUnpack, fixedTransfer(null),
            leaseSource(true, discards), channelsReturning(cancelClient), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instCancel.install(installReq, new ExecutionControl(cancelMid, () -> { })))
            .isEqualTo(new AgentCliInstallResult.NotDispatched(TransferFailureCause.CANCELLED));

        // 2. removeTree(finalDirectory) fails (lstat returns symlink whose remove throws IOException), and abort removeTree(partial) fails (lstat throws IOException) -> CleanupUnconfirmed
        SftpClient removeFailClient = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> "/home/u";
            case "readLink" -> throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            case "read" -> {
                String path = (String) a[0];
                if (path.endsWith("package.json")) {
                    yield new ByteArrayInputStream(pkgJson.getBytes(StandardCharsets.UTF_8));
                }
                throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            }
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("/" + verDir)) {
                    yield symlinkAttrs();
                }
                if (path.endsWith(".partial")) {
                    yield dirAttrs();
                }
                yield dirAttrs();
            }
            case "readDir" -> throw new IOException("readdir failed");
            case "remove" -> {
                String path = (String) a[0];
                if (path.endsWith("/" + verDir)) {
                    throw new IOException("cannot remove symlink");
                }
                yield null;
            }
            default -> null;
        });
        AgentCliInstaller instRemoveFail = new AgentCliInstaller(okUnpack, fixedTransfer(null),
            leaseSource(true, discards), channelsReturning(removeFailClient), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instRemoveFail.install(installReq, control()))
            .isInstanceOfSatisfying(AgentCliInstallResult.Unconfirmed.class, u ->
                assertThat(u.cause()).isInstanceOf(UnconfirmedCause.CleanupUnconfirmed.class));

        // 3. rename throws SftpException -> failedBeforeSwitch -> Refused (with partial lstat throwing PERMISSION_DENIED vs NO_SUCH_FILE)
        SftpClient renameSftpFail = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> "/home/u";
            case "readLink" -> throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            case "read" -> {
                String path = (String) a[0];
                if (path.endsWith("package.json")) {
                    yield new ByteArrayInputStream(pkgJson.getBytes(StandardCharsets.UTF_8));
                }
                throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            }
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("/" + verDir) || path.endsWith(".partial")) {
                    throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
                }
                yield dirAttrs();
            }
            case "rename" -> throw new SftpException(SftpConstants.SSH_FX_FAILURE, "rename refused");
            default -> null;
        });
        AgentCliInstaller instRenameSftpFail = new AgentCliInstaller(okUnpack, fixedTransfer(null),
            leaseSource(true, discards), channelsReturning(renameSftpFail), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instRenameSftpFail.install(installReq, control()))
            .isEqualTo(new AgentCliInstallResult.Refused(AgentCliRefusal.INSTALL_COMMAND_FAILED));

        // 4. rename throws IOException (connection broken) -> failedBeforeSwitch -> Unconfirmed(TransportLost)
        SftpClient renameIoFail = sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> "/home/u";
            case "readLink" -> throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            case "read" -> {
                String path = (String) a[0];
                if (path.endsWith("package.json")) {
                    yield new ByteArrayInputStream(pkgJson.getBytes(StandardCharsets.UTF_8));
                }
                throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            }
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("/" + verDir)) {
                    throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
                }
                yield dirAttrs();
            }
            case "rename" -> throw new IOException("broken pipe");
            default -> null;
        });
        AgentCliInstaller instRenameIoFail = new AgentCliInstaller(okUnpack, fixedTransfer(null),
            leaseSource(true, discards), channelsReturning(renameIoFail), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instRenameIoFail.install(installReq, control()))
            .isInstanceOfSatisfying(AgentCliInstallResult.Unconfirmed.class, u ->
                assertThat(u.cause()).isInstanceOf(UnconfirmedCause.TransportLost.class));
    }

    @Test
    @DisplayName("switchAndConfirm and rollBack cover switch failure with unchanged link, readback failures, and unconfirmed rollback")
    void switchAndRollbackFailureMatrix() {
        AgentCliPlan plan = plan();
        String verDir = versionDir(plan);
        String pkgJson = "{\"version\":\"" + plan.release().version() + "\"}";
        AgentCliInstallRequest installReq = new AgentCliInstallRequest(TARGET, plan, payloadOf(TARBALL), TransferLimits.defaults());
        RemoteExecutor okUnpack = (r, s, c) -> new ExecutionReport(ExecutionOutcome.exited(0, List.of()), ExecutionTimeline.empty());
        AtomicInteger discards = new AtomicInteger();

        // Case A: switchTo throws IOException, read() still sees previous -> Refused
        SftpClient switchThrowsUnchanged = baseSwitchClient(verDir, pkgJson, "0.9.0-0123456789abcdef",
            /* failSwitch */ true, /* failPostSwitchRead */ false, /* seenAfterSwitch */ "0.9.0-0123456789abcdef",
            /* postSwitchPkgBehavior */ "ok", /* failRollback */ false, /* failRollbackRead */ false, /* seenAfterRollback */ "0.9.0-0123456789abcdef");
        AgentCliInstaller instA = new AgentCliInstaller(okUnpack, fixedTransfer(null), leaseSource(true, discards),
            channelsReturning(switchThrowsUnchanged), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instA.install(installReq, control()))
            .isEqualTo(new AgentCliInstallResult.Refused(AgentCliRefusal.INSTALL_COMMAND_FAILED));

        // Case B: post-switch read throws IOException -> Unconfirmed(TransportLost)
        SftpClient postReadFails = baseSwitchClient(verDir, pkgJson, "0.9.0-0123456789abcdef",
            false, true, verDir, "ok", false, false, "0.9.0-0123456789abcdef");
        AgentCliInstaller instB = new AgentCliInstaller(okUnpack, fixedTransfer(null), leaseSource(true, discards),
            channelsReturning(postReadFails), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instB.install(installReq, control()))
            .isInstanceOfSatisfying(AgentCliInstallResult.Unconfirmed.class, u ->
                assertThat(u.cause()).isInstanceOf(UnconfirmedCause.TransportLost.class));

        // Case C: post-switch packageVersion throws IOException (connection broken) -> Unconfirmed(TransportLost)
        SftpClient pkgReadBroken = baseSwitchClient(verDir, pkgJson, "0.9.0-0123456789abcdef",
            false, false, verDir, "io", false, false, "0.9.0-0123456789abcdef");
        AgentCliInstaller instC = new AgentCliInstaller(okUnpack, fixedTransfer(null), leaseSource(true, discards),
            channelsReturning(pkgReadBroken), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instC.install(installReq, control()))
            .isInstanceOfSatisfying(AgentCliInstallResult.Unconfirmed.class, u ->
                assertThat(u.cause()).isInstanceOf(UnconfirmedCause.TransportLost.class));

        // Case D: post-switch packageVersion throws SftpException (session alive), rollback switch fails, rollback read sees wrong version -> RestoreUnconfirmed
        SftpClient rollbackUnconfirmed = baseSwitchClient(verDir, pkgJson, "0.9.0-0123456789abcdef",
            false, false, verDir, "sftp", true, false, verDir);
        AgentCliInstaller instD = new AgentCliInstaller(okUnpack, fixedTransfer(null), leaseSource(true, discards),
            channelsReturning(rollbackUnconfirmed), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instD.install(installReq, control()))
            .isInstanceOfSatisfying(AgentCliInstallResult.Unconfirmed.class, u ->
                assertThat(u.cause()).isEqualTo(new UnconfirmedCause.RestoreUnconfirmed("current")));

        // Case E: post-switch packageVersion mismatches, rollback read throws IOException -> TransportLost
        SftpClient rollbackReadFails = baseSwitchClient(verDir, pkgJson, "0.9.0-0123456789abcdef",
            false, false, verDir, "wrong", false, true, "0.9.0-0123456789abcdef");
        AgentCliInstaller instE = new AgentCliInstaller(okUnpack, fixedTransfer(null), leaseSource(true, discards),
            channelsReturning(rollbackReadFails), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instE.install(installReq, control()))
            .isInstanceOfSatisfying(AgentCliInstallResult.Unconfirmed.class, u ->
                assertThat(u.cause()).isInstanceOf(UnconfirmedCause.TransportLost.class));

        // Case F: switch succeeds without error, but read() sees neither previous nor new -> rollBack restores previous
        SftpClient seenUnexpected = baseSwitchClient(verDir, pkgJson, "0.9.0-0123456789abcdef",
            false, false, "other-0000000000000000", "ok", false, false, "0.9.0-0123456789abcdef");
        AgentCliInstaller instF = new AgentCliInstaller(okUnpack, fixedTransfer(null), leaseSource(true, discards),
            channelsReturning(seenUnexpected), JsonMapper.builder().build(), FIXED_CLOCK);
        assertThat(instF.install(installReq, control())).isInstanceOf(AgentCliInstallResult.RolledBack.class);
    }

    private SftpClient baseSwitchClient(
            String verDir,
            String pkgJson,
            String previous,
            boolean failSwitch,
            boolean failPostSwitchRead,
            String seenAfterSwitch,
            String postSwitchPkgBehavior,
            boolean failRollback,
            boolean failRollbackRead,
            String seenAfterRollback) {
        AtomicInteger readLinkCalls = new AtomicInteger();
        AtomicInteger symLinkCalls = new AtomicInteger();
        AtomicInteger pkgReadCalls = new AtomicInteger();
        return sftpProxy((p, m, a) -> switch (m.getName()) {
            case "canonicalPath" -> "/home/u";
            case "readLink" -> {
                int call = readLinkCalls.incrementAndGet();
                if (call == 1) {
                    yield "versions/" + previous;
                }
                if (call == 2) {
                    if (failPostSwitchRead) {
                        throw new IOException("read link lost");
                    }
                    yield "versions/" + seenAfterSwitch;
                }
                if (failRollbackRead) {
                    throw new IOException("rollback read lost");
                }
                yield "versions/" + seenAfterRollback;
            }
            case "read" -> {
                String path = (String) a[0];
                if (path.endsWith("package.json")) {
                    int call = pkgReadCalls.incrementAndGet();
                    if (call == 1) {
                        yield new ByteArrayInputStream(pkgJson.getBytes(StandardCharsets.UTF_8));
                    }
                    yield switch (postSwitchPkgBehavior) {
                        case "io" -> throw new IOException("eof reading pkg");
                        case "sftp" -> throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "vanished");
                        case "wrong" -> new ByteArrayInputStream("{\"version\":\"9.9.9\"}".getBytes(StandardCharsets.UTF_8));
                        default -> new ByteArrayInputStream(pkgJson.getBytes(StandardCharsets.UTF_8));
                    };
                }
                throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
            }
            case "lstat" -> {
                String path = (String) a[0];
                if (path.endsWith("/" + verDir)) {
                    throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
                }
                yield dirAttrs();
            }
            case "symLink" -> {
                int call = symLinkCalls.incrementAndGet();
                if (call == 1 && failSwitch) {
                    throw new IOException("switch broke");
                }
                if (call >= 2 && failRollback) {
                    throw new IOException("rollback broke");
                }
                yield null;
            }
            case "getServerExtensions" -> new java.util.TreeMap<String, byte[]>();
            case "remove" -> {
                String path = (String) a[0];
                if (path.endsWith("current.next") || path.endsWith("current") || path.endsWith("current.txt")) {
                    throw new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "none");
                }
                yield null;
            }
            case "rename" -> null;
            default -> null;
        });
    }
}
