package io.github.jaeseongs95.opermand.app.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.path.PathSyntax;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The sealed results of the ports. Each {@code switch} below has no {@code default}: a variant added to a result without a decision here does not compile, which is how
 * "a confirmed refusal" and "an outcome that is not known" stay apart (stage 3 design 2.2, 4.2, 6.2).
 */
@VeridgerKind("UNIT")
class RemoteResultsTest {

    private static final Instant T0 = Instant.parse("2026-11-12T00:00:00Z");
    private static final Digest DIGEST = new Digest("c".repeat(64));

    private static String name(UploadResult result) {
        return switch (result) {
            case UploadResult.Published _ -> "published";
            case UploadResult.Refused _ -> "refused";
            case UploadResult.RolledBack _ -> "rolled-back";
            case UploadResult.Unconfirmed _ -> "unconfirmed";
            case UploadResult.NotDispatched _ -> "not-dispatched";
        };
    }

    private static String name(DownloadResult result) {
        return switch (result) {
            case DownloadResult.Fetched _ -> "fetched";
            case DownloadResult.Refused _ -> "refused";
            case DownloadResult.TooLarge _ -> "too-large";
            case DownloadResult.Failed _ -> "failed";
        };
    }

    private static String name(PermissionResult result) {
        return switch (result) {
            case PermissionResult.Applied _ -> "applied";
            case PermissionResult.Unsupported _ -> "unsupported";
            case PermissionResult.Refused _ -> "refused";
            case PermissionResult.Unconfirmed _ -> "unconfirmed";
            case PermissionResult.NotDispatched _ -> "not-dispatched";
        };
    }

    private static String name(ElevationResult result) {
        return switch (result) {
            case ElevationResult.Granted _ -> "granted";
            case ElevationResult.Denied _ -> "denied";
            case ElevationResult.NotApplicable _ -> "not-applicable";
            case ElevationResult.Unavailable _ -> "unavailable";
        };
    }

    private static String name(PathPolicyDecision decision) {
        return switch (decision) {
            case PathPolicyDecision.Enforce _ -> "enforce";
            case PathPolicyDecision.Bypass _ -> "bypass";
            case PathPolicyDecision.NotApplicable _ -> "not-applicable";
            case PathPolicyDecision.Unconfirmed _ -> "unconfirmed";
        };
    }

    private static String name(UnconfirmedCause cause) {
        return switch (cause) {
            case UnconfirmedCause.TransportLost _ -> "transport-lost";
            case UnconfirmedCause.RestoreUnconfirmed restoreUnconfirmed -> "restore:" + restoreUnconfirmed.leftoverName();
            case UnconfirmedCause.DurabilityUnconfirmed _ -> "durability";
            case UnconfirmedCause.CleanupUnconfirmed cleanupUnconfirmed -> "cleanup:" + cleanupUnconfirmed.leftoverName();
        };
    }

    private static String name(FileDiagnostic diagnostic) {
        return switch (diagnostic) {
            case FileDiagnostic.None _ -> "none";
            case FileDiagnostic.SftpStatus status -> "sftp:" + status.code();
            case FileDiagnostic.NoSpace _ -> "no-space";
        };
    }

    private static String name(ElevationPlan plan) {
        return switch (plan) {
            case ElevationPlan.SudoNonInteractive _ -> "sudo";
            case ElevationPlan.WindowsAdministratorCheck _ -> "windows";
            case ElevationPlan.NotSupported _ -> "not-supported";
        };
    }

    private static String name(PermissionSupport support) {
        return switch (support) {
            case PermissionSupport.Supported _ -> "supported";
            case PermissionSupport.Unsupported unsupported -> "unsupported:" + unsupported.reason();
        };
    }

    private static String name(ProfileLookup lookup) {
        return switch (lookup) {
            case ProfileLookup.Found _ -> "found";
            case ProfileLookup.NotConfigured notConfigured -> "not-configured:" + notConfigured.alias().value();
        };
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4085")
    @Test
    @DisplayName("S3-SF-04 S3-SF-05 an upload is published, refused, rolled back, unconfirmed or not dispatched, and only Published can settle the operation as completed")
    void uploadResultsKeepRefusalAndUncertaintyApart() {
        UploadResult.Published published = new UploadResult.Published(DIGEST, T0, ReplaceMethod.POSIX_RENAME);
        List<UploadResult> all = List.of(published, new UploadResult.Refused(TransferErrorCode.DESTINATION_EXISTS, new FileDiagnostic.None(), CleanupState.COMPLETE),
            new UploadResult.RolledBack(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.SftpStatus(3), new RestoreEvidence(T0)),
            new UploadResult.Unconfirmed(new UnconfirmedCause.TransportLost(), CleanupState.INCOMPLETE), new UploadResult.NotDispatched(TransferFailureCause.CONNECT_FAILED));
        assertThat(all.stream().map(RemoteResultsTest::name).toList()).containsExactly("published", "refused", "rolled-back", "unconfirmed", "not-dispatched");
        assertThat(published.evidence()).isEqualTo(new CompletionEvidence.FilePublished(T0, DIGEST));
        assertThat(published.evidence().confirmsCompletion()).isTrue();
        assertThatThrownBy(() -> new UploadResult.Published(DIGEST, T0, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new UploadResult.RolledBack(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.None(), null)).isInstanceOf(NullPointerException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4086")
    @Test
    @DisplayName("S3-SF-05 an unconfirmed upload names its cause; a leftover file is named, and every cause is an outcome the owner reconciles")
    void unconfirmedCausesAreNamed() {
        assertThat(name(new UnconfirmedCause.RestoreUnconfirmed(".opermand-bak-1"))).isEqualTo("restore:.opermand-bak-1");
        assertThat(name(new UnconfirmedCause.CleanupUnconfirmed(".opermand-1.part"))).isEqualTo("cleanup:.opermand-1.part");
        assertThat(name(new UnconfirmedCause.DurabilityUnconfirmed())).isEqualTo("durability");
        assertThat(name(new UnconfirmedCause.TransportLost())).isEqualTo("transport-lost");
        assertThatThrownBy(() -> new UnconfirmedCause.CleanupUnconfirmed(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new UnconfirmedCause.RestoreUnconfirmed("x".repeat(256))).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4087")
    @Test
    @DisplayName("S3-SF-06 S3-SF-07 S3-SF-08 S3-SF-09 a download is fetched, refused, too large or failed; a fetched file is verified, a too-large one is above its limit")
    void downloadResultsReadOnly() {
        DownloadResult.Fetched fetched = new DownloadResult.Fetched(850, DIGEST);
        List<DownloadResult> all = List.of(fetched, new DownloadResult.Refused(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.SftpStatus(3)),
            new DownloadResult.TooLarge(64L * 1024 * 1024 + 1, 64L * 1024 * 1024), new DownloadResult.Failed(TransferFailureCause.TRANSPORT_LOST));
        assertThat(all.stream().map(RemoteResultsTest::name).toList()).containsExactly("fetched", "refused", "too-large", "failed");
        assertThat(fetched.evidence()).isEqualTo(new CompletionEvidence.FileRead(true));
        assertThat(fetched.evidence().confirmsCompletion()).isTrue();
        assertThat(new DownloadResult.Fetched(0, DIGEST).size()).isZero();
        assertThatThrownBy(() -> new DownloadResult.Fetched(-1, DIGEST)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DownloadResult.TooLarge(10, 10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DownloadResult.TooLarge(10, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4088")
    @Test
    @DisplayName("S3-SF-10 a shortage of space on the target is a diagnostic of its own, not a permission refusal")
    void noSpaceIsNotAPermissionProblem() {
        assertThat(name(new FileDiagnostic.NoSpace())).isEqualTo("no-space").isNotEqualTo(name(new FileDiagnostic.SftpStatus(3)));
        assertThat(name(new FileDiagnostic.None())).isEqualTo("none");
        assertThatThrownBy(() -> new FileDiagnostic.SftpStatus(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4089")
    @Test
    @DisplayName("S3-SF-11 a target that cannot set permission bits answers Unsupported with a reason, and the results are five closed variants")
    void permissionResults() {
        List<PermissionResult> all = List.of(new PermissionResult.Applied(), new PermissionResult.Unsupported(UnsupportedReason.WINDOWS_SFTP_CHMOD),
            new PermissionResult.Refused(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.None()), new PermissionResult.Unconfirmed(new UnconfirmedCause.TransportLost()),
            new PermissionResult.NotDispatched(TransferFailureCause.DEADLINE));
        assertThat(all.stream().map(RemoteResultsTest::name).toList()).containsExactly("applied", "unsupported", "refused", "unconfirmed", "not-dispatched");
        assertThat(name(new PermissionSupport.Unsupported(UnsupportedReason.WINDOWS_SFTP_CHMOD))).isEqualTo("unsupported:WINDOWS_SFTP_CHMOD");
        assertThat(name(new PermissionSupport.Supported())).isEqualTo("supported");
        assertThatThrownBy(() -> new PermissionResult.Unsupported(null)).isInstanceOf(NullPointerException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4090")
    @Test
    @DisplayName("S3-EL-03 S3-EL-04 an elevation check is granted, denied, not applicable to an operating system, or unavailable; a plan is one of three values")
    void elevationResultsAndPlans() {
        FixedRemoteCommand probe = new FixedRemoteCommand("admin-probe", "whoami /groups");
        List<ElevationResult> all = List.of(new ElevationResult.Granted(), new ElevationResult.Denied(), new ElevationResult.NotApplicable(TargetOs.LINUX),
            new ElevationResult.Unavailable(TransferFailureCause.CANCELLED));
        assertThat(all.stream().map(RemoteResultsTest::name).toList()).containsExactly("granted", "denied", "not-applicable", "unavailable");
        List<ElevationPlan> plans = List.of(new ElevationPlan.SudoNonInteractive(probe), new ElevationPlan.WindowsAdministratorCheck(probe), new ElevationPlan.NotSupported());
        assertThat(plans.stream().map(RemoteResultsTest::name).toList()).containsExactly("sudo", "windows", "not-supported");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4091")
    @Test
    @DisplayName("S3-SF-15 the path policy answers enforce, bypass, not applicable or unconfirmed")
    void pathPolicyDecisions() {
        List<PathPolicyDecision> all = List.of(new PathPolicyDecision.Enforce(PathSyntax.WINDOWS.path("C:\\root")), new PathPolicyDecision.Bypass(),
            new PathPolicyDecision.NotApplicable(), new PathPolicyDecision.Unconfirmed());
        assertThat(all.stream().map(RemoteResultsTest::name).toList()).containsExactly("enforce", "bypass", "not-applicable", "unconfirmed");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4092")
    @Test
    @DisplayName("S3-SS-08 S3-SS-10 a profile lookup is found or not configured by name")
    void profileLookups() {
        ProfileAlias alias = new ProfileAlias("jump-1");
        ConnectionProfile profile = new ConnectionProfile("host.example", 22, "deploy", Setting.unset(), Setting.unset(), AuthMethod.AGENT, Setting.unset(), Setting.unset(),
            AccessMode.READ_WRITE, TtyMode.NO_TTY);
        assertThat(name(new ProfileLookup.NotConfigured(alias))).isEqualTo("not-configured:jump-1");
        assertThat(name(new ProfileLookup.Found(profile))).isEqualTo("found");
        assertThatThrownBy(() -> new ProfileLookup.Found(null)).isInstanceOf(NullPointerException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4093")
    @Test
    @DisplayName("S3-EX-01 an execution report holds the domain outcome and the timeline, and the outcome decides the state as the domain says")
    void executionReportKeepsTheDomainOutcome() {
        ExecutionOutcome outcome = ExecutionOutcome.exited(0, List.of());
        ExecutionReport report = new ExecutionReport(outcome, ExecutionTimeline.empty().marked(ExecutionPhase.CONNECT_STARTED, T0));
        assertThat(report.outcome().verdict()).isEqualTo(OperationState.COMPLETED);
        assertThat(report.timeline().marks()).hasSize(1);
        assertThatThrownBy(() -> new ExecutionReport(null, ExecutionTimeline.empty())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ExecutionReport(outcome, null)).isInstanceOf(NullPointerException.class);
    }
}
