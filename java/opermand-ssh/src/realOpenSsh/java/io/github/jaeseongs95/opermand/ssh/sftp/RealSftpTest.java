package io.github.jaeseongs95.opermand.ssh.sftp;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.DownloadRequest;
import io.github.jaeseongs95.opermand.app.remote.DownloadResult;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.FileAccess;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.ReplaceMethod;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.remote.UploadRequest;
import io.github.jaeseongs95.opermand.app.remote.UploadResult;
import io.github.jaeseongs95.opermand.app.remote.WorkingDirectory;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.ssh.platform.PythonSourceReceiver;
import io.github.jaeseongs95.opermand.ssh.platform.RemoteScripts;
import io.github.jaeseongs95.opermand.ssh.platform.WindowsCommandLineGrammar;
import io.github.jaeseongs95.opermand.ssh.platform.WindowsCommandWrapper;
import io.github.jaeseongs95.opermand.ssh.platform.WindowsMetadataPreservingReplacer;
import io.github.jaeseongs95.opermand.ssh.platform.WindowsReparseProbe;
import io.github.jaeseongs95.opermand.ssh.platform.WindowsTargetPlatform;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHStatExtensionInfo;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHStatPathExtension;
import org.apache.sshd.sftp.common.SftpException;
import org.apache.sshd.sftp.common.extensions.openssh.StatVfsExtensionParser;
import org.apache.sshd.sftp.common.extensions.openssh.PosixRenameExtensionParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The file adapter against a real OpenSSH server (S3-RO-04, S3-RO-07, S3-RO-08, S3-RW-02 to S3-RW-04; the real-server counterparts of the embedded-server tests). It runs only through
 * the Gradle task {@code realOpenSshTest}, on a machine where the CI preparation scripts started the server; nothing here was run on the machine that wrote it. The server's
 * system is data ({@link RealServer#isWindows()}), so the same tests run on Linux and on Windows and no test is skipped. Where one system has nothing to observe, the
 * test states what it checks instead. Each test works in a directory of its own in the home directory of the account and removes it.
 */
@VeridgerKind("INT")
@Timeout(300)
class RealSftpTest {

    private final Sha256Digester digester = new Sha256Digester();
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    private RealServer server;
    private MinaRemoteFileTransfer transfer;
    private String directoryName;
    private RemoteTarget target;

    @BeforeEach
    void connect() throws IOException {
        server = RealServer.open();
        scheduler.setDaemon(true);
        scheduler.initialize();
        SftpFailureClassifier classifier = new SftpFailureClassifier();
        RemotePathChecker checker = new RemotePathChecker((id, path) -> new PathPolicyDecision.NotApplicable(), classifier);
        WindowsCommandWrapper windowsWrapper = new WindowsCommandWrapper(new RemoteScripts());
        AtomicReplacer replacer = new AtomicReplacer(checker, classifier, new SecureRandom(), Clock.systemUTC(),
            List.of(new WindowsMetadataPreservingReplacer(windowsWrapper, server.executor())));
        SftpChannels channels = new SftpChannels();
        ElevationProbe probe = new ElevationProbe(server.executor(), TargetLookup.NotRegistered::new);
        transfer = new MinaRemoteFileTransfer(server.sessions(), channels, checker, new SftpUploader(checker, replacer, classifier, channels, new SpaceProbe()),
            new SftpDownloader(checker, classifier, channels), classifier, new SudoSftpChannels(channels, classifier), probe, scheduler, Clock.systemUTC(),
            List.of(new WindowsReparseProbe(windowsWrapper, server.executor())));
        target = new RemoteTarget(new TargetId("realserver"), TargetRevision.of("b".repeat(64)), new ProfileAlias("writer"), AccessMode.READ_WRITE);
        directoryName = "opermand-test-" + HexFormat.of().formatHex(new SecureRandom().generateSeed(6));
        server.exec(server.isWindows() ? "cmd /c mkdir \"%USERPROFILE%\\" + directoryName + "\"" : "mkdir -p \"$HOME/" + directoryName + "\"");
    }

    @AfterEach
    void cleanUp() throws IOException {
        server.exec(server.isWindows() ? "cmd /c rmdir /s /q \"%USERPROFILE%\\" + directoryName + "\"" : "rm -rf \"$HOME/" + directoryName + "\"");
        server.close();
        scheduler.shutdown();
    }

    private ExecutionControl control() {
        return new ExecutionControl(new CancelSource(), () -> { });
    }

    private RemotePath path(String name) throws IOException {
        return server.homePath(directoryName + "/" + name);
    }

    private UploadRequest upload(RemotePath path, byte[] content, OverwriteMode mode) {
        return new UploadRequest(target, path, content.length, digester.digest(content), mode, new FileAccess.Direct(), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults());
    }

    private DownloadResult fetch(RemotePath path, java.io.ByteArrayOutputStream into) {
        return transfer.download(new DownloadRequest(target, path, new FileAccess.Direct(), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults()),
            data -> {
                into.write(data, 0, data.length);
                return new io.github.jaeseongs95.opermand.app.remote.SinkResult.Accepted();
            }, control());
    }

    private static io.github.jaeseongs95.opermand.app.remote.PayloadSource source(byte[] bytes) {
        return () -> new io.github.jaeseongs95.opermand.app.storage.PayloadRead(Channels.newChannel(new ByteArrayInputStream(bytes)), bytes.length);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0778")
    @Test
    @DisplayName("S3-RW-03 S3-RO-04 an upload and a download round trip over the real SFTP server: the bytes, the empty file, and the replacement of an existing file")
    void roundTrip() throws IOException {
        byte[] content = new byte[300_000];
        for (int index = 0; index < content.length; index++) {
            content[index] = (byte) (index * 7 + 1);
        }
        RemotePath file = path("a.bin");

        UploadResult created = transfer.upload(upload(file, content, OverwriteMode.FAIL_IF_EXISTS), source(content), control());
        java.io.ByteArrayOutputStream fetched = new java.io.ByteArrayOutputStream();
        DownloadResult read = fetch(file, fetched);

        assertThat(created).isInstanceOf(UploadResult.Published.class);
        assertThat(read).isEqualTo(new DownloadResult.Fetched(content.length, digester.digest(content)));
        assertThat(fetched.toByteArray()).isEqualTo(content);

        byte[] second = "replaced".getBytes(StandardCharsets.UTF_8);
        UploadResult replaced = transfer.upload(upload(file, second, OverwriteMode.REPLACE), source(second), control());
        assertThat(replaced).isInstanceOf(UploadResult.Published.class);
        java.io.ByteArrayOutputStream again = new java.io.ByteArrayOutputStream();
        fetch(file, again);
        assertThat(again.toByteArray()).isEqualTo(second);

        byte[] empty = new byte[0];
        RemotePath emptyFile = path("empty.bin");
        assertThat(transfer.upload(upload(emptyFile, empty, OverwriteMode.FAIL_IF_EXISTS), source(empty), control())).isInstanceOf(UploadResult.Published.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0779")
    @Test
    @DisplayName("S3-RW-03 an existing file is kept when replacing is not allowed: DESTINATION_EXISTS with the original bytes")
    void destinationExists() throws IOException {
        RemotePath file = path("keep.bin");
        byte[] original = "original".getBytes(StandardCharsets.UTF_8);
        byte[] other = "refused".getBytes(StandardCharsets.UTF_8);
        transfer.upload(upload(file, original, OverwriteMode.FAIL_IF_EXISTS), source(original), control());

        UploadResult result = transfer.upload(upload(file, other, OverwriteMode.FAIL_IF_EXISTS), source(other), control());

        assertThat(result).isInstanceOf(UploadResult.Refused.class);
        assertThat(((UploadResult.Refused) result).code()).isEqualTo(TransferErrorCode.DESTINATION_EXISTS);
        java.io.ByteArrayOutputStream kept = new java.io.ByteArrayOutputStream();
        fetch(file, kept);
        assertThat(kept.toByteArray()).isEqualTo(original);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0780")
    @Test
    @DisplayName("the real server, Linux or Win32-OpenSSH, advertises statvfs@openssh.com and answers it for a directory with free space: the disk probe has an answer and says the disk is not full")
    void spaceProbeAnswersOnTheRealServer() throws IOException {
        try (SftpClient sftp = new SftpChannels().open(server.session())) {
            String directory = new SftpLocation(server.homePath(directoryName)).file();
            assertThat(sftp.getServerExtensions()).as("extensions of the %s server", server.isWindows() ? "Windows" : "Linux").containsKey(StatVfsExtensionParser.NAME);
            OpenSSHStatExtensionInfo information = sftp.getExtension(OpenSSHStatPathExtension.class).stat(directory);
            assertThat(information.f_blocks).as("blocks of the file system of %s", directory).isPositive();
            assertThat(information.f_bavail).as("available blocks of the file system of %s", directory).isPositive();
            assertThat(new SpaceProbe().exhausted(sftp, directory)).isFalse();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0781")
    @Test
    @DisplayName("S3-RO-04 what a real server does with rename and posix-rename: the plain rename onto an existing file fails, posix-rename (when offered) replaces; the adapter uses what is offered")
    void renameAndPosixRename() throws IOException {
        try (SftpClient sftp = new SftpChannels().open(server.session())) {
            RemotePath one = path("one.bin");
            RemotePath two = path("two.bin");
            SftpLocation first = new SftpLocation(one);
            SftpLocation second = new SftpLocation(two);
            sftp.put(new ByteArrayInputStream("1".getBytes(StandardCharsets.UTF_8)), first.file());
            sftp.put(new ByteArrayInputStream("2".getBytes(StandardCharsets.UTF_8)), second.file());
            boolean offered = sftp.getServerExtensions().containsKey(PosixRenameExtensionParser.NAME);

            Throwable plain = org.assertj.core.api.Assertions.catchThrowable(() -> sftp.rename(first.file(), second.file()));
            assertThat(plain).as("a plain rename onto an existing file is refused by the server").isInstanceOf(SftpException.class);
            assertThat(new SftpFailureClassifier().classify((SftpException) plain).kind()).isIn(SftpFailure.Kind.PLAIN_FAILURE, SftpFailure.Kind.ALREADY_EXISTS);

            byte[] content = "three".getBytes(StandardCharsets.UTF_8);
            UploadResult replaced = transfer.upload(upload(two, content, OverwriteMode.REPLACE), source(content), control());
            assertThat(replaced).isInstanceOf(UploadResult.Published.class);
            ReplaceMethod expectedMethod = server.isWindows()
                ? ReplaceMethod.WINDOWS_REPLACE_FILE
                : (offered ? ReplaceMethod.POSIX_RENAME : ReplaceMethod.BACKUP_SWAP);
            assertThat(((UploadResult.Published) replaced).method()).isEqualTo(expectedMethod);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0782")
    @Test
    @DisplayName("Overwrite preserves explicit protected NTFS DACL, owner, Low integrity label, and creation time on Windows, and POSIX mode 0640 on Linux")
    void overwritePreservesWindowsExplicitDaclOwnerAndCreationTime() throws IOException {
        RemotePath file = path("acl-preserve.txt");
        byte[] original = "original-content".getBytes(StandardCharsets.UTF_8);
        byte[] updated = "updated-replacement-payload".getBytes(StandardCharsets.UTF_8);
        UploadResult created = transfer.upload(upload(file, original, OverwriteMode.FAIL_IF_EXISTS), source(original), control());
        assertThat(created).isInstanceOf(UploadResult.Published.class);

        if (server.isWindows()) {
            String encodedPath = Base64.getEncoder().encodeToString(file.value().getBytes(StandardCharsets.UTF_8));
            String setupScript = "$ErrorActionPreference='Stop';$ProgressPreference='SilentlyContinue';"
                + "$p=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('" + encodedPath + "')).Replace('/','\\');"
                + "$t=New-Object DateTime(2020,1,2,3,4,5,[DateTimeKind]::Utc);"
                + "[IO.File]::SetCreationTimeUtc($p,$t);"
                + "$acl=Get-Acl -LiteralPath $p;"
                + "$acl.SetAccessRuleProtection($true,$false);"
                + "foreach($r in @($acl.Access)){[void]$acl.RemoveAccessRule($r)};"
                + "$u=[Security.Principal.WindowsIdentity]::GetCurrent().Name;"
                + "$acl.AddAccessRule((New-Object Security.AccessControl.FileSystemAccessRule($u,'FullControl','Allow')));"
                + "Set-Acl -LiteralPath $p -AclObject $acl;"
                + "& icacls.exe $p /setintegritylevel Low | Out-Null;"
                + "if($LASTEXITCODE -ne 0){exit 11};exit 0";
            RealServer.Result setup = runWindowsPowerShell(setupScript);
            assertThat(setup.exitStatus()).as("ACL setup stdout [%s] stderr [%s]", setup.stdout(), setup.stderr()).isZero();

            String inspectScript = "$ErrorActionPreference='Stop';$ProgressPreference='SilentlyContinue';"
                + "$p=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('" + encodedPath + "')).Replace('/','\\');"
                + "Write-Output ('SDDL=' + (Get-Acl -LiteralPath $p).Sddl);"
                + "Write-Output ('CTIME=' + [IO.File]::GetCreationTimeUtc($p).ToString('o'));"
                + "$save=$p + '.sddl.tmp';"
                + "try{& icacls.exe $p /save $save | Out-Null;"
                + "if($LASTEXITCODE -ne 0){exit 12};"
                + "$saved=([IO.File]::ReadAllText($save,[Text.Encoding]::Unicode) -replace \"`r?`n\",' | ');"
                + "Write-Output ('ICACLS_SDDL=' + $saved)}finally{if([IO.File]::Exists($save)){[IO.File]::Delete($save)}};"
                + "exit 0";
            RealServer.Result before = runWindowsPowerShell(inspectScript);
            assertThat(before.exitStatus()).as("before inspect stdout [%s] stderr [%s]", before.stdout(), before.stderr()).isZero();
            String sddlBefore = requiredLineValue(before.stdout(), "SDDL=");
            String ctimeBefore = requiredLineValue(before.stdout(), "CTIME=");
            String icaclsSddlBefore = requiredLineValue(before.stdout(), "ICACLS_SDDL=");
            assertThat(sddlBefore).contains("D:P");
            assertThat(icaclsSddlBefore).contains("(ML;;NW;;;LW)");

            UploadResult replaced = transfer.upload(upload(file, updated, OverwriteMode.REPLACE), source(updated), control());
            assertThat(replaced).as("Windows overwrite result (diagnostics: %s)", server.diagnostics()).isInstanceOf(UploadResult.Published.class);
            assertThat(((UploadResult.Published) replaced).method()).isEqualTo(ReplaceMethod.WINDOWS_REPLACE_FILE);

            java.io.ByteArrayOutputStream fetched = new java.io.ByteArrayOutputStream();
            DownloadResult read = fetch(file, fetched);
            assertThat(read).isEqualTo(new DownloadResult.Fetched(updated.length, digester.digest(updated)));
            assertThat(fetched.toByteArray()).isEqualTo(updated);

            RealServer.Result after = runWindowsPowerShell(inspectScript);
            assertThat(after.exitStatus()).as("after inspect stdout [%s] stderr [%s]", after.stdout(), after.stderr()).isZero();
            assertThat(requiredLineValue(after.stdout(), "SDDL=")).isEqualTo(sddlBefore);
            assertThat(requiredLineValue(after.stdout(), "ICACLS_SDDL=")).contains("(ML;;NW;;;LW)");
            assertThat(requiredLineValue(after.stdout(), "CTIME=")).isEqualTo(ctimeBefore);
        } else {
            RealServer.Result chmod = server.exec("chmod 0640 \"$HOME/" + directoryName + "/acl-preserve.txt\"");
            assertThat(chmod.exitStatus()).as("chmod 0640 stderr [%s]", chmod.stderr()).isZero();
            assertThat(server.exec("stat -c %a \"$HOME/" + directoryName + "/acl-preserve.txt\"").stdout().strip()).isEqualTo("640");

            UploadResult replaced = transfer.upload(upload(file, updated, OverwriteMode.REPLACE), source(updated), control());
            assertThat(replaced).isInstanceOf(UploadResult.Published.class);

            java.io.ByteArrayOutputStream fetched = new java.io.ByteArrayOutputStream();
            DownloadResult read = fetch(file, fetched);
            assertThat(read).isEqualTo(new DownloadResult.Fetched(updated.length, digester.digest(updated)));
            assertThat(fetched.toByteArray()).isEqualTo(updated);
            assertThat(server.exec("stat -c %a \"$HOME/" + directoryName + "/acl-preserve.txt\"").stdout().strip()).isEqualTo("640");
        }
    }

    private RealServer.Result runWindowsPowerShell(String script) throws IOException {
        PreparedCommand prepared = new WindowsCommandWrapper(new RemoteScripts())
            .prepare(new CommandText(script), new WorkingDirectory.Default());
        return server.exec(prepared.commandLine(), prepared.stdin().bytes());
    }

    private static String requiredLineValue(String stdout, String prefix) {
        return stdout.lines()
            .map(String::trim)
            .filter(line -> line.startsWith(prefix))
            .map(line -> line.substring(prefix.length()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("Missing line with prefix " + prefix + " in output: [" + stdout + "]"));
    }

    // The preparation is checked, not assumed: each command must end with 0 (a file symbolic link needs the privilege the CI preparation gives the account), and the
    // links must be there (the server resolves them with stat) before the adapter is asked anything.
    private List<String> linkPreparationCommands(String home) {
        return server.isWindows()
            ? List.of("cmd /c mkdir \"" + home + "\\realdir\"", "cmd /c mklink /J \"" + home + "\\linkdir\" \"" + home + "\\realdir\"",
                "cmd /c mklink \"" + home + "\\link.bin\" \"" + home + "\\real.bin\"")
            : List.of("mkdir \"" + home + "/realdir\"", "ln -s \"" + home + "/realdir\" \"" + home + "/linkdir\"", "ln -s \"" + home + "/real.bin\" \"" + home + "/link.bin\"");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0783")
    @Test
    @DisplayName("S3-RW-02 the SFTP form of a path: the form the adapter sends is accepted by the server, and a server of the other form is shown by what stat answers")
    void pathForms() throws IOException {
        byte[] content = "x".getBytes(StandardCharsets.UTF_8);
        RemotePath file = path("form.bin");
        transfer.upload(upload(file, content, OverwriteMode.FAIL_IF_EXISTS), source(content), control());
        try (SftpClient sftp = new SftpChannels().open(server.session())) {
            String adapterForm = new SftpLocation(file).file();

            assertThat(sftp.stat(adapterForm).getSize()).isEqualTo(1);
            if (server.isWindows()) {
                // The Windows server is asked in the other forms as well, and the answers are the knowledge S3-RW-02 is for (the adapter keeps the first form).
                for (String form : new String[] {adapterForm.substring(1), adapterForm.substring(1).replace('/', '\\')}) {
                    boolean accepted;
                    try {
                        accepted = sftp.stat(form).getSize() == 1;
                    } catch (IOException e) {
                        accepted = false;
                    }
                    System.getLogger(RealSftpTest.class.getName()).log(System.Logger.Level.INFO, "Win32-OpenSSH stat of {0}: accepted={1}", form, accepted);
                }
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0784")
    @Test
    @DisplayName("S3-RW-04 a link or a junction as the file or as a directory of the path is UNSAFE_PATH, and what it points at is not touched")
    void linksAreUnsafe() throws IOException {
        byte[] original = "real".getBytes(StandardCharsets.UTF_8);
        RemotePath real = path("real.bin");
        transfer.upload(upload(real, original, OverwriteMode.FAIL_IF_EXISTS), source(original), control());
        String home = server.isWindows() ? "%USERPROFILE%\\" + directoryName : "$HOME/" + directoryName;
        for (String command : linkPreparationCommands(home)) {
            RealServer.Result prepared = server.exec(command);
            assertThat(prepared.exitStatus()).as("%s: stdout [%s] stderr [%s]", command, prepared.stdout(), prepared.stderr()).isZero();
        }
        try (SftpClient sftp = new SftpChannels().open(server.session())) {
            for (String name : new String[] {"link.bin", "linkdir"}) {
                String sftpPath = new SftpLocation(path(name)).file();
                SftpClient.Attributes lstat = sftp.lstat(sftpPath);
                // What the server answers to lstat and to canonicalPath for a link is the knowledge S3-RW-04 is for; it is logged for every run.
                System.getLogger(RealSftpTest.class.getName()).log(System.Logger.Level.INFO, "server answers for {0}: lstat symlink={1} directory={2} regular={3} type={4} permissions={5}; "
                    + "stat size={6}", name, lstat.isSymbolicLink(), lstat.isDirectory(), lstat.isRegularFile(), lstat.getType(), Integer.toOctalString(lstat.getPermissions()),
                    sftp.stat(sftpPath).getSize());
                System.getLogger(RealSftpTest.class.getName()).log(System.Logger.Level.INFO, "server answers for {0}: canonicalPath={1}", name, sftp.canonicalPath(sftpPath));
            }
        }
        byte[] content = "through the link".getBytes(StandardCharsets.UTF_8);
        // A file that really is behind the directory link, so that a download through it would succeed if the adapter let it pass.
        RemotePath inner = path("realdir/inner.bin");
        UploadResult innerPlaced = transfer.upload(upload(inner, original, OverwriteMode.FAIL_IF_EXISTS), source(original), control());
        assertThat(innerPlaced).as("the file behind the link is placed by its real path: %s", innerPlaced).isInstanceOf(UploadResult.Published.class);

        UploadResult asFile = transfer.upload(upload(path("link.bin"), content, OverwriteMode.REPLACE), source(content), control());
        UploadResult asDirectory = transfer.upload(upload(path("linkdir/x.bin"), content, OverwriteMode.FAIL_IF_EXISTS), source(content), control());
        java.io.ByteArrayOutputStream leaked = new java.io.ByteArrayOutputStream();
        DownloadResult downloadedThroughDirectory = fetch(path("linkdir/inner.bin"), leaked);
        assertThat(downloadedThroughDirectory).as("a download through a link as a directory of the path: %s", downloadedThroughDirectory).isInstanceOf(DownloadResult.Refused.class);
        assertThat(((DownloadResult.Refused) downloadedThroughDirectory).code()).isEqualTo(TransferErrorCode.UNSAFE_PATH);
        assertThat(leaked.toByteArray()).as("nothing was delivered through the link").isEmpty();

        // A server that reports a link as a link lets the adapter refuse it; one that does not is a defect of the product (the test is not weakened for it).
        assertThat(asFile).as("a link as the file: %s", asFile).isInstanceOf(UploadResult.Refused.class);
        assertThat(((UploadResult.Refused) asFile).code()).isEqualTo(TransferErrorCode.UNSAFE_PATH);
        assertThat(asDirectory).as("a link as a directory of the path: %s", asDirectory).isInstanceOf(UploadResult.Refused.class);
        assertThat(((UploadResult.Refused) asDirectory).code()).isEqualTo(TransferErrorCode.UNSAFE_PATH);
        java.io.ByteArrayOutputStream kept = new java.io.ByteArrayOutputStream();
        fetch(real, kept);
        assertThat(kept.toByteArray()).isEqualTo(original);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0785")
    @Test
    @DisplayName("S3-RO-08 a file the account may not read is PERMISSION_DENIED, not a transport error (a POSIX server: chmod 000; a Windows server: a READ_DATA deny entry "
        + "of the account in the file's ACL, set through AclFileAttributeView); a write that fails for lack of space is not read as a permission problem either (POSIX: /dev/full)")
    void statusCodesOfARealServer() throws IOException {
        byte[] content = "secret".getBytes(StandardCharsets.UTF_8);
        RemotePath file = path("secret.bin");
        transfer.upload(upload(file, content, OverwriteMode.FAIL_IF_EXISTS), source(content), control());
        AtomicInteger observed = new AtomicInteger(-1);
        DownloadResult denied;
        if (server.isWindows()) {
            // The Windows server runs locally (started by java/ci/openssh-windows.cmd), so the file created in the account's home directory is a local file.
            // The test JVM (the runner administrator) can therefore modify its ACL. A deny entry of the account for READ_DATA comes first in
            // the list (a Windows ACL is read in order); the owner has no READ_DATA of its own to fall back on. The ACL is put back before anything else, so that the cleanup of
            // the directory (made by the account) works.
            Path local = Path.of(server.sftpHome().substring(1), directoryName, "secret.bin");
            assertThat(Files.exists(local)).as("the Windows server runs on the machine of the test, so the file is at %s", local).isTrue();
            AclFileAttributeView view = Files.getFileAttributeView(local, AclFileAttributeView.class);
            assertThat(view).as("the file system of %s has ACLs", local).isNotNull();
            List<AclEntry> original = view.getAcl();
            UserPrincipal account = local.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(server.user());
            List<AclEntry> denying = new ArrayList<>();
            denying.add(AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(account).setPermissions(AclEntryPermission.READ_DATA).build());
            denying.addAll(original);
            view.setAcl(denying);
            try {
                denied = fetch(file, new java.io.ByteArrayOutputStream());
            } finally {
                view.setAcl(original);
            }
            // The same file, after the deny entry is gone: the refusal came from the entry and from nothing else.
            java.io.ByteArrayOutputStream again = new java.io.ByteArrayOutputStream();
            DownloadResult readable = fetch(file, again);
            assertThat(readable).as("the file is readable again once the deny entry is removed: %s", readable).isInstanceOf(DownloadResult.Fetched.class);
            assertThat(again.toByteArray()).isEqualTo(content);
        } else {
            server.exec("chmod 000 \"$HOME/" + directoryName + "/secret.bin\"");
            denied = fetch(file, new java.io.ByteArrayOutputStream());
        }
        assertThat(denied).as("a file the account may not read: %s", denied).isInstanceOf(DownloadResult.Refused.class);
        assertThat(((DownloadResult.Refused) denied).code()).isEqualTo(TransferErrorCode.PERMISSION_DENIED);
        if (!server.isWindows()) {
            // The no-space case is POSIX only: it needs a file system that is full, which /dev/full is. A Windows server has no such device. Whether the JDK has an API that makes
            // a volume full or sets a quota is unconfirmed: the package summary of java.nio.file.attribute
            // (https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/nio/file/attribute/package-summary.html) lists no view for it and does not say that none
            // exists, and no official statement was found. Creating a small volume is disk administration, and this test must not fill a real volume.
            // The Windows run checks only the permission case above, and the log line below notes that no space status was observed.
            // /dev/full answers every write with ENOSPC: the status the real sftp-server gives for it is whatever it is, and it must not be taken for permission or transport.
            try (SftpClient sftp = new SftpChannels().open(server.session())) {
                Throwable failure = org.assertj.core.api.Assertions.catchThrowable(() -> {
                    try (java.io.OutputStream out = sftp.write("/dev/full")) {
                        out.write(new byte[4096]);
                    }
                });
                assertThat(failure).isInstanceOf(IOException.class);
                SftpFailure classified = new SftpFailureClassifier().classify((IOException) failure);
                observed.set(classified.status());
                assertThat(classified.kind()).isIn(SftpFailure.Kind.NO_SPACE, SftpFailure.Kind.PLAIN_FAILURE);
            }
        }
        System.getLogger(RealSftpTest.class.getName()).log(System.Logger.Level.INFO, "sftp-server status for a write to /dev/full: {0} (-1: not observed, a Windows server)", observed.get());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0786")
    @Test
    @DisplayName("S3-RO-07 S3-EL-01 an elevated upload and download through the whole adapter: with passwordless sudo the file is written by the SFTP server under sudo -n (it belongs to root) and read back; "
        + "without it the request is refused before anything is written; on Windows the administrator probe decides")
    void elevatedRoundTrip() throws IOException {
        RemoteScripts scripts = new RemoteScripts();
        io.github.jaeseongs95.opermand.app.remote.ElevationPlan plan = server.isWindows()
            ? new WindowsTargetPlatform(new WindowsCommandLineGrammar(), new WindowsCommandWrapper(scripts), new PythonSourceReceiver(scripts, new Sha256Digester(), new tools.jackson.databind.json.JsonMapper())).elevationPlan()
            : new io.github.jaeseongs95.opermand.app.remote.ElevationPlan.SudoNonInteractive(new io.github.jaeseongs95.opermand.app.remote.FixedRemoteCommand("sudo-probe", "sudo -n true"));
        String probe = plan instanceof io.github.jaeseongs95.opermand.app.remote.ElevationPlan.WindowsAdministratorCheck(var probeCommand) ? probeCommand.commandLine() : "sudo -n true";
        boolean allowed = server.exec(probe).exitStatus() == 0;
        byte[] content = "elevated bytes".getBytes(StandardCharsets.UTF_8);
        RemotePath file = path("elevated.bin");
        UploadRequest request = new UploadRequest(target, file, content.length, digester.digest(content), OverwriteMode.FAIL_IF_EXISTS,
            new FileAccess.Elevated(plan), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults());

        UploadResult result = transfer.upload(request, source(content), control());

        if (allowed) {
            assertThat(result).isInstanceOf(UploadResult.Published.class);
            if (!server.isWindows()) {
                assertThat(server.exec("stat -c %U \"$HOME/" + directoryName + "/elevated.bin\"").stdout().strip()).as("the SFTP server ran as root").isEqualTo("root");
            }
            java.io.ByteArrayOutputStream read = new java.io.ByteArrayOutputStream();
            DownloadResult fetched = transfer.download(new DownloadRequest(target, file, new FileAccess.Elevated(plan), new PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults()),
                data -> {
                    read.write(data, 0, data.length);
                    return new io.github.jaeseongs95.opermand.app.remote.SinkResult.Accepted();
                }, control());
            assertThat(fetched).isEqualTo(new DownloadResult.Fetched(content.length, digester.digest(content)));
            assertThat(read.toByteArray()).isEqualTo(content);
        } else {
            assertThat(result).isInstanceOf(UploadResult.Refused.class);
            assertThat(((UploadResult.Refused) result).code()).isIn(TransferErrorCode.PERMISSION_DENIED, TransferErrorCode.INVALID_REQUEST);
        }
    }
}
