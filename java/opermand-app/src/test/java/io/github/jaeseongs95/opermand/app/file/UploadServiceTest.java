package io.github.jaeseongs95.opermand.app.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactDirection;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactOrigin;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactProvenance;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRetention;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactState;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSubmission;
import io.github.jaeseongs95.opermand.app.artifact.BindingKind;
import io.github.jaeseongs95.opermand.app.artifact.ConsumeState;
import io.github.jaeseongs95.opermand.app.artifact.ContentDigest;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ElevationPlan;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding;
import io.github.jaeseongs95.opermand.app.remote.PermissionSupport;
import io.github.jaeseongs95.opermand.app.remote.RemoteFileTransfer;
import io.github.jaeseongs95.opermand.app.remote.ReplaceMethod;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.remote.UploadResult;
import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.file.FileTargetBinding;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;

class UploadServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final ArtifactId ART_ID = new ArtifactId("e".repeat(48));
    private static final TargetId TARGET_ID = new TargetId("linux-1");
    private static final TargetId OTHER_TARGET = new TargetId("linux-2");
    private static final ResolvedTarget TARGET = resolvedTarget();
    private static final TargetRevision OTHER_REV = new TargetRevision(DIGESTER.digestUtf8("other-rev"));
    private static final PosixRemotePath PATH = new PosixRemotePath("/srv/app.conf");
    private static final PosixRemotePath OTHER_PATH = new PosixRemotePath("/srv/other.conf");
    private static final FileName FILE_NAME = new FileName("app.conf");
    private static final Digest DIGEST = DIGESTER.digestUtf8("payload");
    private static final ExecutionControl CONTROL = new ExecutionControl(new CancelSource(), () -> { });

    private ArtifactRegistry registry;
    private ArtifactPayloadStore payloads;
    private RemoteFileTransfer transfer;
    private UploadService service;

    @BeforeEach
    void setUp() {
        registry = mock(ArtifactRegistry.class);
        payloads = mock(ArtifactPayloadStore.class);
        transfer = mock(RemoteFileTransfer.class);

        TargetPlatform linux = mock(TargetPlatform.class);
        when(linux.os()).thenReturn(TargetOs.LINUX);
        when(linux.elevationPlan()).thenReturn(new ElevationPlan.SudoNonInteractive(
            new io.github.jaeseongs95.opermand.app.remote.FixedRemoteCommand("sudo-probe", "sudo -n true")));
        when(linux.permissionSupport()).thenReturn(new PermissionSupport.Supported());
        when(linux.pathPolicy(any())).thenReturn(new PathPolicyBinding.NoRootPolicy());

        TargetPlatform windows = mock(TargetPlatform.class);
        when(windows.os()).thenReturn(TargetOs.WINDOWS);
        when(windows.elevationPlan()).thenReturn(new ElevationPlan.NotSupported());
        when(windows.permissionSupport()).thenReturn(new PermissionSupport.Supported());
        when(windows.pathPolicy(any())).thenReturn(new PathPolicyBinding.NoRootPolicy());

        service = new UploadService(registry, payloads, transfer,
            new TransferSupport(new TargetPlatformRegistry(List.of(linux, windows))),
            new TransferOutcomes(), TransferLimits.defaults());
        when(transfer.upload(any(), any(), any())).thenReturn(new UploadResult.Published(DIGEST, NOW, ReplaceMethod.POSIX_RENAME));
    }

    @Test
    @DisplayName("upload enforces file-guard approval invariants across unassigned, unbound, bound, size, overwrite, elevation, path, target, and revision")
    void uploadEnforcesFileGuardApprovalMatrix() {
        FileBinding bound = new FileBinding.Bound(new FileTargetBinding(TARGET_ID, TARGET.revision()));
        FileBinding unbound = new FileBinding.Unbound();

        // Unassigned artifact: allowed for Unbound input, refused for Bound input
        ArtifactRecord unassigned = record(ArtifactState.READY, 7L, new ArtifactDestination.Unassigned(), OverwriteMode.REPLACE, Elevation.NONE);
        when(registry.find(ART_ID)).thenReturn(Optional.of(unassigned));
        ExecutionOutcome unassignedOk = service.upload(job(input(PATH, 7L, OverwriteMode.REPLACE, Elevation.NONE, unbound)), CONTROL);
        assertThat(unassignedOk.verdict()).isEqualTo(OperationState.COMPLETED);
        assertFileGuardRefusal(job(input(PATH, 7L, OverwriteMode.REPLACE, Elevation.NONE, bound)));

        // Assigned UNBOUND artifact: allowed for Unbound input, refused for Bound input
        ArtifactRecord assignedUnbound = record(ArtifactState.READY, 7L,
            new ArtifactDestination.Assigned(PATH, TARGET_ID, TARGET.revision(), BindingKind.UNBOUND), OverwriteMode.REPLACE, Elevation.NONE);
        when(registry.find(ART_ID)).thenReturn(Optional.of(assignedUnbound));
        assertThat(service.upload(job(input(PATH, 7L, OverwriteMode.REPLACE, Elevation.NONE, unbound)), CONTROL).verdict())
            .isEqualTo(OperationState.COMPLETED);
        assertFileGuardRefusal(job(input(PATH, 7L, OverwriteMode.REPLACE, Elevation.NONE, bound)));

        // Assigned BOUND artifact: refused for Unbound input, wrong path, wrong target, wrong revision, wrong size, wrong overwrite, wrong elevation
        ArtifactRecord assignedBound = record(ArtifactState.READY, 7L,
            new ArtifactDestination.Assigned(PATH, TARGET_ID, TARGET.revision(), BindingKind.BOUND), OverwriteMode.REPLACE, Elevation.NONE);
        when(registry.find(ART_ID)).thenReturn(Optional.of(assignedBound));
        assertFileGuardRefusal(job(input(PATH, 7L, OverwriteMode.REPLACE, Elevation.NONE, unbound)));
        assertFileGuardRefusal(job(input(OTHER_PATH, 7L, OverwriteMode.REPLACE, Elevation.NONE, bound)));
        assertFileGuardRefusal(job(input(PATH, 7L, OverwriteMode.REPLACE, Elevation.NONE,
            new FileBinding.Bound(new FileTargetBinding(OTHER_TARGET, TARGET.revision())))));
        assertFileGuardRefusal(job(input(PATH, 7L, OverwriteMode.REPLACE, Elevation.NONE,
            new FileBinding.Bound(new FileTargetBinding(TARGET_ID, OTHER_REV)))));
        assertFileGuardRefusal(job(input(PATH, 99L, OverwriteMode.REPLACE, Elevation.NONE, bound)));
        assertFileGuardRefusal(job(input(PATH, 7L, OverwriteMode.FAIL_IF_EXISTS, Elevation.NONE, bound)));
        assertFileGuardRefusal(job(input(PATH, 7L, OverwriteMode.REPLACE, Elevation.SUDO, bound)));
    }

    private void assertFileGuardRefusal(UploadJob job) {
        assertThatThrownBy(() -> service.upload(job, CONTROL))
            .isInstanceOf(DispatchRefusedException.class)
            .extracting(e -> ((DispatchRefusedException) e).failure().stage())
            .isEqualTo(DispatchStage.FILE_GUARD);
    }

    private UploadJob job(UploadInput input) {
        return new UploadJob(TARGET, TARGET.revision(), input, new FilePermission.PlatformDefault());
    }

    private UploadInput input(PosixRemotePath path, long size, OverwriteMode overwrite, Elevation elevation, FileBinding binding) {
        return new UploadInput(ART_ID, path, FILE_NAME, size, DIGEST, overwrite, elevation, binding, UploadProtocol.MCP_JSON_V1);
    }

    private ArtifactRecord record(ArtifactState state, long size, ArtifactDestination dest, OverwriteMode overwrite, Elevation elevation) {
        ArtifactSpec spec = new ArtifactSpec(ArtifactDirection.UPLOAD, FILE_NAME, size, new ArtifactOrigin.Transfer(), dest,
            overwrite, elevation, UploadProtocol.MCP_JSON_V1, ArtifactRetention.RELEASABLE, Duration.ofMinutes(15));
        return new ArtifactRecord(ART_ID, spec, state, size, 1, new ContentDigest.Sealed(DIGEST),
            new ArtifactSubmission.NotSubmitted(), new ArtifactProvenance.NoProvenance(), new ConsumeState.NotConsumed(), 1L, NOW, NOW.plusSeconds(600));
    }

    private static ResolvedTarget resolvedTarget() {
        Target entry = new Target(TARGET_ID, new TargetDisplayName("Linux"), new ProfileAlias("ro"), new ProfileAlias("rw"),
            new ProfileAlias("cred"), Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop());
        ConnectionProfile ro = new ConnectionProfile("host.example", 22, "deploy", Setting.given("SHA256:key"), Setting.unset(), AuthMethod.AGENT,
            Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile rw = new ConnectionProfile("host.example", 22, "deploy", Setting.given("SHA256:key"), Setting.unset(), AuthMethod.AGENT,
            Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        return ResolvedTarget.of(entry, ro, rw, DIGESTER);
    }
}
