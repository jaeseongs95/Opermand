package io.github.jaeseongs95.opermand.ssh.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.app.remote.CommandKind;
import io.github.jaeseongs95.opermand.app.remote.ElevationPlan;
import io.github.jaeseongs95.opermand.app.remote.ExecReply;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding;
import io.github.jaeseongs95.opermand.app.remote.PermissionSupport;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.SourceArguments;
import io.github.jaeseongs95.opermand.app.remote.UnsupportedReason;
import io.github.jaeseongs95.opermand.app.remote.WorkingDirectory;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.domain.classify.CommandClass;
import io.github.jaeseongs95.opermand.domain.classify.CommandClassification;
import io.github.jaeseongs95.opermand.domain.classify.CommandClassifier;
import io.github.jaeseongs95.opermand.domain.command.CommandNames;
import io.github.jaeseongs95.opermand.domain.command.LinuxPolicyName;
import io.github.jaeseongs95.opermand.domain.command.SourceContract;
import io.github.jaeseongs95.opermand.domain.command.TargetRule;
import io.github.jaeseongs95.opermand.domain.command.WindowsPolicyName;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetConnection;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.path.PathSyntax;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.SourceRuntime;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.target.WindowsPythonExecutable;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** The two target platforms (S3-TP-01 to S3-TP-03, S3-TP-08, S3-EL-04, S3-SF-11): what they answer, with no operating-system test in the shared code. */
@VeridgerKind("UNIT")
class TargetPlatformsTest {

    private final PlatformFixtures fixtures = new PlatformFixtures();
    private final AtomicInteger classifierCalls = new AtomicInteger();
    private final CommandClassifier classifier = _ -> {
        classifierCalls.incrementAndGet();
        return CommandClassification.of(CommandClass.DESTRUCTIVE);
    };
    private final RemoteScripts scripts = new RemoteScripts();
    private final PythonSourceReceiver receiver = new PythonSourceReceiver(scripts, new Sha256Digester(), new tools.jackson.databind.json.JsonMapper());
    private final LinuxTargetPlatform linux = new LinuxTargetPlatform(classifier, new PosixCommandLineGrammar(), receiver);
    private final WindowsTargetPlatform windows = new WindowsTargetPlatform(new WindowsCommandLineGrammar(), new WindowsCommandWrapper(scripts), receiver);

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4192")
    @Test
    @DisplayName("S3-TP-01 the registry takes one platform per system, and a missing or a doubled one stops the start")
    void registry() {
        TargetPlatformRegistry registry = new TargetPlatformRegistry(List.of(linux, windows));

        assertThat(registry.platformOf(TargetOs.LINUX)).isSameAs(linux);
        assertThat(registry.platformOf(TargetOs.WINDOWS)).isSameAs(windows);
        assertThatThrownBy(() -> new TargetPlatformRegistry(List.of(linux))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new TargetPlatformRegistry(List.of(linux, windows, linux))).isInstanceOf(IllegalStateException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4193")
    @Test
    @DisplayName("S3-TP-02 each platform answers its own system and path syntax")
    void pathSyntax() {
        assertThat(linux.os()).isEqualTo(TargetOs.LINUX);
        assertThat(windows.os()).isEqualTo(TargetOs.WINDOWS);
        assertThat(linux.pathSyntax()).isEqualTo(PathSyntax.POSIX);
        assertThat(windows.pathSyntax()).isEqualTo(PathSyntax.WINDOWS);
        assertThat(linux.pathSyntax().path("/srv/a.bin")).isInstanceOf(PosixRemotePath.class);
        assertThat(windows.pathSyntax().path("C:\\srv\\a.bin")).isInstanceOf(WindowsRemotePath.class);
        assertThatThrownBy(() -> windows.pathSyntax().path("/srv/a.bin")).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4194")
    @Test
    @DisplayName("S3-TP-03 a Windows target runs sources only with a configured Python; a Linux target always does")
    void capabilities() {
        assertThat(windows.capabilities(fixtures.target(TargetOs.WINDOWS, false)).pythonSource()).isFalse();
        assertThat(windows.capabilities(fixtures.target(TargetOs.WINDOWS, true)).pythonSource()).isTrue();
        assertThat(linux.capabilities(fixtures.target(TargetOs.LINUX, false)).pythonSource()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4195")
    @Test
    @DisplayName("S3-TP-08 Windows: only the two module-qualified cmdlets without arguments are read-only, everything else safe, and the POSIX classifier is not asked")
    void windowsClassification() {
        for (String readOnly : List.of("Microsoft.PowerShell.Utility\\Get-Date", "Microsoft.PowerShell.Management\\Get-Location", "  microsoft.powershell.utility\\get-date  ")) {
            assertThat(windows.classify(new CommandText(readOnly)).commandClass()).as(readOnly).isEqualTo(CommandClass.READ_ONLY);
        }
        for (String safe : List.of("Get-Date", "Get-Location", "hostname", "ls", "Microsoft.PowerShell.Utility\\Get-Date -Format o", "Microsoft.PowerShell.Utility\\Get-Date; Remove-Item x",
            "Microsoft.PowerShell.Management\\Get-Location | Set-Content x", "& { Get-Date }", "Microsoft.PowerShell.Utility\\Get-Date\nid")) {
            assertThat(windows.classify(new CommandText(safe)).commandClass()).as(safe).isEqualTo(CommandClass.SAFE);
        }
        assertThat(classifierCalls.get()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4196")
    @Test
    @DisplayName("S3-TP-08 Linux hands the line to the classifier it was given")
    void linuxClassificationDelegates() {
        CommandClassification result = linux.classify(new CommandText("rm -rf /tmp/x"));

        assertThat(result.commandClass()).isEqualTo(CommandClass.DESTRUCTIVE);
        assertThat(classifierCalls.get()).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4197")
    @Test
    @DisplayName("S3-TP-07 each platform names the grammar of its own system")
    void grammars() {
        assertThat(linux.commandLineGrammar().platform()).isEqualTo(TargetOs.LINUX);
        assertThat(windows.commandLineGrammar().platform()).isEqualTo(TargetOs.WINDOWS);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4198")
    @Test
    @DisplayName("S3-TP-04 a Linux command goes to the shell as it is, behind a change into the working directory when there is one; the directory is one quoted word")
    void linuxCommand() {
        PreparedCommand plain = linux.prepareCommand(new CommandText("ls -la"), new WorkingDirectory.Default());
        PreparedCommand inDirectory = linux.prepareCommand(new CommandText("ls -la"), new WorkingDirectory.At(new PosixRemotePath("/srv/it's here")));

        assertThat(plain.commandLine()).isEqualTo("ls -la");
        assertThat(plain.kind()).isEqualTo(CommandKind.COMMAND);
        assertThat(plain.stdin().length()).isZero();
        assertThat(inDirectory.commandLine()).isEqualTo("cd '/srv/it'\\''s here' && ls -la");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4199")
    @Test
    @DisplayName("S3-TP-04 a Windows command is wrapped for PowerShell: the command line is one encoded line and the owner's text travels as standard input")
    void windowsCommand() {
        PreparedCommand prepared = windows.prepareCommand(new CommandText("whoami.exe"), new WorkingDirectory.Default());

        assertThat(prepared.commandLine()).startsWith("powershell.exe -NoLogo -NoProfile -NonInteractive").contains("-EncodedCommand").hasSizeLessThanOrEqualTo(8000);
        assertThat(prepared.commandLine()).doesNotContain("whoami");
        assertThat(new String(prepared.stdin().bytes(), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("whoami.exe");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4200")
    @Test
    @DisplayName("S3-TP-06 Linux and Windows prepareSource dispatch by SourceRuntime and Elevation, refusing mismatched runtimes")
    void sources() {
        SourceText source = new SourceText("print('ok')\n");
        SourceRuntime posixDefault = new SourceRuntime.Posix(PosixPythonExecutable.DEFAULT);
        SourceRuntime posixCustom = new SourceRuntime.Posix(new PosixPythonExecutable("/usr/local/bin/python3.12"));
        SourceRuntime winPython = new SourceRuntime.WindowsPython(new WindowsPythonExecutable("C:\\Python312\\python.exe"));

        PreparedCommand inRoot = linux.prepareSource(source, SourceArguments.none(), new WorkingDirectory.Default(), posixDefault, Elevation.NONE);
        PreparedCommand inDirectory = linux.prepareSource(source, SourceArguments.none(), new WorkingDirectory.At(new PosixRemotePath("/srv/work")), posixCustom, Elevation.SUDO);

        assertThat(inRoot.kind()).isEqualTo(CommandKind.SOURCE);
        assertThat(inRoot.commandLine()).contains("'/usr/bin/python3'");
        assertThat(inRoot.commandLine()).endsWith(" '/'").doesNotContain("'/srv/work'");
        assertThat(inDirectory.commandLine()).startsWith("'sudo' '-n' '--' '/usr/local/bin/python3.12'").contains("'/srv/work'");
        assertThat(new String(inRoot.stdin().bytes(), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("print('ok')\n");

        PreparedCommand winDefault = windows.prepareSource(source, SourceArguments.none(), new WorkingDirectory.Default(), winPython, Elevation.NONE);
        PreparedCommand winWork = windows.prepareSource(source, SourceArguments.none(), new WorkingDirectory.At(new WindowsRemotePath("C:\\work")), winPython, Elevation.SUDO);
        PreparedCommand winDriveRoot = windows.prepareSource(source, SourceArguments.none(), new WorkingDirectory.DriveRoot(new WindowsDirectory("D:\\")), winPython, Elevation.NONE);
        assertThat(winDefault.kind()).isEqualTo(CommandKind.SOURCE);
        assertThat(winDefault.commandLine()).startsWith("powershell.exe ");
        assertThat(new String(winWork.stdin().bytes(), java.nio.charset.StandardCharsets.UTF_8)).contains("\"cwd\":\"C:\\\\work\"").contains("\"elevate\":true");
        assertThat(new String(winDriveRoot.stdin().bytes(), java.nio.charset.StandardCharsets.UTF_8)).contains("\"cwd\":\"D:\\\\\"");

        assertThatThrownBy(() -> windows.prepareSource(source, SourceArguments.none(), new WorkingDirectory.Default(), posixDefault, Elevation.NONE))
            .isInstanceOfSatisfying(RequestRefusedException.class, refused -> assertThat(refused.code()).isEqualTo(RequestErrorCode.TARGET_CAPABILITY_UNSUPPORTED));
        assertThatThrownBy(() -> linux.prepareSource(source, SourceArguments.none(), new WorkingDirectory.Default(), winPython, Elevation.NONE))
            .isInstanceOfSatisfying(RequestRefusedException.class, refused -> assertThat(refused.code()).isEqualTo(RequestErrorCode.TARGET_CAPABILITY_UNSUPPORTED));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4201")
    @Test
    @DisplayName("S3-SF-11 S3-EL-04 permissions, path policy and elevation are values of the platform: Linux sets modes and uses sudo -n, Windows cannot chmod, has a root rule and checks the administrator")
    void filesAndElevation() {
        assertThat(linux.permissionSupport()).isEqualTo(new PermissionSupport.Supported());
        assertThat(windows.permissionSupport()).isEqualTo(new PermissionSupport.Unsupported(UnsupportedReason.WINDOWS_SFTP_CHMOD));
        assertThat(linux.pathPolicy(fixtures.target(TargetOs.LINUX, false))).isEqualTo(new PathPolicyBinding.RootPolicy(PathSyntax.POSIX));
        assertThat(windows.pathPolicy(fixtures.target(TargetOs.WINDOWS, false))).isEqualTo(new PathPolicyBinding.RootPolicy(PathSyntax.WINDOWS));
        assertThat(linux.elevationPlan()).isInstanceOf(ElevationPlan.SudoNonInteractive.class);
        assertThat(((ElevationPlan.SudoNonInteractive) linux.elevationPlan()).probe().commandLine()).isEqualTo("sudo -n true");
        assertThat(windows.elevationPlan()).isInstanceOf(ElevationPlan.WindowsAdministratorCheck.class);
        String probe = ((ElevationPlan.WindowsAdministratorCheck) windows.elevationPlan()).probe().commandLine();
        assertThat(probe).startsWith("powershell.exe ").hasSizeLessThanOrEqualTo(8000);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4202")
    @Test
    @DisplayName("both platforms await the reply to the exec request for now; the Windows answer may change with the real-server tests (S3-RW-01)")
    void execReply() {
        assertThat(linux.execReply()).isEqualTo(ExecReply.AWAITED);
        assertThat(windows.execReply()).isEqualTo(ExecReply.AWAITED);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4203")
    @Test
    @DisplayName("D5 a Windows target reads a denied name as the last path segment in lower case; a Linux target finds a denied name among the words of the line")
    void deniesName() {
        TargetRule windowsRule = new TargetRule(new TargetId("win"), TargetConnection.of("a".repeat(64)), new ProfileAlias("writer"), TargetOs.WINDOWS, CommandNames.none(),
            new CommandNames(List.of(new WindowsPolicyName("Microsoft.PowerShell.Management\\Remove-Item"))), Toggle.OFF, Toggle.OFF, Toggle.OFF, Toggle.OFF,
            SourceContract.NONE);
        assertThat(windows.deniesName(windowsRule, new CommandText("remove-item C:\\x"))).isTrue();
        assertThat(windows.deniesName(windowsRule, new CommandText("REMOVE-ITEM C:\\x"))).isTrue();
        assertThat(windows.deniesName(windowsRule, new CommandText("Re`move-I`tem C:\\x"))).isTrue();
        assertThat(windows.deniesName(windowsRule, new CommandText("remove" + (char) 0x2019 + "-item C:\\x"))).isTrue();
        assertThat(windows.deniesName(windowsRule, new CommandText("Get-Date"))).isFalse();
        TargetRule linuxRule = new TargetRule(new TargetId("lin"), TargetConnection.of("a".repeat(64)), new ProfileAlias("writer"), TargetOs.LINUX, CommandNames.none(),
            new CommandNames(List.of(new LinuxPolicyName("rm"))), Toggle.OFF, Toggle.OFF, Toggle.OFF, Toggle.OFF, SourceContract.NONE);
        assertThat(linux.deniesName(linuxRule, new CommandText("sudo /bin/rm /tmp/x"))).isTrue();
        assertThat(linux.deniesName(linuxRule, new CommandText("r'm' /tmp/x"))).isTrue();
        assertThat(linux.deniesName(linuxRule, new CommandText("r\\m /tmp/x"))).isTrue();
        assertThat(linux.deniesName(linuxRule, new CommandText("ls /tmp"))).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4204")
    @Test
    @DisplayName("WindowsTargetPlatform stopPolicy accepts every valid executionTag length across command and source preparations")
    void windowsStopPolicyHandlesBoundaryExecutionTagLengths() {
        SourceRuntime winPython = new SourceRuntime.WindowsPython(new WindowsPythonExecutable("C:\\Python312\\python.exe"));
        for (int len : new int[] {8, 78, 79, 128}) {
            String tag = "k".repeat(len);
            PreparedCommand cmd = windows.prepareCommand(new CommandText("whoami.exe"), new WorkingDirectory.Default(), tag);
            assertThat(windows.stopPolicy(cmd, tag))
                .as("command tag length %d", len)
                .isInstanceOf(io.github.jaeseongs95.opermand.app.remote.RemoteStopPolicy.ProcessTreeKill.class);

            PreparedCommand src = windows.prepareSource(new SourceText("print('ok')\n"), SourceArguments.none(),
                new WorkingDirectory.Default(), winPython, Elevation.NONE, tag);
            assertThat(windows.stopPolicy(src, tag))
                .as("source tag length %d", len)
                .isInstanceOf(io.github.jaeseongs95.opermand.app.remote.RemoteStopPolicy.ProcessTreeKill.class);
        }
        PreparedCommand untagged = windows.prepareCommand(new CommandText("whoami.exe"), new WorkingDirectory.Default());
        assertThat(windows.stopPolicy(untagged, "k".repeat(128)))
            .isInstanceOf(io.github.jaeseongs95.opermand.app.remote.RemoteStopPolicy.None.class);
    }
}
