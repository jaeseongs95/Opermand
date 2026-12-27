package io.github.jaeseongs95.opermand.ssh.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionReport;
import io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline;
import io.github.jaeseongs95.opermand.app.remote.FileDiagnostic;
import io.github.jaeseongs95.opermand.app.remote.OutputSink;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecution;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecutor;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.ReplaceMethod;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.remote.UnconfirmedCause;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CaptureState;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.operation.OutputState;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.RemoteState;
import io.github.jaeseongs95.opermand.domain.operation.ResultFlag;
import io.github.jaeseongs95.opermand.domain.operation.SignalDelivery;
import io.github.jaeseongs95.opermand.domain.operation.StreamCapture;
import io.github.jaeseongs95.opermand.domain.operation.TimeoutMs;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.ssh.sftp.MetadataPreservingReplacer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class WindowsMetadataPreservingReplacerTest {

    private static final RemoteTarget TARGET = new RemoteTarget(
        new TargetId("windows"), TargetRevision.of("a".repeat(64)), new ProfileAlias("writer"), AccessMode.READ_WRITE);
    private static final WindowsRemotePath PATH = new WindowsRemotePath("C:\\work\\dir [1]\\file 'a' $x.txt");
    private static final String TEMP_NAME = ".opermand-0123456789abcdef0123456789abcdef0123456789abcdef.part";
    private static final String BACKUP_NAME = ".opermand-bak-fedcba9876543210fedcba9876543210fedcba9876543210";

    private static final class RecordingExecutor implements RemoteExecutor {
        private final ExecutionOutcome outcome;
        private final List<String> stdins = new ArrayList<>();
        private final List<String> commandLines = new ArrayList<>();

        RecordingExecutor(ExecutionOutcome outcome) {
            this.outcome = outcome;
        }

        @Override
        public ExecutionReport run(RemoteExecution request, OutputSink sink, ExecutionControl control) {
            stdins.add(new String(request.command().stdin().bytes(), StandardCharsets.UTF_8));
            commandLines.add(request.command().commandLine());
            return new ExecutionReport(outcome, ExecutionTimeline.empty());
        }
    }

    private static WindowsMetadataPreservingReplacer newReplacer(RemoteExecutor executor) {
        return new WindowsMetadataPreservingReplacer(new WindowsCommandWrapper(new RemoteScripts()), executor);
    }

    private static ExecutionOutcome customOutcome(ExecutionReason reason, ExitStatus exit, ExecutionFailure failure) {
        return new ExecutionOutcome(
            reason, RemoteState.UNKNOWN, exit, SignalDelivery.NOT_SENT, CleanupState.INCOMPLETE, Reconciliation.REQUIRED,
            OutputState.NOT_REPORTED, CaptureState.NOT_REPORTED, new TimeoutMs.None(),
            new StreamCapture.NotCaptured(), new StreamCapture.NotCaptured(), failure, ResultFlag.FAILED,
            List.of(), new CompletionEvidence.NoEvidence());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0778")
    @Test
    @DisplayName("WindowsMetadataPreservingReplacer applies only to WindowsRemotePath instances")
    void appliesOnlyToWindowsPaths() {
        WindowsMetadataPreservingReplacer replacer = newReplacer(new RecordingExecutor(ExecutionOutcome.exited(0, List.of())));

        assertThat(replacer.applies(PATH)).isTrue();
        assertThat(replacer.applies(new WindowsRemotePath("C:/work/file.txt"))).isTrue();
        assertThat(replacer.applies(new PosixRemotePath("/home/user/file.txt"))).isFalse();
        assertThat(replacer.applies(null)).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0779")
    @Test
    @DisplayName("Path and sibling names travel strictly as Base64 data inside the stdin script and invoke ReplaceFile fail-closed")
    void inputsTravelAsBase64DataAndFailClosed() {
        RecordingExecutor executor = new RecordingExecutor(ExecutionOutcome.exited(0, List.of()));
        WindowsMetadataPreservingReplacer replacer = newReplacer(executor);

        MetadataPreservingReplacer.Outcome outcome = replacer.replace(TARGET, PATH, TEMP_NAME, BACKUP_NAME, TransferLimits.defaults());

        assertThat(outcome).isEqualTo(new MetadataPreservingReplacer.Replaced(ReplaceMethod.WINDOWS_REPLACE_FILE));
        assertThat(executor.stdins).hasSize(1);
        String script = executor.stdins.getFirst();
        assertThat(script).contains(Base64.getEncoder().encodeToString(PATH.value().getBytes(StandardCharsets.UTF_8)));
        assertThat(script).contains(Base64.getEncoder().encodeToString(TEMP_NAME.getBytes(StandardCharsets.UTF_8)));
        assertThat(script).contains(Base64.getEncoder().encodeToString(BACKUP_NAME.getBytes(StandardCharsets.UTF_8)));
        assertThat(script).doesNotContain("dir [1]").doesNotContain("file 'a'").doesNotContain(TEMP_NAME).doesNotContain(BACKUP_NAME);
        assertThat(script).contains("[IO.File]::Replace($src,$dst,$bak,$false)");
        assertThat(script).contains("ReparsePoint");
        assertThat(executor.commandLines.getFirst()).doesNotContain("dir [1]").doesNotContain(TEMP_NAME);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0780")
    @Test
    @DisplayName("Exit codes 0, 3, 4, 5, 6, 7 and unexpected exit codes map to the exact replacement outcomes")
    void mapsAllExitCodes() {
        assertThat(replaceWith(ExecutionOutcome.exited(0, List.of())))
            .isEqualTo(new MetadataPreservingReplacer.Replaced(ReplaceMethod.WINDOWS_REPLACE_FILE));
        assertThat(replaceWith(ExecutionOutcome.exited(3, List.of())))
            .isEqualTo(new MetadataPreservingReplacer.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None()));
        assertThat(replaceWith(ExecutionOutcome.exited(4, List.of())))
            .isEqualTo(new MetadataPreservingReplacer.Refused(TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None()));
        assertThat(replaceWith(ExecutionOutcome.exited(5, List.of())))
            .isEqualTo(new MetadataPreservingReplacer.Refused(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.None()));
        assertThat(replaceWith(ExecutionOutcome.exited(6, List.of())))
            .isEqualTo(new MetadataPreservingReplacer.Refused(TransferErrorCode.STAGING_UNAVAILABLE, new FileDiagnostic.None()));
        assertThat(replaceWith(ExecutionOutcome.exited(7, List.of())))
            .isEqualTo(new MetadataPreservingReplacer.Unconfirmed(new UnconfirmedCause.RestoreUnconfirmed(BACKUP_NAME)));
        assertThat(replaceWith(ExecutionOutcome.exited(1, List.of())))
            .isEqualTo(new MetadataPreservingReplacer.Unconfirmed(new UnconfirmedCause.RestoreUnconfirmed(BACKUP_NAME)));
        assertThat(replaceWith(ExecutionOutcome.exited(255, List.of())))
            .isEqualTo(new MetadataPreservingReplacer.Unconfirmed(new UnconfirmedCause.RestoreUnconfirmed(BACKUP_NAME)));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0781")
    @Test
    @DisplayName("Transport loss, deadline, cancel, channel open failure, connect failure, and non-exited statuses fail closed as RestoreUnconfirmed")
    void mapsNonCleanExecutionOutcomesToRestoreUnconfirmed() {
        MetadataPreservingReplacer.Outcome expected =
            new MetadataPreservingReplacer.Unconfirmed(new UnconfirmedCause.RestoreUnconfirmed(BACKUP_NAME));
        ExecutionFailure execLost = new ExecutionFailure.Classified(
            ExecutionStage.SSH_EXECUTION, ExecutionErrorCode.SSH_EXECUTION_FAILED, RemoteOutcome.UNKNOWN);
        ExecutionFailure connectFailed = new ExecutionFailure.Classified(
            ExecutionStage.SSH_CONNECT, ExecutionErrorCode.SSH_CONNECT_FAILED, RemoteOutcome.NOT_STARTED);

        assertThat(replaceWith(ExecutionOutcome.transportLost(execLost, List.of()))).isEqualTo(expected);
        assertThat(replaceWith(ExecutionOutcome.notDispatched(ExecutionReason.DEADLINE, List.of()))).isEqualTo(expected);
        assertThat(replaceWith(ExecutionOutcome.notDispatched(ExecutionReason.CANCEL, List.of()))).isEqualTo(expected);
        assertThat(replaceWith(ExecutionOutcome.notDispatched(ExecutionReason.CHANNEL_OPEN_FAILED, List.of()))).isEqualTo(expected);
        assertThat(replaceWith(customOutcome(ExecutionReason.INPUT_FAILED, new ExitStatus.NoExit(), execLost))).isEqualTo(expected);
        assertThat(replaceWith(customOutcome(ExecutionReason.EXIT, new ExitStatus.Exited(0), connectFailed))).isEqualTo(expected);
        assertThat(replaceWith(customOutcome(ExecutionReason.EXIT, new ExitStatus.Signaled("KILL"), new ExecutionFailure.Unclassified()))).isEqualTo(expected);
        assertThat(replaceWith(customOutcome(ExecutionReason.EXIT, new ExitStatus.NoExit(), new ExecutionFailure.Unclassified()))).isEqualTo(expected);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0782")
    @Test
    @DisplayName("Invalid sibling names or non-Windows target paths are refused before invoking the remote executor")
    void rejectsInvalidNamesAndNonWindowsPathsWithoutDispatching() {
        RecordingExecutor executor = new RecordingExecutor(ExecutionOutcome.exited(0, List.of()));
        WindowsMetadataPreservingReplacer replacer = newReplacer(executor);

        List<String> invalidNames = List.of("", ".", "..", "../evil", "a/b", "a\\b", "foo..bar", "with space", "semi;colon", "x".repeat(256));
        for (String bad : invalidNames) {
            assertThat(replacer.replace(TARGET, PATH, bad, BACKUP_NAME, TransferLimits.defaults()))
                .as("invalid tempName [%s]", bad)
                .isEqualTo(new MetadataPreservingReplacer.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None()));
            assertThat(replacer.replace(TARGET, PATH, TEMP_NAME, bad, TransferLimits.defaults()))
                .as("invalid backupName [%s]", bad)
                .isEqualTo(new MetadataPreservingReplacer.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None()));
        }
        assertThat(replacer.replace(TARGET, new PosixRemotePath("/work/file.txt"), TEMP_NAME, BACKUP_NAME, TransferLimits.defaults()))
            .isEqualTo(new MetadataPreservingReplacer.Refused(TransferErrorCode.INVALID_REQUEST, new FileDiagnostic.None()));
        assertThat(executor.stdins).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0783")
    @Test
    @DisplayName("Null arguments are rejected eagerly")
    void rejectsNullArguments() {
        WindowsCommandWrapper wrapper = new WindowsCommandWrapper(new RemoteScripts());
        RecordingExecutor executor = new RecordingExecutor(ExecutionOutcome.exited(0, List.of()));
        WindowsMetadataPreservingReplacer replacer = new WindowsMetadataPreservingReplacer(wrapper, executor);

        assertThatThrownBy(() -> new WindowsMetadataPreservingReplacer(null, executor)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new WindowsMetadataPreservingReplacer(wrapper, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> replacer.replace(null, PATH, TEMP_NAME, BACKUP_NAME, TransferLimits.defaults())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> replacer.replace(TARGET, null, TEMP_NAME, BACKUP_NAME, TransferLimits.defaults())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> replacer.replace(TARGET, PATH, null, BACKUP_NAME, TransferLimits.defaults())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> replacer.replace(TARGET, PATH, TEMP_NAME, null, TransferLimits.defaults())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> replacer.replace(TARGET, PATH, TEMP_NAME, BACKUP_NAME, null)).isInstanceOf(NullPointerException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0784")
    @Test
    @Tag("windows-only")
    @DisplayName("Real PowerShell replacement preserves protected explicit NTFS DACL, owner, Low integrity label, and creation time, and refuses NTFS junctions and read-only targets")
    void realPowerShellReplacementPreservesNtfsMetadataAndRefusesReparsePoints(@TempDir Path tempDir) throws IOException, InterruptedException {
        String psExe = io.github.jaeseongs95.opermand.ssh.profile.TestFiles.resolveWindowsSystemExecutable(
            "System32", "WindowsPowerShell", "v1.0", "powershell.exe"
        );
        String icaclsExe = io.github.jaeseongs95.opermand.ssh.profile.TestFiles.resolveWindowsSystemExecutable(
            "System32", "icacls.exe"
        );
        String encodedIcacls = Base64.getEncoder().encodeToString(icaclsExe.getBytes(StandardCharsets.UTF_8));
        RemoteExecutor localPowershellExecutor = (request, _, _) -> {
            try {
                String line = request.command().commandLine();
                String marker = " -EncodedCommand ";
                int idx = line.indexOf(marker);
                assertThat(idx).as("expected -EncodedCommand in %s", line).isPositive();
                String encoded = line.substring(idx + marker.length());
                io.github.jaeseongs95.opermand.ssh.profile.TestFiles.HelperProcessResult result =
                    io.github.jaeseongs95.opermand.ssh.profile.TestFiles.runHelperProcess(
                        new ProcessBuilder(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                            "-InputFormat", "Text", "-OutputFormat", "Text", "-EncodedCommand", encoded),
                        request.command().stdin().bytes(),
                        20
                    );
                assertThat(result.finished()).as("PowerShell replace script output: %s", result.output()).isTrue();
                return new ExecutionReport(ExecutionOutcome.exited(result.exitCode(), List.of()), ExecutionTimeline.empty());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted executing local WindowsMetadataPreservingReplacer script", e);
            } catch (IOException e) {
                throw new AssertionError("Failed executing local WindowsMetadataPreservingReplacer script", e);
            }
        };
        WindowsMetadataPreservingReplacer realReplacer = newReplacer(localPowershellExecutor);

        // 1. Metadata-preserving atomic replacement on a real NTFS file
        Path realDir = Files.createDirectory(tempDir.resolve("realdir"));
        Path targetFile = Files.writeString(realDir.resolve("target.txt"), "original-bytes", StandardCharsets.UTF_8);
        String encodedTarget = Base64.getEncoder().encodeToString(targetFile.toString().getBytes(StandardCharsets.UTF_8));
        String setupAndInspectScript = "$ErrorActionPreference='Stop';$ProgressPreference='SilentlyContinue';"
            + "$p=[Text.UTF8Encoding]::new($false,$true).GetString([Convert]::FromBase64String('" + encodedTarget + "'));"
            + "$icacls=[Text.UTF8Encoding]::new($false,$true).GetString([Convert]::FromBase64String('" + encodedIcacls + "'));"
            + "$t=New-Object DateTime(2020,1,2,3,4,5,[DateTimeKind]::Utc);"
            + "[IO.File]::SetCreationTimeUtc($p,$t);"
            + "$acl=Get-Acl -LiteralPath $p;"
            + "$acl.SetAccessRuleProtection($true,$false);"
            + "foreach($r in @($acl.Access)){[void]$acl.RemoveAccessRule($r)};"
            + "$u=[Security.Principal.WindowsIdentity]::GetCurrent().Name;"
            + "$acl.AddAccessRule((New-Object Security.AccessControl.FileSystemAccessRule($u,'FullControl','Allow')));"
            + "Set-Acl -LiteralPath $p -AclObject $acl;"
            + "& $icacls $p /setintegritylevel Low | Out-Null;"
            + "if($LASTEXITCODE -ne 0){exit 11};"
            + "Write-Output ('SDDL=' + (Get-Acl -LiteralPath $p).Sddl);"
            + "Write-Output ('CTIME=' + [IO.File]::GetCreationTimeUtc($p).ToString('o'));"
            + "$save=$p + '.sddl.tmp';"
            + "try{& $icacls $p /save $save | Out-Null;"
            + "if($LASTEXITCODE -ne 0){exit 12};"
            + "$saved=([IO.File]::ReadAllText($save,[Text.Encoding]::Unicode) -replace \"`r?`n\",' | ');"
            + "Write-Output ('ICACLS_SDDL=' + $saved)}finally{if([IO.File]::Exists($save)){[IO.File]::Delete($save)}};"
            + "exit 0";
        String inspectScript = "$ErrorActionPreference='Stop';$ProgressPreference='SilentlyContinue';"
            + "$p=[Text.UTF8Encoding]::new($false,$true).GetString([Convert]::FromBase64String('" + encodedTarget + "'));"
            + "$icacls=[Text.UTF8Encoding]::new($false,$true).GetString([Convert]::FromBase64String('" + encodedIcacls + "'));"
            + "Write-Output ('SDDL=' + (Get-Acl -LiteralPath $p).Sddl);"
            + "Write-Output ('CTIME=' + [IO.File]::GetCreationTimeUtc($p).ToString('o'));"
            + "$save=$p + '.sddl.tmp';"
            + "try{& $icacls $p /save $save | Out-Null;"
            + "if($LASTEXITCODE -ne 0){exit 12};"
            + "$saved=([IO.File]::ReadAllText($save,[Text.Encoding]::Unicode) -replace \"`r?`n\",' | ');"
            + "Write-Output ('ICACLS_SDDL=' + $saved)}finally{if([IO.File]::Exists($save)){[IO.File]::Delete($save)}};"
            + "exit 0";
        String beforeOut = runLocalPowerShell(setupAndInspectScript);
        String sddlBefore = requiredLineValue(beforeOut, "SDDL=");
        String ctimeBefore = requiredLineValue(beforeOut, "CTIME=");
        String icaclsSddlBefore = requiredLineValue(beforeOut, "ICACLS_SDDL=");
        assertThat(sddlBefore).contains("D:P");
        assertThat(icaclsSddlBefore).contains("(ML;;NW;;;LW)");

        Path stagedFile = Files.writeString(realDir.resolve(TEMP_NAME), "replaced-bytes", StandardCharsets.UTF_8);
        MetadataPreservingReplacer.Outcome replaced = realReplacer.replace(
            TARGET, new WindowsRemotePath(targetFile.toString()), TEMP_NAME, BACKUP_NAME, TransferLimits.defaults());
        assertThat(replaced).isEqualTo(new MetadataPreservingReplacer.Replaced(ReplaceMethod.WINDOWS_REPLACE_FILE));
        assertThat(Files.readString(targetFile, StandardCharsets.UTF_8)).isEqualTo("replaced-bytes");
        assertThat(stagedFile).doesNotExist();
        Path backupFile = realDir.resolve(BACKUP_NAME);
        assertThat(backupFile).exists();
        assertThat(Files.readString(backupFile, StandardCharsets.UTF_8)).isEqualTo("original-bytes");

        String afterOut = runLocalPowerShell(inspectScript);
        assertThat(requiredLineValue(afterOut, "SDDL=")).isEqualTo(sddlBefore);
        assertThat(requiredLineValue(afterOut, "ICACLS_SDDL=")).contains("(ML;;NW;;;LW)");
        assertThat(requiredLineValue(afterOut, "CTIME=")).isEqualTo(ctimeBefore);

        // 2. NTFS junction ancestor is refused with UNSAFE_PATH (exit 3)
        Path junctionDir = tempDir.resolve("junctiondir");
        io.github.jaeseongs95.opermand.ssh.profile.TestFiles.createNtfsJunction(junctionDir, realDir);
        try {
            String tmp2 = ".opermand-aaaaaaaaaaaaaaaa.part";
            String bak2 = ".opermand-bak-bbbbbbbbbbbbbbbb";
            Files.writeString(realDir.resolve(tmp2), "through-junction", StandardCharsets.UTF_8);
            MetadataPreservingReplacer.Outcome junctionOutcome = realReplacer.replace(
                TARGET, new WindowsRemotePath(junctionDir.resolve("target.txt").toString()), tmp2, bak2, TransferLimits.defaults());
            assertThat(junctionOutcome).isEqualTo(new MetadataPreservingReplacer.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None()));
            assertThat(Files.readString(targetFile, StandardCharsets.UTF_8)).isEqualTo("replaced-bytes");
            assertThat(realDir.resolve(bak2)).doesNotExist();
        } finally {
            Files.deleteIfExists(junctionDir);
        }

        // 3. Read-only target is refused with PERMISSION_DENIED (exit 5), leaving target untouched and no backup
        Path readOnlyTarget = Files.writeString(realDir.resolve("readonly.txt"), "keep-me", StandardCharsets.UTF_8);
        String tmp3 = ".opermand-cccccccccccccccc.part";
        String bak3 = ".opermand-bak-dddddddddddddddd";
        Files.writeString(realDir.resolve(tmp3), "attempt", StandardCharsets.UTF_8);
        Files.setAttribute(readOnlyTarget, "dos:readonly", true);
        try {
            MetadataPreservingReplacer.Outcome roOutcome = realReplacer.replace(
                TARGET, new WindowsRemotePath(readOnlyTarget.toString()), tmp3, bak3, TransferLimits.defaults());
            assertThat(roOutcome).isEqualTo(new MetadataPreservingReplacer.Refused(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.None()));
            assertThat(Files.readString(readOnlyTarget, StandardCharsets.UTF_8)).isEqualTo("keep-me");
            assertThat(realDir.resolve(bak3)).doesNotExist();
        } finally {
            Files.setAttribute(readOnlyTarget, "dos:readonly", false);
        }

        // 4. Missing target file is refused with FILE_CHANGED (exit 4)
        MetadataPreservingReplacer.Outcome missingOutcome = realReplacer.replace(
            TARGET, new WindowsRemotePath(realDir.resolve("missing.txt").toString()), tmp3, ".opermand-bak-eeeeeeeeeeeeeeee", TransferLimits.defaults());
        assertThat(missingOutcome).isEqualTo(new MetadataPreservingReplacer.Refused(TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None()));

        // 5. Defensive PowerShell syntax/ADS/traversal guards must map to UNSAFE_PATH (exit 3), not FILE_CHANGED (exit 4)
        MetadataPreservingReplacer.Outcome badTempPattern = realReplacer.replace(
            TARGET, new WindowsRemotePath(targetFile.toString()), "not-opermand-temp.txt", ".opermand-bak-ffffffffffffffff", TransferLimits.defaults());
        assertThat(badTempPattern).isEqualTo(new MetadataPreservingReplacer.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None()));

        // 6. Extracted TakeOwnership catch block skips only UnauthorizedAccessException / PrivilegeNotHeldException and exits 6 otherwise
        RecordingExecutor capture = new RecordingExecutor(ExecutionOutcome.exited(0, List.of()));
        newReplacer(capture).replace(TARGET, new WindowsRemotePath(targetFile.toString()), TEMP_NAME, BACKUP_NAME, TransferLimits.defaults());
        String takeOwnershipClause = extractTakeOwnershipStatement(capture.stdins.getFirst());
        String unexpectedOut = runLocalPowerShellExpectExit(
            takeOwnershipClause.replaceFirst("try\\{.*?\\}catch", "try{throw [InvalidOperationException]::new('boom')}catch") + ";exit 0", 6);
        assertThat(unexpectedOut).isNotNull();
        runLocalPowerShellExpectExit(
            takeOwnershipClause.replaceFirst("try\\{.*?\\}catch", "try{throw [Security.AccessControl.PrivilegeNotHeldException]::new('SeTakeOwnershipPrivilege')}catch") + ";exit 0", 0);
        runLocalPowerShellExpectExit(
            takeOwnershipClause.replaceFirst("try\\{.*?\\}catch", "try{throw [UnauthorizedAccessException]::new('denied')}catch") + ";exit 0", 0);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1016")
    @Test
    @DisplayName("TakeOwnership grant catches only UnauthorizedAccessException and PrivilegeNotHeldException and fails closed with exit 6 otherwise")
    void takeOwnershipCatchNarrowsExceptionsAndFailsClosed() {
        RecordingExecutor executor = new RecordingExecutor(ExecutionOutcome.exited(0, List.of()));
        WindowsMetadataPreservingReplacer replacer = newReplacer(executor);

        replacer.replace(TARGET, PATH, TEMP_NAME, BACKUP_NAME, TransferLimits.defaults());

        String statement = extractTakeOwnershipStatement(executor.stdins.getFirst());
        assertThat(statement)
            .contains("catch [UnauthorizedAccessException],[Security.AccessControl.PrivilegeNotHeldException]")
            .contains("catch{exit 6}")
            .doesNotContain("catch{}");
    }

    private static String extractTakeOwnershipStatement(String script) {
        String prefix = "try{$fi=New-Object IO.FileInfo($src);";
        int start = script.indexOf(prefix);
        assertThat(start).as("Missing TakeOwnership try block in script: %s", script).isNotNegative();
        int replaceIdx = script.indexOf("try{[IO.File]::Replace", start);
        assertThat(replaceIdx).as("Missing File.Replace statement after TakeOwnership block in script: %s", script).isGreaterThan(start);
        String statement = script.substring(start, replaceIdx).stripTrailing();
        return statement.endsWith(";") ? statement.substring(0, statement.length() - 1) : statement;
    }

    private static String runLocalPowerShellExpectExit(String script, int expectedExit) throws IOException, InterruptedException {
        String psExe = io.github.jaeseongs95.opermand.ssh.profile.TestFiles.resolveWindowsSystemExecutable(
            "System32", "WindowsPowerShell", "v1.0", "powershell.exe"
        );
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        io.github.jaeseongs95.opermand.ssh.profile.TestFiles.HelperProcessResult result =
            io.github.jaeseongs95.opermand.ssh.profile.TestFiles.runHelperProcess(
                new ProcessBuilder(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded),
                new byte[0],
                20
            );
        assertThat(result.finished()).as("Local PowerShell helper output: %s", result.output()).isTrue();
        assertThat(result.exitCode()).as("Local PowerShell helper exit value; output: %s", result.output()).isEqualTo(expectedExit);
        return result.output();
    }

    private static MetadataPreservingReplacer.Outcome replaceWith(ExecutionOutcome outcome) {
        return newReplacer(new RecordingExecutor(outcome)).replace(TARGET, PATH, TEMP_NAME, BACKUP_NAME, TransferLimits.defaults());
    }

    private static String runLocalPowerShell(String script) throws IOException, InterruptedException {
        String psExe = io.github.jaeseongs95.opermand.ssh.profile.TestFiles.resolveWindowsSystemExecutable(
            "System32", "WindowsPowerShell", "v1.0", "powershell.exe"
        );
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        io.github.jaeseongs95.opermand.ssh.profile.TestFiles.HelperProcessResult result =
            io.github.jaeseongs95.opermand.ssh.profile.TestFiles.runHelperProcess(
                new ProcessBuilder(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded),
                new byte[0],
                20
            );
        assertThat(result.finished()).as("Local PowerShell helper output: %s", result.output()).isTrue();
        assertThat(result.exitCode()).as("Local PowerShell helper exit value; output: %s", result.output()).isZero();
        return result.output();
    }

    private static String requiredLineValue(String stdout, String prefix) {
        return stdout.lines()
            .map(String::trim)
            .filter(line -> line.startsWith(prefix))
            .map(line -> line.substring(prefix.length()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("Missing line with prefix " + prefix + " in output: [" + stdout + "]"));
    }
}
