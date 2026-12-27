package io.github.jaeseongs95.opermand.ssh.platform;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ExecReply;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.remote.FileDiagnostic;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecution;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecutor;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.ReplaceMethod;
import io.github.jaeseongs95.opermand.app.remote.SinkResult;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.remote.UnconfirmedCause;
import io.github.jaeseongs95.opermand.app.remote.WorkingDirectory;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.ssh.sftp.MetadataPreservingReplacer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.unit.DataSize;

/**
 * Replaces an existing regular file on a Windows target using Win32 {@code ReplaceFile} via .NET
 * {@code System.IO.File.Replace(source, destination, backup, false)} so NTFS owner, explicit DACL, integrity label,
 * and creation timestamp are preserved fail-closed.
 *
 * <p>Every path input travels exclusively as Base64-encoded UTF-8 data inside a fixed PowerShell 5.1 script delivered on
 * standard input through {@link WindowsCommandWrapper#prepare}. Before invoking {@code ReplaceFile}, the script walks
 * every ancestor from the drive root down and inspects target, source, and backup paths with {@code GetAttributes}
 * without following links, rejecting any reparse point or directory target. On success the displaced original remains at
 * {@code backupName} so {@link io.github.jaeseongs95.opermand.ssh.sftp.AtomicReplacer} can read back the replaced file
 * over SFTP and either delete the backup or roll back.
 *
 * <p><b>Threat-model constraint:</b> Win32 {@code ReplaceFileW} operates on path names rather than pinned open file
 * handles, so a hostile co-tenant with write access to an ancestor directory could theoretically swap a path component
 * between the {@code GetAttributes} check and {@code File.Replace}. Target directories used for metadata-preserving
 * replacement must therefore be restricted to trusted owners (no untrusted concurrent directory writers).
 */
public final class WindowsMetadataPreservingReplacer implements MetadataPreservingReplacer {

    private static final Logger LOG = LoggerFactory.getLogger(WindowsMetadataPreservingReplacer.class);
    private static final int EXIT_UNSAFE_PATH = 3;
    private static final int EXIT_FILE_CHANGED = 4;
    private static final int EXIT_PERMISSION_DENIED = 5;
    private static final int EXIT_STAGING_UNAVAILABLE = 6;
    private static final int EXIT_RESTORE_UNCONFIRMED = 7;

    private static final int MAX_SIBLING_NAME_LENGTH = 255;
    private static final Pattern SAFE_TEMP_NAME = Pattern.compile("^\\.opermand-[0-9a-f]+\\.part$");
    private static final Pattern SAFE_BACKUP_NAME = Pattern.compile("^\\.opermand-bak-[0-9a-f]+$");

    private static final String DST_PLACEHOLDER = "@@DST@@";
    private static final String TMP_PLACEHOLDER = "@@TMP@@";
    private static final String BAK_PLACEHOLDER = "@@BAK@@";

    /**
     * PowerShell 5.1 replacement script delivered via stdin.
     *
     * <p>The {@code SetAccessControl} call granting {@code TakeOwnership} on the staged file is intentionally
     * best-effort because non-elevated Windows tokens lack {@code SeRestorePrivilege}/{@code TakeOwnership} rights;
     * the immediately following {@code [IO.File]::Replace} enforces fail-closed exit codes if replacement cannot
     * preserve NTFS metadata or complete atomically.
     */
    private static final String SCRIPT = ("""
        $ErrorActionPreference='Stop';
        $dst=[Text.UTF8Encoding]::new($false,$true).GetString([Convert]::FromBase64String('@@DST@@')).Replace('/','\\');
        $tmpName=[Text.UTF8Encoding]::new($false,$true).GetString([Convert]::FromBase64String('@@TMP@@'));
        $bakName=[Text.UTF8Encoding]::new($false,$true).GetString([Convert]::FromBase64String('@@BAK@@'));
        if($dst -notmatch '^[A-Za-z]:\\\\.' -or $dst.IndexOf(':',2) -ge 0 -or $tmpName -notmatch '^\\.opermand-[0-9a-f]+\\.part$' -or $bakName -notmatch '^\\.opermand-bak-[0-9a-f]+$'){exit %d};
        $dir=[IO.Path]::GetDirectoryName($dst);
        $src=[IO.Path]::Combine($dir,$tmpName);
        $bak=[IO.Path]::Combine($dir,$bakName);
        $parts=@($dst.Substring(3).Split('\\'));
        $c=$dst.Substring(0,3);
        for($i=0;$i -lt $parts.Length;$i++){
        $x=$parts[$i];
        if($x -eq '' -or $x -eq '.' -or $x -eq '..'){exit %d};
        $c=[IO.Path]::Combine($c,$x);
        try{$a=[IO.File]::GetAttributes($c)}
        catch [IO.FileNotFoundException],[IO.DirectoryNotFoundException]{exit %d}
        catch [UnauthorizedAccessException]{exit %d}
        catch{exit %d};
        if($a -band [IO.FileAttributes]::ReparsePoint){exit %d};
        if($i -lt ($parts.Length - 1)){if(-not($a -band [IO.FileAttributes]::Directory)){exit %d}}
        else{if($a -band [IO.FileAttributes]::Directory){exit %d}}};
        try{$sa=[IO.File]::GetAttributes($src)}
        catch [IO.FileNotFoundException],[IO.DirectoryNotFoundException]{exit %d}
        catch [UnauthorizedAccessException]{exit %d}
        catch{exit %d};
        if(($sa -band [IO.FileAttributes]::ReparsePoint) -or ($sa -band [IO.FileAttributes]::Directory)){exit %d};
        $bakExists=$false;
        try{$ba=[IO.File]::GetAttributes($bak);$bakExists=$true}
        catch [IO.FileNotFoundException]{$bakExists=$false}
        catch [IO.DirectoryNotFoundException]{exit %d}
        catch [UnauthorizedAccessException]{exit %d}
        catch{exit %d};
        if($bakExists){if($ba -band [IO.FileAttributes]::ReparsePoint){exit %d};exit %d};
        # Best-effort TakeOwnership grant for non-elevated tokens lacking SeRestorePrivilege; File.Replace below fails closed.
        try{$fi=New-Object IO.FileInfo($src);$sc=$fi.GetAccessControl([Security.AccessControl.AccessControlSections]::Access);$sc.AddAccessRule((New-Object Security.AccessControl.FileSystemAccessRule([Security.Principal.WindowsIdentity]::GetCurrent().User,[Security.AccessControl.FileSystemRights]::TakeOwnership,[Security.AccessControl.AccessControlType]::Allow)));$fi.SetAccessControl($sc)}catch [UnauthorizedAccessException],[Security.AccessControl.PrivilegeNotHeldException]{Write-Verbose ('TakeOwnership grant skipped: ' + $_.Exception.GetType().Name)}catch{exit %d};
        try{[IO.File]::Replace($src,$dst,$bak,$false);exit 0}
        catch [UnauthorizedAccessException]{$bp=$true;try{[void][IO.File]::GetAttributes($bak)}catch [IO.FileNotFoundException]{$bp=$false}catch{$bp=$true};if($bp){exit %d};exit %d}
        catch{$bp=$true;try{[void][IO.File]::GetAttributes($bak)}catch [IO.FileNotFoundException]{$bp=$false}catch{$bp=$true};if($bp){exit %d};exit %d}
        """).formatted(
            EXIT_UNSAFE_PATH,
            EXIT_UNSAFE_PATH, EXIT_FILE_CHANGED, EXIT_PERMISSION_DENIED, EXIT_STAGING_UNAVAILABLE,
            EXIT_UNSAFE_PATH, EXIT_UNSAFE_PATH, EXIT_UNSAFE_PATH,
            EXIT_FILE_CHANGED, EXIT_PERMISSION_DENIED, EXIT_STAGING_UNAVAILABLE, EXIT_UNSAFE_PATH,
            EXIT_FILE_CHANGED, EXIT_PERMISSION_DENIED, EXIT_STAGING_UNAVAILABLE, EXIT_UNSAFE_PATH, EXIT_FILE_CHANGED,
            EXIT_STAGING_UNAVAILABLE,
            EXIT_RESTORE_UNCONFIRMED, EXIT_PERMISSION_DENIED,
            EXIT_RESTORE_UNCONFIRMED, EXIT_STAGING_UNAVAILABLE
        );

    private final WindowsCommandWrapper wrapper;
    private final RemoteExecutor executor;

    /**
     * @param wrapper wraps the replacement script for PowerShell over standard input
     * @param executor executes the script on the target at most once
     */
    public WindowsMetadataPreservingReplacer(WindowsCommandWrapper wrapper, RemoteExecutor executor) {
        this.wrapper = Objects.requireNonNull(wrapper, "wrapper");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @Override
    public boolean applies(RemotePath path) {
        return path instanceof WindowsRemotePath;
    }

    @Override
    public Outcome replace(RemoteTarget target, RemotePath targetPath, String tempName, String backupName, TransferLimits limits) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(targetPath, "targetPath");
        Objects.requireNonNull(tempName, "tempName");
        Objects.requireNonNull(backupName, "backupName");
        Objects.requireNonNull(limits, "limits");
        if (!(targetPath instanceof WindowsRemotePath)) {
            return new Refused(TransferErrorCode.INVALID_REQUEST, new FileDiagnostic.None());
        }
        if (isUnsafeSiblingName(tempName, SAFE_TEMP_NAME) || isUnsafeSiblingName(backupName, SAFE_BACKUP_NAME)) {
            return new Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None());
        }
        String script = SCRIPT
            .replace(DST_PLACEHOLDER, encodeUtf8Base64(targetPath.value()))
            .replace(TMP_PLACEHOLDER, encodeUtf8Base64(tempName))
            .replace(BAK_PLACEHOLDER, encodeUtf8Base64(backupName));
        PreparedCommand command = wrapper.prepare(new CommandText(script), new WorkingDirectory.Default());
        ExecutionLimits executionLimits = new ExecutionLimits(limits.deadline(), ExecutionLimits.DEFAULT_STOP_GRACE, DataSize.ofKilobytes(16));
        ExecutionControl control = new ExecutionControl(new CancelSource(), () -> { });
        ExecutionOutcome outcome = executor.run(
            new RemoteExecution(target, command, executionLimits, ExecReply.NOT_AWAITED),
            _ -> new SinkResult.Accepted(),
            control).outcome();
        if (outcome.reason() == ExecutionReason.EXIT
            && outcome.exit() instanceof ExitStatus.Exited(int code)
            && outcome.failure().code() != ExecutionErrorCode.SSH_CONNECT_FAILED) {
            return switch (code) {
                case 0 -> new Replaced(ReplaceMethod.WINDOWS_REPLACE_FILE);
                case EXIT_UNSAFE_PATH -> new Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None());
                case EXIT_FILE_CHANGED -> new Refused(TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None());
                case EXIT_PERMISSION_DENIED -> new Refused(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.None());
                case EXIT_STAGING_UNAVAILABLE -> new Refused(TransferErrorCode.STAGING_UNAVAILABLE, new FileDiagnostic.None());
                // Exit code 7 (backup present after failed replace) and any unexpected exit fail closed as unconfirmed.
                default -> new Unconfirmed(new UnconfirmedCause.RestoreUnconfirmed(backupName));
            };
        }
        if (outcome.failure() instanceof ExecutionFailure.Classified(var stage, var code, var remoteOutcome)
            && code == ExecutionErrorCode.SSH_CONNECT_FAILED) {
            LOG.warn("Windows metadata-preserving replace could not connect to target {} (stage={}, remoteOutcome={}, backup={})",
                target.id().value(), stage, remoteOutcome, backupName);
        } else {
            LOG.warn("Windows metadata-preserving replace ended unconfirmed for target {} (reason={}, exit={}, failure={}, backup={})",
                target.id().value(), outcome.reason(), outcome.exit(), outcome.failure(), backupName);
        }
        return new Unconfirmed(new UnconfirmedCause.RestoreUnconfirmed(backupName));
    }

    private static boolean isUnsafeSiblingName(String name, Pattern pattern) {
        return name.isEmpty()
            || name.length() > MAX_SIBLING_NAME_LENGTH
            || !pattern.matcher(name).matches();
    }

    private static String encodeUtf8Base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
