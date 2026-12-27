package io.github.jaeseongs95.opermand.ssh.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.CommandKind;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionReport;
import io.github.jaeseongs95.opermand.app.remote.ExecutionTimeline;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecutor;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.SourceArguments;
import io.github.jaeseongs95.opermand.app.remote.StdinBytes;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.remote.WorkingDirectory;
import io.github.jaeseongs95.opermand.domain.command.CommandLineAnalysis;
import io.github.jaeseongs95.opermand.domain.command.Completeness;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.target.WindowsPythonExecutable;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import io.github.jaeseongs95.opermand.ssh.sftp.HiddenLinkProbe;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

@VeridgerKind("SEC")
class PlatformBoundaryTest {

    private final PosixCommandLineGrammar posixGrammar = new PosixCommandLineGrammar();
    private final WindowsCommandLineGrammar windowsGrammar = new WindowsCommandLineGrammar();
    private final RemoteScripts scripts = new RemoteScripts();
    private final Sha256Digester digester = new Sha256Digester();
    private final PythonSourceReceiver receiver = new PythonSourceReceiver(scripts, digester, new tools.jackson.databind.json.JsonMapper());
    private final WindowsCommandWrapper wrapper = new WindowsCommandWrapper(scripts);

    private CommandLineAnalysis posix(String command) {
        return posixGrammar.analyze(new CommandText(command));
    }

    private CommandLineAnalysis windows(String command) {
        return windowsGrammar.analyze(new CommandText(command));
    }

    // ---- PosixCommandLineGrammar ----

    @VeridgerCase("SSH_PORTAL-TC-SEC-0658")
    @ParameterizedTest
    @ValueSource(strings = {
        "doas -$X id",
        "pkexec -$X id",
        "env -$X id",
        "timeout -$X 5 id",
        "nice -$X id",
        "ionice -$X id",
        "stdbuf -$X id",
        "setsid -$X id",
        "command -$X id",
        "exec -$X id",
        "sudo -$X id"
    })
    @DisplayName("POSIX wrappers reject dynamic flags as incomplete")
    void posixWrappersRejectDynamicFlags(String line) {
        CommandLineAnalysis analysis = posix(line);
        assertThat(analysis.isComplete()).isFalse();
        assertThat(analysis.names()).isNotEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0659")
    @Test
    @DisplayName("POSIX wrapper privilege scanning recognizes every delimiter around embedded privilege wrappers")
    void posixWrapperDelimiterScanningDetectsEmbeddedPrivilegeWrappers() {
        List<String> lines = List.of(
            "xargs 'a;sudo'",
            "xargs 'a&doas'",
            "xargs 'a|pkexec'",
            "xargs '(su)'",
            "xargs '<runuser>'",
            "xargs \"'sudo'\"",
            "xargs '`sudo`'",
            "xargs '\"sudo\"'",
            "doas -$X sudo",
            "pkexec -$X doas",
            "(sudo id)",
            "cat <<EOF; sudo id",
            "echo $'x'; sudo id",
            "cat <(sudo id)",
            "echo `sudo id",
            "echo 'sudo id",
            "echo ok\nsudo id"
        );
        for (String line : lines) {
            CommandLineAnalysis analysis = posix(line);
            assertThat(analysis.isComplete()).as(line).isFalse();
            assertThat(analysis.usesSudo()).as(line).isTrue();
        }
        CommandLineAnalysis parsedArgThenIncomplete = posix("echo 'sudo'; (id)");
        assertThat(parsedArgThenIncomplete.isComplete()).isFalse();
        assertThat(parsedArgThenIncomplete.usesSudo()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0660")
    @Test
    @DisplayName("POSIX prefix wrapper option tables cover valid plain, value, combined, and missing operand forms")
    void posixPrefixWrapperOptionsAndMissingOperands() {
        assertThat(posix("timeout --foreground -v --preserve-status --kill-after=2 --signal=TERM 10 ls").isComplete()).isTrue();
        assertThat(posix("timeout -- 5 ls").names()).containsExactly("timeout", "ls");
        assertThat(posix("timeout -k 2 -s 9 10 ls").isComplete()).isTrue();
        assertThat(posix("timeout -k").isComplete()).isFalse();
        assertThat(posix("timeout -k $T 5 ls").isComplete()).isFalse();
        assertThat(posix("timeout 5").isComplete()).isFalse();
        assertThat(posix("timeout $T ls").isComplete()).isFalse();
        assertThat(posix("timeout -z 5 ls").isComplete()).isFalse();

        assertThat(posix("nice -10 ls").isComplete()).isTrue();
        assertThat(posix("nice --adjustment=5 ls").isComplete()).isTrue();
        assertThat(posix("nice --adjustment 5 ls").isComplete()).isTrue();
        assertThat(posix("nice -- ls").isComplete()).isTrue();
        assertThat(posix("nice").isComplete()).isTrue();
        assertThat(posix("nice -n").isComplete()).isFalse();
        assertThat(posix("nice --adjustment $N ls").isComplete()).isFalse();
        assertThat(posix("nice -z ls").isComplete()).isFalse();

        assertThat(posix("ionice -t --ignore --class=2 --classdata=3 ls").isComplete()).isTrue();
        assertThat(posix("ionice -c 2 -n 3 ls").isComplete()).isTrue();
        assertThat(posix("ionice -p 1234").isComplete()).isTrue();
        assertThat(posix("ionice -- ls").isComplete()).isTrue();
        assertThat(posix("ionice").isComplete()).isTrue();
        assertThat(posix("ionice -c").isComplete()).isFalse();
        assertThat(posix("ionice -c $C ls").isComplete()).isFalse();
        assertThat(posix("ionice -p").isComplete()).isFalse();
        assertThat(posix("ionice -p $P").isComplete()).isFalse();
        assertThat(posix("ionice -z ls").isComplete()).isFalse();

        assertThat(posix("stdbuf -oL -i0 -e4K --input=L --output=0 --error=L ls").isComplete()).isTrue();
        assertThat(posix("stdbuf -o L -- ls").isComplete()).isTrue();
        assertThat(posix("stdbuf -o").isComplete()).isFalse();
        assertThat(posix("stdbuf -o $M ls").isComplete()).isFalse();
        assertThat(posix("stdbuf -z ls").isComplete()).isFalse();
        assertThat(posix("stdbuf").isComplete()).isFalse();

        assertThat(posix("setsid -c -f -w --wait --fork --ctty ls").isComplete()).isTrue();
        assertThat(posix("setsid -- ls").isComplete()).isTrue();
        assertThat(posix("setsid -z ls").isComplete()).isFalse();
        assertThat(posix("setsid").isComplete()).isFalse();

        assertThat(posix("nohup -- ls").isComplete()).isTrue();
        assertThat(posix("nohup").isComplete()).isFalse();

        assertThat(posix("builtin -- echo hi").isComplete()).isTrue();
        assertThat(posix("builtin echo hi").isComplete()).isTrue();
        assertThat(posix("builtin").isComplete()).isFalse();
        assertThat(posix("builtin --").isComplete()).isFalse();

        assertThat(posix("command -p -- ls").isComplete()).isTrue();
        assertThat(posix("command -v ls").isComplete()).isTrue();
        assertThat(posix("command -V ls").isComplete()).isTrue();
        assertThat(posix("command -pv ls").isComplete()).isTrue();
        assertThat(posix("command -pV ls").isComplete()).isTrue();
        assertThat(posix("command -z ls").isComplete()).isFalse();
        assertThat(posix("command").isComplete()).isFalse();

        assertThat(posix("exec -c -l -a custom -- ls").isComplete()).isTrue();
        assertThat(posix("exec -a").isComplete()).isFalse();
        assertThat(posix("exec -a $NAME ls").isComplete()).isFalse();
        assertThat(posix("exec -z ls").isComplete()).isFalse();
        assertThat(posix("exec").isComplete()).isFalse();

        assertThat(posix("env -i --unset=FOO --chdir=/tmp - ls").isComplete()).isTrue();
        assertThat(posix("env -u FOO -C /tmp -- ls").isComplete()).isTrue();
        assertThat(posix("env -u").isComplete()).isFalse();
        assertThat(posix("env -u $VAR ls").isComplete()).isFalse();
        assertThat(posix("env -S 'ls'").isComplete()).isFalse();
        assertThat(posix("env").isComplete()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0661")
    @Test
    @DisplayName("POSIX find, tar, sed, awk, and utility flag rules cover safe and unsafe edge cases")
    void posixUtilityDangerousFlagRules() {
        // find -exec edge cases: dynamic, path, reserved word, and no following word
        assertThat(posix("find /tmp -exec $CMD {} +").isComplete()).isFalse();
        assertThat(posix("find /tmp -exec /usr/bin/rm {} +").isComplete()).isFalse();
        assertThat(posix("find /tmp -exec if {} +").isComplete()).isFalse();
        assertThat(posix("find /tmp -exec").isComplete()).isFalse();
        assertThat(posix("find /tmp -exec sh -c 'sudo id' ';'").usesSudo()).isTrue();
        assertThat(posix("find /tmp -delete").isComplete()).isFalse();

        // tar clustered non-dash first operand for each mutating/filter letter and safe listing
        for (String mode : List.of("If", "xf", "cf", "rf", "uf", "Af")) {
            assertThat(posix("tar " + mode + " archive.tar").isComplete()).as("tar " + mode).isFalse();
        }
        assertThat(posix("tar tf archive.tar").isComplete()).isTrue();
        assertThat(posix("tar").isComplete()).isTrue();

        // sed flags: --expression with and without value, single dash, short -i/-I/-f/-e/-l forms
        assertThat(posix("sed --expression 's/a/b/g' file").isComplete()).isTrue();
        assertThat(posix("sed --expression 's/a/b/e' file").isComplete()).isFalse();
        assertThat(posix("sed --expression").isComplete()).isTrue();
        assertThat(posix("sed --expression='s/a/b/w out' file").isComplete()).isFalse();
        assertThat(posix("sed - file").isComplete()).isTrue();
        assertThat(posix("sed -- 's/a/b/g' file").isComplete()).isTrue();
        assertThat(posix("sed -I 's/a/b/' file").isComplete()).isFalse();
        assertThat(posix("sed -f script.sed file").isComplete()).isFalse();
        assertThat(posix("sed -f sudo file").usesSudo()).isTrue();
        assertThat(posix("sed -fscript.sed file").isComplete()).isFalse();
        assertThat(posix("sed -es/a/b/ file").isComplete()).isTrue();
        assertThat(posix("sed -e").isComplete()).isTrue();
        assertThat(posix("sed -l 80 'p' file").isComplete()).isTrue();
        assertThat(posix("sed -l80 'p' file").isComplete()).isTrue();
        assertThat(posix("sed -l").isComplete()).isFalse();
        assertThat(posix("sed -n '1,5p' file").isComplete()).isTrue();

        // sed script parser edge cases: addresses, modifiers, comments, s/y, brackets, escapes
        assertThat(posix("sed '1' file").isComplete()).isTrue();
        assertThat(posix("sed '; { 1,2!p; } # comment' file").isComplete()).isTrue();
        assertThat(posix("sed '1~2,+3$p' file").isComplete()).isTrue();
        assertThat(posix("sed '/foo/iImM p' file").isComplete()).isTrue();
        assertThat(posix("sed '\\:bar:iImM p' file").isComplete()).isTrue();
        assertThat(posix("sed '\\' file").isComplete()).isTrue();
        assertThat(posix("sed '/unterminated' file").isComplete()).isFalse();
        assertThat(posix("sed '\\:unterminated' file").isComplete()).isFalse();
        assertThat(posix("sed 's/a\\/b/c/g;p' file").isComplete()).isTrue();
        assertThat(posix("sed '{s/a/b/}' file").isComplete()).isTrue();
        assertThat(posix("sed 's/a/b/W out' file").isComplete()).isFalse();
        assertThat(posix("sed 's/a\\' file").isComplete()).isFalse();
        assertThat(posix("sed 's' file").isComplete()).isTrue();
        assertThat(posix("sed 'y/abc/def/' file").isComplete()).isTrue();
        assertThat(posix("sed 'y' file").isComplete()).isTrue();
        assertThat(posix("sed 'y/abc' file").isComplete()).isFalse();
        assertThat(posix("sed 'y/abc/def' file").isComplete()).isFalse();
        assertThat(posix("sed 's/[^]a[:alpha:][.ch.][=a=]]/x/' file").isComplete()).isTrue();
        assertThat(posix("sed 's/[[:alpha:/x/' file").isComplete()).isFalse();
        assertThat(posix("sed 's/[[.ch/x/' file").isComplete()).isFalse();
        assertThat(posix("sed 's/[[=a/x/' file").isComplete()).isFalse();
        assertThat(posix("sed 's/[unclosed/x/' file").isComplete()).isFalse();
        assertThat(posix("sed 's[a[b[' file").isComplete()).isTrue();
        assertThat(posix("sed 's/a[b/c/' file").isComplete()).isFalse();
        assertThat(posix("sed 'e sudo id' file").usesSudo()).isTrue();
        assertThat(posix("sed '{p}' file").isComplete()).isTrue();

        // awk short flags and unsafe directives
        assertThat(posix("awk -F: -v a=1 -- '{print $1}' file").isComplete()).isTrue();
        assertThat(posix("awk -b '{print $1}' file").isComplete()).isTrue();
        assertThat(posix("awk - '{print $1}'").isComplete()).isTrue();
        for (String flag : List.of("-f", "-i", "-E", "-l", "-o", "-p", "-W", "-d", "-D")) {
            assertThat(posix("awk " + flag + " x file").isComplete()).as("awk " + flag).isFalse();
        }
        for (String expr : List.of("@load x", "@include x", "system(\"id\")", "getline", "print > \"f\"", "print | \"cat\"")) {
            assertThat(posix("awk '" + expr + "' file").isComplete()).as("awk " + expr).isFalse();
        }
        assertThat(posix("awk '{system(\"sudo id\")}' file").usesSudo()).isTrue();

        // Attached short form and strict allowlist enforcement on curl and git
        assertThat(posix("curl -o/tmp/out https://example.com").isComplete()).isFalse();
        assertThat(posix("curl -s-x https://example.com").isComplete()).isFalse();
        assertThat(posix("curl -sLo /tmp/out https://example.com").isComplete()).isFalse();
        assertThat(posix("curl --max-time=5 --silent https://example.com").isComplete()).isTrue();
        assertThat(posix("sort -o/tmp/out file").isComplete()).isFalse();
        assertThat(posix("wget --timeout=5 --spider https://example.com").isComplete()).isTrue();
        assertThat(posix("rsync --dry-run src dst").isComplete()).isTrue();
        assertThat(posix("git log --format=oneline").isComplete()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0662")
    @Test
    @DisplayName("POSIX shell flags, quoting, escapes, backticks, and redirection spacing edge cases")
    void posixShellQuotingAndRedirectionEdgeCases() {
        assertThat(posix("sh \"\" -c ls").isComplete()).isTrue();
        assertThat(posix("sh -- -c ls").isComplete()).isTrue();
        assertThat(posix("sh +c ls").isComplete()).isFalse();
        assertThat(posix("sh -e -c").isComplete()).isFalse();
        assertThat(posix("sudo ".repeat(16) + "sh -c ls").isComplete()).isFalse();

        // Quotes and escapes
        assertThat(posix("echo \"a'b\" \"\\a\" \"\\$\" 'a`b'").isComplete()).isTrue();
        assertThat(posix("echo \"`pwd`\"").names()).containsExactly("pwd", "echo");

        // Redirections with spaces/tabs and doubled semicolon
        assertThat(posix("ls &>\t /tmp/out").isComplete()).isFalse();
        assertThat(posix("ls &>> /tmp/out").isComplete()).isFalse();
        assertThat(posix("ls &> /tmp/out").names()).containsExactly("ls");
        assertThat(posix("ls &>&2").isComplete()).isFalse();
        assertThat(posix("ls &>(id)").isComplete()).isFalse();
        assertThat(posix("ls >\t /tmp/out").isComplete()).isFalse();
        assertThat(posix("ls >| /tmp/out").isComplete()).isFalse();
        assertThat(posix("ls <> /tmp/out").isComplete()).isFalse();
        assertThat(posix("cat <\t /tmp/in").isComplete()).isTrue();
        assertThat(posix("ls ;; pwd").isComplete()).isFalse();
    }

    // ---- WindowsCommandLineGrammar ----

    @VeridgerCase("SSH_PORTAL-TC-SEC-0663")
    @Test
    @DisplayName("Windows grammar covers shell info flags, abbreviated unsafe flags, short flag clusters, and separators")
    void windowsGrammarBoundaryCases() {
        assertThat(windows("powershell.exe -?").isComplete()).isTrue();
        assertThat(windows("powershell.exe -Command Get-Date").isComplete()).isFalse();
        assertThat(windows("git.exe -o/tmp/out status").isComplete()).isFalse();
        assertThat(windows("git.exe status -a!b").isComplete()).isFalse();
        assertThat(windows("git.exe status -s").isComplete()).isTrue();
        assertThat(windows("git.exe log --format=oneline").isComplete()).isTrue();
        assertThat(windows("git.exe --unknown-flag log").isComplete()).isFalse();
        assertThat(windows("git.exe log -- -c").isComplete()).isTrue();
        assertThat(windows("git.exe -- -c status").isComplete()).isFalse();
        assertThat(windows("git.exe log --output=file").isComplete()).isFalse();
        assertThat(windows("git.exe log -sLo").isComplete()).isFalse();
        assertThat(windows("sort.exe /o out.txt").isComplete()).isFalse();
        assertThat(windows("sort.exe -r in.txt").isComplete()).isTrue();
        assertThat(windows("certutil.exe -hashfile test.txt SHA256").isComplete()).isTrue();
        assertThat(windows("certutil.exe -urlcache http://example.com").isComplete()).isFalse();
        String gd = "Microsoft.PowerShell.Utility\\Get-Date";
        assertThat(windows(gd + " -outf out.txt").isComplete()).isFalse();
        assertThat(windows(gd + " -filep out.txt").isComplete()).isFalse();
        assertThat(windows(gd + " -scriptb x").isComplete()).isFalse();
        assertThat(windows(gd + " -enco AAA").isComplete()).isFalse();
        assertThat(windows(gd + " -outf:out.txt").isComplete()).isFalse();
        assertThat(windows(gd + " -outf=out.txt").isComplete()).isFalse();
        assertThat(windows(gd + " -outf:a=b").isComplete()).isFalse();
        assertThat(windows(gd + " \"a$b\"").isComplete()).isFalse();
        assertThat(windows(gd + " \"a`b\"").isComplete()).isFalse();
        assertThat(windows(gd + " 'it''s'").isComplete()).isTrue();
        assertThat(windows(gd + ";").isComplete()).isTrue();
        assertThat(windows(gd + "; ; " + gd).isComplete()).isFalse();
        assertThat(windows(gd + " |").isComplete()).isFalse();
        assertThat(windows(gd + "\t-Format o").completeness()).isEqualTo(Completeness.INCOMPLETE);
        assertThat(windows(gd + " " + (char) 0x2014 + "x").isComplete()).isFalse();
    }

    // ---- PythonSourceReceiver ----

    @VeridgerCase("SSH_PORTAL-TC-SEC-0664")
    @Test
    @DisplayName("PythonSourceReceiver validates Linux defaults, size limits, arguments, and cwd boundaries")
    void pythonSourceReceiverLinuxBoundaries() {
        SourceText source = new SourceText("print('ok')\n");
        PreparedCommand prepared = receiver.prepareLinux(source, SourceArguments.none(), "/tmp", false);
        assertThat(prepared.kind()).isEqualTo(CommandKind.SOURCE);
        assertThat(prepared.commandLine()).contains("'/usr/bin/python3'");

        // Overlong Linux command line (> 2000 chars)
        List<String> longArgs = List.of("a".repeat(450), "b".repeat(450), "c".repeat(450), "d".repeat(450));
        assertThatThrownBy(() -> receiver.prepareLinux(source, new SourceArguments(longArgs), "/tmp", true))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT);

        // Too many arguments (> 16)
        List<String> seventeen = java.util.Collections.nCopies(17, "x");
        assertThatThrownBy(() -> receiver.prepareLinux(source, new SourceArguments(seventeen), "/tmp", false))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT);

        // Argument > 512 bytes
        assertThatThrownBy(() -> receiver.prepareLinux(source, new SourceArguments(List.of("x".repeat(513))), "/tmp", false))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT);

        // Argument with CR or LF
        assertThatThrownBy(() -> receiver.prepareLinux(source, new SourceArguments(List.of("a\rb")), "/tmp", false))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT);
        assertThatThrownBy(() -> receiver.prepareLinux(source, new SourceArguments(List.of("a\nb")), "/tmp", false))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT);

        // Arguments JSON > 4096 bytes (10 args * 450 bytes = 4500+ bytes)
        List<String> bigJson = java.util.Collections.nCopies(10, "x".repeat(450));
        assertThatThrownBy(() -> receiver.prepareLinux(source, new SourceArguments(bigJson), "/tmp", false))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT);

        // Invalid POSIX cwd: relative, > 512 bytes, control char
        assertThatThrownBy(() -> receiver.prepareLinux(source, SourceArguments.none(), "relative/dir", false))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT);
        assertThatThrownBy(() -> receiver.prepareLinux(source, SourceArguments.none(), "/" + "a".repeat(512), false))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT);
        assertThatThrownBy(() -> receiver.prepareLinux(source, SourceArguments.none(), "/tmp/\u0007bad", false))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0665")
    @Test
    @DisplayName("PythonSourceReceiver Windows tagged preparation escapes JSON control characters and validates tag")
    void pythonSourceReceiverWindowsTagAndJsonEscaping() {
        SourceText source = new SourceText("print(1)\n");
        WindowsDirectory cwd = new WindowsDirectory("C:\\work");
        WindowsPythonExecutable py = new WindowsPythonExecutable("C:\\Python313\\python.exe");

        // Control chars in arguments exercise all jsonString branches (\b, \f, \t, \u0001, double-quote, backslash)
        SourceArguments specialArgs = new SourceArguments(List.of("a\"b\\c\bd\fe\tf\u0001g"));
        PreparedCommand tagged = receiver.prepareWindows(source, specialArgs, cwd, py, false, "exec_tag-1.2");
        assertThat(tagged.commandLine()).contains("Set-Variable __opermandTag 'exec_tag-1.2';");
        String frame = new String(tagged.stdin().bytes(), StandardCharsets.UTF_8);
        assertThat(frame).contains("\\\"b\\\\c\\bd\\fe\\tf\\u0001g");

        PreparedCommand blankTag = receiver.prepareWindows(source, SourceArguments.none(), cwd, py, true, "   ");
        assertThat(blankTag.commandLine()).doesNotContain("__opermandTag");

        assertThatThrownBy(() -> receiver.prepareWindows(source, SourceArguments.none(), cwd, py, false, "bad tag!"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> receiver.prepareWindows(source, SourceArguments.none(), cwd, py, false, "op-1"))
            .isInstanceOf(IllegalArgumentException.class);
        PreparedCommand minLenTag = receiver.prepareWindows(source, SourceArguments.none(), cwd, py, false, "op-tag-8");
        assertThat(wrapper.matchTokenIfTagged(minLenTag, "op-tag-8")).isEqualTo("op-tag-8");
        assertThat(wrapper.processTreeKillCommand("op-tag-8").commandLine()).contains("-EncodedCommand ");
    }

    // ---- WindowsCommandWrapper ----

    @VeridgerCase("SSH_PORTAL-TC-SEC-0666")
    @Test
    @DisplayName("WindowsCommandWrapper handles null/blank tags, matchTokenIfTagged variants, and DriveRoot workdir")
    void windowsCommandWrapperBoundaries() {
        CommandText cmd = new CommandText("Get-Date");
        PreparedCommand withNullTag = wrapper.prepare(cmd, new WorkingDirectory.Default(), null);
        PreparedCommand withBlankTag = wrapper.prepare(cmd, new WorkingDirectory.Default(), "  ");
        assertThat(withNullTag.commandLine()).isEqualTo(withBlankTag.commandLine());

        PreparedCommand driveRoot = wrapper.prepare(cmd, new WorkingDirectory.DriveRoot(new WindowsDirectory("D:\\")));
        assertThat(driveRoot.kind()).isEqualTo(CommandKind.COMMAND);

        PreparedCommand tagged = wrapper.prepare(cmd, new WorkingDirectory.Default(), "tag-abc-123");
        assertThat(wrapper.matchTokenIfTagged(null, "tag-abc-123")).isNull();
        assertThat(wrapper.matchTokenIfTagged(tagged, null)).isNull();
        assertThat(wrapper.matchTokenIfTagged(tagged, "invalid tag!")).isNull();
        assertThat(wrapper.matchTokenIfTagged(tagged, "tag-abc-123")).isNotNull();
        assertThat(wrapper.matchTokenIfTagged(withNullTag, "tag-abc-123")).isNull();

        // Raw tag directly present in commandLine (as produced by PythonSourceReceiver)
        PreparedCommand rawTagged = new PreparedCommand("powershell.exe $__opermandTag='raw-tag-1';", StdinBytes.none(), CommandKind.SOURCE);
        assertThat(wrapper.matchTokenIfTagged(rawTagged, "raw-tag-1")).isEqualTo("raw-tag-1");

        // Remainder == 0 for alignedTagAssignment length (% 3 == 0): "$__opermandTag='123456789';" has length 27 (9-char tag)
        PreparedCommand aligned = wrapper.prepare(cmd, new WorkingDirectory.Default(), "abcdefghi");
        assertThat(wrapper.matchTokenIfTagged(aligned, "abcdefghi")).isNotNull();

        assertThatThrownBy(() -> wrapper.prepare(cmd, new WorkingDirectory.Default(), "bad!tag"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wrapper.prepare(cmd, new WorkingDirectory.Default(), "op-1"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wrapper.processTreeKillCommand("short"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- WindowsReparseProbe ----

    @VeridgerCase("SSH_PORTAL-TC-SEC-0667")
    @Test
    @DisplayName("WindowsReparseProbe maps connect failure, deadline, cancel, input failure, and signalled exit")
    void windowsReparseProbeFailureCauses() {
        RemoteTarget target = new RemoteTarget(new TargetId("win"), TargetRevision.of("a".repeat(64)), new ProfileAlias("w"), AccessMode.READ_WRITE);
        WindowsRemotePath path = new WindowsRemotePath("C:\\work\\file.txt");

        ExecutionFailure connectFailure = new ExecutionFailure.Classified(ExecutionStage.SSH_CONNECT, ExecutionErrorCode.SSH_CONNECT_FAILED, RemoteOutcome.NOT_STARTED);
        assertThat(probeWith(outcome(ExecutionReason.EXIT, new ExitStatus.NoExit(), connectFailure), target, path))
            .isEqualTo(new HiddenLinkProbe.NotRun(TransferFailureCause.CONNECT_FAILED));

        assertThat(probeWith(ExecutionOutcome.notDispatched(ExecutionReason.DEADLINE, List.of()), target, path))
            .isEqualTo(new HiddenLinkProbe.NotRun(TransferFailureCause.DEADLINE));

        assertThat(probeWith(ExecutionOutcome.notDispatched(ExecutionReason.CANCEL, List.of()), target, path))
            .isEqualTo(new HiddenLinkProbe.NotRun(TransferFailureCause.CANCELLED));

        ExecutionFailure inputFailure = new ExecutionFailure.Classified(ExecutionStage.SSH_EXECUTION, ExecutionErrorCode.SSH_EXECUTION_FAILED, RemoteOutcome.UNKNOWN);
        assertThat(probeWith(outcome(ExecutionReason.INPUT_FAILED, new ExitStatus.NoExit(), inputFailure), target, path))
            .isEqualTo(new HiddenLinkProbe.NotRun(TransferFailureCause.LOCAL_IO_FAILED));

        assertThat(probeWith(outcome(ExecutionReason.EXIT, new ExitStatus.Signaled("KILL"), new ExecutionFailure.Unclassified()), target, path))
            .isEqualTo(new HiddenLinkProbe.NotRun(TransferFailureCause.TRANSPORT_LOST));
    }

    private static ExecutionOutcome outcome(ExecutionReason reason, ExitStatus exit, ExecutionFailure failure) {
        return new ExecutionOutcome(
            reason,
            io.github.jaeseongs95.opermand.domain.operation.RemoteState.UNKNOWN,
            exit,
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

    private HiddenLinkProbe.Verdict probeWith(ExecutionOutcome outcome, RemoteTarget target, WindowsRemotePath path) {
        RemoteExecutor stub = (_, _, _) -> new ExecutionReport(outcome, ExecutionTimeline.empty());
        WindowsReparseProbe probe = new WindowsReparseProbe(wrapper, stub);
        return probe.check(target, path, TransferLimits.defaults(), new ExecutionControl(new CancelSource(), () -> { }));
    }
}
