package io.github.jaeseongs95.opermand.ssh.platform;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionReport;
import io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline;
import io.github.jaeseongs95.opermand.app.remote.OutputSink;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecution;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecutor;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.ssh.sftp.HiddenLinkProbe;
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

/**
 * The probe for the links that a Windows SFTP server does not show (S3-RW-04): what it sends and how it reads the end of the command. What the command does on a real
 * Windows server is shown by the real-server test; here the executor is a plain class that ends the command as the test says and keeps what it was sent.
 */
@VeridgerKind("SEC")
class WindowsReparseProbeTest {

    private static final RemoteTarget TARGET = new RemoteTarget(new TargetId("windows"), TargetRevision.of("a".repeat(64)), new ProfileAlias("writer"), AccessMode.READ_WRITE);
    private static final WindowsRemotePath PATH = new WindowsRemotePath("C:\\work\\linkdir\\x.bin");

    /** Ends every command the way the test says; keeps the standard input and the command line of each. */
    private static final class Executor implements RemoteExecutor {
        private final ExecutionOutcome outcome;
        private final List<String> stdins = new ArrayList<>();
        private final List<String> commandLines = new ArrayList<>();

        Executor(ExecutionOutcome outcome) {
            this.outcome = outcome;
        }

        @Override
        public ExecutionReport run(RemoteExecution request, OutputSink sink, ExecutionControl control) {
            stdins.add(new String(request.command().stdin().bytes(), StandardCharsets.UTF_8));
            commandLines.add(request.command().commandLine());
            return new ExecutionReport(outcome, ExecutionTimeline.empty());
        }
    }

    private static HiddenLinkProbe.Verdict check(Executor executor) {
        WindowsReparseProbe probe = new WindowsReparseProbe(new WindowsCommandWrapper(new RemoteScripts()), executor);
        return probe.check(TARGET, PATH, TransferLimits.defaults(), new ExecutionControl(new CancelSource(), () -> { }));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0785")
    @Test
    @DisplayName("S3-RW-04 only a Windows path is looked at")
    void appliesToWindowsPathsOnly() {
        WindowsReparseProbe probe = new WindowsReparseProbe(new WindowsCommandWrapper(new RemoteScripts()), new Executor(ExecutionOutcome.exited(0, List.of())));

        assertThat(probe.applies(PATH)).isTrue();
        assertThat(probe.applies(new PosixRemotePath("/home/user/x.bin"))).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0786")
    @Test
    @DisplayName("S3-RW-04 the path travels as base64 inside the script and never as text; the command line is the fixed PowerShell line, sent once")
    void pathIsData() {
        Executor executor = new Executor(ExecutionOutcome.exited(0, List.of()));

        check(executor);

        assertThat(executor.stdins).hasSize(1);
        String script = executor.stdins.getFirst();
        assertThat(script).contains(Base64.getEncoder().encodeToString(PATH.value().getBytes(StandardCharsets.UTF_8)));
        assertThat(script).doesNotContain("linkdir").doesNotContain("x.bin");
        assertThat(script).contains("ReparsePoint").contains("GetAttributes");
        assertThat(executor.commandLines.getFirst()).doesNotContain("linkdir");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0787")
    @Test
    @DisplayName("S3-RW-04 the end of the command is the answer: 0 clear, 3 linked, any other code is not an answer")
    void exitCodes() {
        assertThat(check(new Executor(ExecutionOutcome.exited(0, List.of())))).isEqualTo(new HiddenLinkProbe.Clear());
        assertThat(check(new Executor(ExecutionOutcome.exited(3, List.of())))).isEqualTo(new HiddenLinkProbe.Linked());
        assertThat(check(new Executor(ExecutionOutcome.exited(1, List.of())))).isEqualTo(new HiddenLinkProbe.Unverified());
        assertThat(check(new Executor(ExecutionOutcome.exited(255, List.of())))).isEqualTo(new HiddenLinkProbe.Unverified());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0788")
    @Test
    @DisplayName("S3-RW-04 the exit code of a component that could not be looked at (access denied, I/O error) is not Clear and not Linked: it is Unverified")
    void unreadableComponentIsUnverified() {
        assertThat(check(new Executor(ExecutionOutcome.exited(4, List.of())))).isEqualTo(new HiddenLinkProbe.Unverified());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0789")
    @Test
    @DisplayName("S3-RW-04 the script stops the walk with 0 only for a component that is not there, never for any error; every other error ends with 4; a path without a drive form ends with 4")
    void scriptFailsClosed() {
        Executor executor = new Executor(ExecutionOutcome.exited(0, List.of()));

        check(executor);

        String script = executor.stdins.getFirst();
        assertThat(script).as("no catch that stops the walk for every exception").doesNotContain("catch{break}").doesNotContain("catch {break}");
        assertThat(script).contains("catch [IO.FileNotFoundException],[IO.DirectoryNotFoundException]{break}");
        assertThat(script.split("break", -1)).as("one break in the whole script").hasSize(2);
        assertThat(script).contains("catch{exit 4}");
        assertThat(script).contains("-notmatch '^[A-Za-z]:\\\\.'){exit 4}");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0790")
    @Test
    @DisplayName("S3-RW-04 a command that did not start or whose end was not seen is NotRun with the reason, never Clear")
    void commandThatDidNotEnd() {
        assertThat(check(new Executor(ExecutionOutcome.notDispatched(ExecutionReason.CHANNEL_OPEN_FAILED, List.of()))))
            .isEqualTo(new HiddenLinkProbe.NotRun(TransferFailureCause.CHANNEL_OPEN_FAILED));
        ExecutionFailure lost = new ExecutionFailure.Classified(ExecutionStage.SSH_EXECUTION, ExecutionErrorCode.SSH_EXECUTION_FAILED, RemoteOutcome.UNKNOWN);
        assertThat(check(new Executor(ExecutionOutcome.transportLost(lost, List.of())))).isEqualTo(new HiddenLinkProbe.NotRun(TransferFailureCause.TRANSPORT_LOST));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0791")
    @Test
    @Tag("windows-only")
    @DisplayName("Real WindowsReparseProbe PowerShell execution detects NTFS directory junction as Linked and regular directory as Clear")
    void realPowerShellProbeDetectsNtfsJunction(@TempDir Path tempDir) throws IOException, InterruptedException {
        Path realDir = Files.createDirectory(tempDir.resolve("realdir"));
        Path normalFile = Files.writeString(realDir.resolve("normal.txt"), "ok", StandardCharsets.UTF_8);
        Path junctionDir = tempDir.resolve("junctiondir");
        io.github.jaeseongs95.opermand.ssh.profile.TestFiles.createNtfsJunction(junctionDir, realDir);
        try {
            WindowsReparseProbe realProbe = new WindowsReparseProbe(new WindowsCommandWrapper(new RemoteScripts()), localPowerShellExecutor());
            ExecutionControl control = new ExecutionControl(new CancelSource(), () -> { });

            assertThat(realProbe.check(TARGET, new WindowsRemotePath(junctionDir.resolve("x.bin").toString()), TransferLimits.defaults(), control))
                .isEqualTo(new HiddenLinkProbe.Linked());
            assertThat(realProbe.check(TARGET, new WindowsRemotePath(normalFile.toString()), TransferLimits.defaults(), control))
                .isEqualTo(new HiddenLinkProbe.Clear());
        } finally {
            Files.deleteIfExists(junctionDir);
        }
    }

    private static RemoteExecutor localPowerShellExecutor() {
        String psExe = io.github.jaeseongs95.opermand.ssh.profile.TestFiles.resolveWindowsSystemExecutable(
            "System32", "WindowsPowerShell", "v1.0", "powershell.exe"
        );
        return (request, _, _) -> {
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
                assertThat(result.finished()).as("WindowsReparseProbe helper output: %s", result.output()).isTrue();
                return new ExecutionReport(ExecutionOutcome.exited(result.exitCode(), List.of()), ExecutionTimeline.empty());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted executing local WindowsReparseProbe script", e);
            } catch (IOException e) {
                throw new AssertionError("Failed executing local WindowsReparseProbe script", e);
            }
        };
    }
}
