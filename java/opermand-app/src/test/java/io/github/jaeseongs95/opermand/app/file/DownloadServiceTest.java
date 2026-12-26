package io.github.jaeseongs95.opermand.app.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactReservation;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactSpec;
import io.github.jaeseongs95.opermand.app.artifact.BindingKind;
import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.DownloadRequest;
import io.github.jaeseongs95.opermand.app.remote.DownloadResult;
import io.github.jaeseongs95.opermand.app.remote.ElevationPlan;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding;
import io.github.jaeseongs95.opermand.app.remote.PayloadSink;
import io.github.jaeseongs95.opermand.app.remote.RemoteFileTransfer;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.storage.DiskSpace;
import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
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
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class DownloadServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final ArtifactId ART_ID = new ArtifactId("d".repeat(48));
    private static final OperationId OP_ID = new OperationId("5".repeat(48));
    private static final ResolvedTarget TARGET = resolvedTarget();
    private static final ExecutionControl CONTROL = new ExecutionControl(new CancelSource(), () -> { });

    private ArtifactRegistry registry;
    private ArtifactPayloadStore payloads;
    private RemoteFileTransfer transfer;
    private DownloadService service;

    @BeforeEach
    void setUp() {
        registry = mock(ArtifactRegistry.class);
        payloads = mock(ArtifactPayloadStore.class);
        transfer = mock(RemoteFileTransfer.class);

        TargetPlatform linux = mock(TargetPlatform.class);
        when(linux.os()).thenReturn(TargetOs.LINUX);
        when(linux.elevationPlan()).thenReturn(new ElevationPlan.SudoNonInteractive(
            new io.github.jaeseongs95.opermand.app.remote.FixedRemoteCommand("sudo-probe", "sudo -n true")));
        when(linux.pathPolicy(any())).thenReturn(new PathPolicyBinding.NoRootPolicy());

        TargetPlatform windows = mock(TargetPlatform.class);
        when(windows.os()).thenReturn(TargetOs.WINDOWS);
        when(windows.elevationPlan()).thenReturn(new ElevationPlan.NotSupported());
        when(windows.pathPolicy(any())).thenReturn(new PathPolicyBinding.NoRootPolicy());

        TransferSupport support = new TransferSupport(new TargetPlatformRegistry(List.of(linux, windows)));
        when(payloads.usable()).thenReturn(new DiskSpace(1024L * 1024L * 1024L));

        service = new DownloadService(registry, payloads, transfer, support, new TransferOutcomes(),
            TransferLimits.defaults(), StagingTimes.defaults(), DIGESTER, CLOCK);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4015")
    @Test
    @DisplayName("download handles elevated unbound root path fallback and reservation refusals")
    void downloadHandlesElevatedUnboundRootPathAndReservationRefusals() {
        DownloadInput input = new DownloadInput(new PosixRemotePath("/tmp/" + "a".repeat(260)), Elevation.SUDO, new FileBinding.Unbound(),
            new Utf8Text("caller"), new Utf8Text("display"));
        DownloadJob job = new DownloadJob(TARGET, TARGET.revision(), input, OP_ID);

        when(registry.reserve(any(), any(), any())).thenThrow(new RequestRefusedException(ArtifactErrorCode.ARTIFACT_MAINTENANCE));
        DownloadExecution portalFail = service.download(job, CONTROL);
        assertThat(portalFail).isInstanceOfSatisfying(DownloadExecution.NotStored.class, ns -> {
            assertThat(ns.outcome().verdict()).isEqualTo(OperationState.FAILED);
            assertThat(ns.outcome().texts().getFirst()).startsWith("ARTIFACT_MAINTENANCE:");
        });

        ArgumentCaptor<ArtifactSpec> specCaptor = ArgumentCaptor.forClass(ArtifactSpec.class);
        verify(registry).reserve(specCaptor.capture(), eq(NOW), any());
        assertThat(specCaptor.getValue().fileName().value()).isEqualTo("download.bin");
        assertThat(((io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination.Assigned) specCaptor.getValue().destination()).binding())
            .isEqualTo(BindingKind.UNBOUND);

        org.mockito.Mockito.doReturn(new ArtifactReservation.BudgetExceeded(100, 100, 100)).when(registry).reserve(any(), any(), any());
        DownloadExecution refused = service.download(job, CONTROL);
        assertThat(refused).isInstanceOfSatisfying(DownloadExecution.NotStored.class, ns ->
            assertThat(ns.outcome().texts().getFirst()).startsWith("ARTIFACT_QUOTA:"));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4016")
    @Test
    @DisplayName("download handles sink local failure during Failed and Fetched, digest mismatch, and completeDownload failures")
    void downloadHandlesSinkFailuresDigestMismatchAndCompleteDownloadErrors() {
        DownloadInput input = new DownloadInput(new PosixRemotePath("/var/log/app.log"), Elevation.NONE, new FileBinding.Unbound(),
            new Utf8Text("caller"), new Utf8Text("display"));
        DownloadJob job = new DownloadJob(TARGET, TARGET.revision(), input, OP_ID);

        when(registry.reserve(any(), any(), any())).thenReturn(new ArtifactReservation.Reserved(ART_ID));
        when(registry.sizeDownload(eq(ART_ID), any(Long.class), any())).thenReturn(new ArtifactReservation.Reserved(ART_ID));

        // 1. Sink fails on payload append and adapter reports LOCAL_IO_FAILED
        doThrow(new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR)).when(payloads).append(eq(ART_ID), eq(0L), any());
        when(transfer.download(any(DownloadRequest.class), any(PayloadSink.class), eq(CONTROL))).thenAnswer(inv -> {
            PayloadSink sink = inv.getArgument(1);
            sink.expect(4L);
            sink.append("data".getBytes(StandardCharsets.UTF_8));
            return new DownloadResult.Failed(TransferFailureCause.LOCAL_IO_FAILED);
        });
        DownloadExecution localFail = service.download(job, CONTROL);
        assertThat(localFail).isInstanceOfSatisfying(DownloadExecution.NotStored.class, ns ->
            assertThat(ns.outcome().texts().getFirst()).startsWith("ARTIFACT_STORAGE_IO_ERROR:"));

        // 2. Sink failed yet adapter returned Fetched -> stored() detects SinkResult.Failed
        byte[] data = "data".getBytes(StandardCharsets.UTF_8);
        Digest digest = DIGESTER.digest(data);
        when(transfer.download(any(DownloadRequest.class), any(PayloadSink.class), eq(CONTROL))).thenAnswer(inv -> {
            PayloadSink sink = inv.getArgument(1);
            sink.expect(4L);
            sink.append(data);
            return new DownloadResult.Fetched(4L, digest);
        });
        DownloadExecution fetchedAfterSinkFail = service.download(job, CONTROL);
        assertThat(fetchedAfterSinkFail).isInstanceOfSatisfying(DownloadExecution.NotStored.class, ns ->
            assertThat(ns.outcome().texts().getFirst()).startsWith("ARTIFACT_STORAGE_IO_ERROR:"));

        // 3. Digest mismatch with matching size
        when(payloads.append(eq(ART_ID), eq(0L), any())).thenReturn(new io.github.jaeseongs95.opermand.app.storage.PayloadWrite(4L));
        Digest wrongDigest = DIGESTER.digest("xxxx".getBytes(StandardCharsets.UTF_8));
        when(transfer.download(any(DownloadRequest.class), any(PayloadSink.class), eq(CONTROL))).thenAnswer(inv -> {
            PayloadSink sink = inv.getArgument(1);
            sink.expect(4L);
            sink.append(data);
            return new DownloadResult.Fetched(4L, wrongDigest);
        });
        DownloadExecution mismatch = service.download(job, CONTROL);
        assertThat(mismatch).isInstanceOfSatisfying(DownloadExecution.NotStored.class, ns ->
            assertThat(ns.outcome().texts().getFirst()).startsWith("FILE_CHANGED:"));

        // 4. completeDownload throws RequestRefusedException -> NotStored(portalFailure)
        when(transfer.download(any(DownloadRequest.class), any(PayloadSink.class), eq(CONTROL))).thenAnswer(inv -> {
            PayloadSink sink = inv.getArgument(1);
            sink.expect(4L);
            sink.append(data);
            return new DownloadResult.Fetched(4L, digest);
        });
        when(registry.completeDownload(ART_ID, digest)).thenThrow(new RequestRefusedException(ArtifactErrorCode.ARTIFACT_EXPIRED));
        DownloadExecution refusedComplete = service.download(job, CONTROL);
        assertThat(refusedComplete).isInstanceOfSatisfying(DownloadExecution.NotStored.class, ns ->
            assertThat(ns.outcome().texts().getFirst()).startsWith("ARTIFACT_EXPIRED:"));

        // 5. completeDownload throws RuntimeException -> discards and rethrows
        doThrow(new IllegalStateException("db down")).when(registry).completeDownload(ART_ID, digest);
        assertThatThrownBy(() -> service.download(job, CONTROL))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("db down");

        // 6. Successful completeDownload without operationId (null)
        ArtifactRecord ready = mock(ArtifactRecord.class);
        org.mockito.Mockito.doReturn(ready).when(registry).completeDownload(ART_ID, digest);
        DownloadExecution ok = service.download(new DownloadJob(TARGET, TARGET.revision(), input, null), CONTROL);
        assertThat(ok).isInstanceOfSatisfying(DownloadExecution.Stored.class, s -> assertThat(s.artifact()).isSameAs(ready));
    }

    private static ResolvedTarget resolvedTarget() {
        Target entry = new Target(new TargetId("linux-1"), new TargetDisplayName("Linux"), new ProfileAlias("ro"), new ProfileAlias("rw"),
            new ProfileAlias("cred"), Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop());
        ConnectionProfile ro = new ConnectionProfile("host.example", 22, "deploy", Setting.given("SHA256:key"), Setting.unset(), AuthMethod.AGENT,
            Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile rw = new ConnectionProfile("host.example", 22, "deploy", Setting.given("SHA256:key"), Setting.unset(), AuthMethod.AGENT,
            Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        return ResolvedTarget.of(entry, ro, rw, DIGESTER);
    }
}
