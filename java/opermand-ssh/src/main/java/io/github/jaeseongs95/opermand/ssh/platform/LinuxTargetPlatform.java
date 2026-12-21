package io.github.jaeseongs95.opermand.ssh.platform;

import io.github.jaeseongs95.opermand.app.remote.CommandKind;
import io.github.jaeseongs95.opermand.app.remote.ElevationPlan;
import io.github.jaeseongs95.opermand.app.remote.ExecReply;
import io.github.jaeseongs95.opermand.app.remote.FixedRemoteCommand;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding;
import io.github.jaeseongs95.opermand.app.remote.PermissionSupport;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.SourceArguments;
import io.github.jaeseongs95.opermand.app.remote.StdinBytes;
import io.github.jaeseongs95.opermand.app.remote.WorkingDirectory;
import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.domain.classify.CommandClassification;
import io.github.jaeseongs95.opermand.domain.classify.CommandClassifier;
import io.github.jaeseongs95.opermand.domain.command.CommandLineGrammar;
import io.github.jaeseongs95.opermand.domain.command.TargetRule;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.path.PathSyntax;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.SourceRuntime;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetCapabilities;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import io.github.jaeseongs95.opermand.ssh.sftp.ShellWord;
import java.util.Objects;

/**
 * What differs about a POSIX target (Linux): the path grammar, the capabilities, the way a command and a script are handed to its shell, what its SFTP server can do and
 * how it is asked for elevated rights (stage 3 design 2.3). The class has no operating-system test in it: it is the {@link TargetPlatform} the registry finds for
 * {@code TargetOs.LINUX}, and the shared code never asks which system it talks to.
 *
 * <p>The commands this class makes are run on the target, not here: a command line, the Python receiver, and {@code sudo} are programs of
 * the target (the shell, {@code python3}, {@code sudo}). Java cannot replace them because the target is another machine that has no JVM and the
 * work is to run what the owner approved there; they are a product feature and not a helper of this server (docs/external-programs). Nothing in this class starts a process
 * on this server.
 */
public final class LinuxTargetPlatform implements TargetPlatform {

    private static final ElevationPlan ELEVATION = new ElevationPlan.SudoNonInteractive(new FixedRemoteCommand("sudo-probe", "sudo -n true"));

    private final CommandClassifier classifier;
    private final PosixCommandLineGrammar grammar;
    private final PythonSourceReceiver receiver;

    /**
     * @param classifier the vendor classification of a command line
     * @param grammar reads the program names of a command line
     * @param receiver makes the command of a Python source run
     */
    public LinuxTargetPlatform(CommandClassifier classifier, PosixCommandLineGrammar grammar, PythonSourceReceiver receiver) {
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.grammar = Objects.requireNonNull(grammar, "grammar");
        this.receiver = Objects.requireNonNull(receiver, "receiver");
    }

    @Override
    public TargetOs os() {
        return TargetOs.LINUX;
    }

    @Override
    public PathSyntax pathSyntax() {
        return PathSyntax.POSIX;
    }

    @Override
    public TargetCapabilities capabilities(Target target) {
        return target.capabilities();
    }

    @Override
    public CommandClassification classify(CommandText command) {
        return classifier.classify(command);
    }

    @Override
    public CommandLineGrammar commandLineGrammar() {
        return grammar;
    }

    @Override
    public boolean deniesName(TargetRule rule, CommandText command) {
        return rule.denies(grammar.analyze(command), command);
    }

    /** The line goes to the shell as it is, behind a change into the working directory when there is one. */
    @Override
    public PreparedCommand prepareCommand(CommandText command, WorkingDirectory workdir) {
        String line = switch (workdir) {
            case WorkingDirectory.Default _ -> command.value();
            case WorkingDirectory.At at -> "cd " + new ShellWord(at.directory().value()).quoted() + " && " + command.value();
            case WorkingDirectory.DriveRoot _ -> throw new IllegalArgumentException("A Linux target takes a POSIX path");
        };
        return new PreparedCommand(line, StdinBytes.none(), CommandKind.COMMAND);
    }

    /**
     * A script without a working directory starts in {@code /}: the receiver needs an absolute one. The configured POSIX Python interpreter comes from
     * {@link SourceRuntime.Posix}; a non-POSIX runtime is refused with {@link RequestErrorCode#TARGET_CAPABILITY_UNSUPPORTED}.
     */
    @Override
    public PreparedCommand prepareSource(SourceText source, SourceArguments args, WorkingDirectory workdir, SourceRuntime runtime, Elevation elevation) {
        Objects.requireNonNull(workdir, "workdir");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(elevation, "elevation");
        if (!(runtime instanceof SourceRuntime.Posix(PosixPythonExecutable python))) {
            throw new RequestRefusedException(RequestErrorCode.TARGET_CAPABILITY_UNSUPPORTED);
        }
        String cwd = switch (workdir) {
            case WorkingDirectory.Default _ -> "/";
            case WorkingDirectory.At at -> at.directory().value();
            case WorkingDirectory.DriveRoot _ -> throw new IllegalArgumentException("A Linux target takes a POSIX path");
        };
        return receiver.prepareLinux(source, args, cwd, python, elevation == Elevation.SUDO);
    }

    @Override
    public PathPolicyBinding pathPolicy(Target target) {
        return new PathPolicyBinding.RootPolicy(PathSyntax.POSIX);
    }

    @Override
    public PermissionSupport permissionSupport() {
        return new PermissionSupport.Supported();
    }

    @Override
    public ElevationPlan elevationPlan() {
        return ELEVATION;
    }

    /** The reply to {@code exec} is awaited: OpenSSH answers it. */
    @Override
    public ExecReply execReply() {
        return ExecReply.AWAITED;
    }
}
