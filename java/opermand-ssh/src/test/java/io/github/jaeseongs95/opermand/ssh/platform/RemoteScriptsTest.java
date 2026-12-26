package io.github.jaeseongs95.opermand.ssh.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.ssh.profile.TestFiles;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Pins the bytes of every fixed sentence the portal sends to a target (S3-TP-04, S3-TP-06). The sentences are data under {@code ssh/remote/}; what a target receives
 * must never change by accident, so the SHA-256 of each file (LF line breaks, UTF-8, as {@link RemoteScripts#text} returns it) is written in this test.
 *
 * <p><b>When a resource file changes, this test has to change with it</b>: compute the new hash of the file with LF line breaks, write it into {@link #PINNED}, and
 * review the receiver tests ({@code WindowsCommandWrapperTest}, {@code PythonSourceReceiverTest}) in the same change. The hashes are computed over the text after
 * CR LF has become LF, so a checkout that converts line breaks gives the same values.
 */
@VeridgerKind("SEC")
class RemoteScriptsTest {

    private static final Pattern MARK = Pattern.compile("@@([A-Z][A-Z0-9_]*)@@");

    /** The SHA-256 of the text of every file under ssh/remote/, by script. */
    private static final Map<RemoteScript, String> PINNED = Map.ofEntries(
        Map.entry(RemoteScript.WINDOWS_STDIN_READER, "2999491547b3d657c5db89c1922574b83ad3d81623afe683cfa0b9b7a862751a"),
        Map.entry(RemoteScript.WINDOWS_ERROR_REPORT, "2767bca413d3ffdbc11d350b2b9917d63b6ce63d93a697210fd15faf0615c1c1"),
        Map.entry(RemoteScript.WINDOWS_AUTOLOAD_OFF, "40a6def954cd3926e8e0275fa279697646377c1b6df73a6d421349c7fbbea16e"),
        Map.entry(RemoteScript.WINDOWS_IMPORT_MODULE, "ff283e519a9c93b30d1ab1e8945fda4cecb9fd4412eaf09f8f3f1346f7a5e17c"),
        Map.entry(RemoteScript.WINDOWS_WORKDIR, "62bec4a3e386bae3fb64a2aee67c0538f9d1a118f1cd1dad93e8e5ccd6650896"),
        Map.entry(RemoteScript.WINDOWS_WRAPPED_COMMAND, "83032b4bd7d8318cb2c6cf12d53cc4e192c2d39f3a8800f9cb04ce72c7517960"),
        Map.entry(RemoteScript.WINDOWS_COMMAND_RECEIVER, "b04fb40561ffc31799706954287f5129727f0ba1be7ae2e3dd19b337ee031732"),
        Map.entry(RemoteScript.WINDOWS_SOURCE_LAUNCHER, "a38cb669acb95c535624ce48902e5da5a5c1424fe5c9033eb6e1c4595428cd46"),
        Map.entry(RemoteScript.PYTHON_RECEIVER_POSIX, "608dbdebb1fee88ef2f57bd610324ceb27c7498b79022670b4d511f568515777"),
        Map.entry(RemoteScript.PYTHON_RECEIVER_WINDOWS, "552ad0a8791d06754beee2fe66b14ef50dc8c222566fe7a4f65d5d784963810e"));

    /** The marks each file holds; the Javadoc of {@link RemoteScript} lists the same names. */
    private static final Map<RemoteScript, Set<String>> MARKS = Map.ofEntries(
        Map.entry(RemoteScript.WINDOWS_STDIN_READER, Set.of()),
        Map.entry(RemoteScript.WINDOWS_ERROR_REPORT, Set.of()),
        Map.entry(RemoteScript.WINDOWS_AUTOLOAD_OFF, Set.of()),
        Map.entry(RemoteScript.WINDOWS_IMPORT_MODULE, Set.of("MODULE")),
        Map.entry(RemoteScript.WINDOWS_WORKDIR, Set.of("IMPORT_MANAGEMENT")),
        Map.entry(RemoteScript.WINDOWS_WRAPPED_COMMAND, Set.of("PRELUDE", "COMMAND", "ERROR_REPORT")),
        Map.entry(RemoteScript.WINDOWS_COMMAND_RECEIVER, Set.of("STDIN_READER", "BUFFER_LENGTH", "BYTE_COUNT", "WORKDIR_BYTES", "SHA256", "PRELUDE", "ERROR_REPORT")),
        Map.entry(RemoteScript.WINDOWS_SOURCE_LAUNCHER, Set.of("STDIN_READER", "INTERPRETER_BASE64", "ARGUMENTS_BASE64")),
        Map.entry(RemoteScript.PYTHON_RECEIVER_POSIX, Set.of()),
        Map.entry(RemoteScript.PYTHON_RECEIVER_WINDOWS, Set.of()));

    private final RemoteScripts scripts = new RemoteScripts();

    @VeridgerCase("SSH_PORTAL-TC-SEC-0721")
    @Test
    @DisplayName("S3-TP-04 고정 원문 10개 파일의 SHA-256(LF·UTF-8 기준)이 시험에 고정된 값과 같다")
    void everyScriptHasItsPinnedHash() {
        for (RemoteScript script : RemoteScript.values()) {
            assertThat(sha256(scripts.text(script))).as("sha256 of %s", script.resourceName()).isEqualTo(PINNED.get(script));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0722")
    @Test
    @DisplayName("S3-TP-04 고정 표와 표시 표가 RemoteScript 값 전부를 정확히 한 번씩 덮는다(enum에 없는 파일·표에 없는 값 없음)")
    void tablesCoverEveryScriptOnce() {
        assertThat(PINNED.keySet()).containsExactlyInAnyOrder(RemoteScript.values());
        assertThat(MARKS.keySet()).containsExactlyInAnyOrder(RemoteScript.values());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0723")
    @Test
    @DisplayName("S3-TP-04 enum이 가진 파일 이름은 서로 다르고 모두 classpath ssh/remote/ 에서 읽히며 text()와 같다")
    void everyNamedResourceIsReadable() throws IOException {
        Set<String> names = new HashSet<>();
        for (RemoteScript script : RemoteScript.values()) {
            assertThat(names.add(script.resourceName())).as("unique name %s", script.resourceName()).isTrue();
            try (InputStream in = RemoteScripts.class.getClassLoader().getResourceAsStream("ssh/remote/" + script.resourceName())) {
                assertThat(in).as("resource %s", script.resourceName()).isNotNull();
                String stored = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
                assertThat(stored).as("no byte order mark in %s", script.resourceName()).doesNotStartWith("\uFEFF");
                assertThat(scripts.text(script)).isEqualTo(stored).isNotBlank();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0724")
    @Test
    @DisplayName("S3-TP-04 text()는 CR이 없고 줄바꿈 하나로 끝나며 line()은 그 마지막 줄바꿈만 뺀다")
    void textUsesLfAndLineDropsTheFinalBreak() {
        for (RemoteScript script : RemoteScript.values()) {
            String text = scripts.text(script);
            assertThat(text).as(script.resourceName()).doesNotContain("\r").endsWith("\n");
            assertThat(scripts.line(script)).as(script.resourceName()).isEqualTo(text.substring(0, text.length() - 1));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0725")
    @Test
    @DisplayName("S3-TP-04 각 파일의 @@표시@@ 이름이 RemoteScript Javadoc이 적은 이름과 정확히 같다")
    void marksOfEveryFileAreTheDocumentedOnes() {
        for (RemoteScript script : RemoteScript.values()) {
            Set<String> found = new HashSet<>();
            Matcher matcher = MARK.matcher(scripts.text(script));
            while (matcher.find()) {
                found.add(matcher.group(1));
            }
            assertThat(found).as("marks of %s", script.resourceName()).isEqualTo(MARKS.get(script));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0726")
    @Test
    @DisplayName("S3-TP-06 Python 수신기 두 파일은 명령 줄에 실리므로 인쇄 가능한 ASCII·TAB·CR·LF만 있다")
    void pythonReceiversAreAsciiForTheCommandLine() {
        for (RemoteScript script : List.of(RemoteScript.PYTHON_RECEIVER_POSIX, RemoteScript.PYTHON_RECEIVER_WINDOWS)) {
            assertThat(scripts.text(script)).as(script.resourceName()).matches("[\\t\\r\\n\\x20-\\x7e]+");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0727")
    @Test
    @DisplayName("S3-TP-04 fill은 표시를 값으로 바꾸고 마지막 줄바꿈을 붙이지 않는다")
    void fillReplacesTheMarks() {
        String filled = scripts.fill(RemoteScript.WINDOWS_IMPORT_MODULE, Map.of("MODULE", "Some.Module"));
        assertThat(filled).contains("'Modules','Some.Module','Some.Module.psd1'").doesNotContain("@@").doesNotEndWith("\n");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0728")
    @Test
    @DisplayName("S3-TP-04 fill은 한 번만 훑는다: 값 안의 @@표시@@·$1·역슬래시는 다른 표시로 번지지 않고 그대로 들어간다")
    void fillNeverRescansAValue() {
        String hostile = "@@ERROR_REPORT@@ $1 \\ ${x} @@PRELUDE@@";
        String filled = scripts.fill(RemoteScript.WINDOWS_WRAPPED_COMMAND, Map.of("PRELUDE", "", "COMMAND", hostile, "ERROR_REPORT", "REPORT-ONCE;"));
        assertThat(filled).contains(hostile);
        assertThat(filled.split("REPORT-ONCE;", -1)).as("the real error report is filled once").hasSize(2);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0729")
    @Test
    @DisplayName("S3-TP-04 fill은 값이 없는 표시와 표시가 없는 값을 호출자 실수로 거절한다")
    void fillRefusesAMissingOrAnUnusedValue() {
        assertThatThrownBy(() -> scripts.fill(RemoteScript.WINDOWS_IMPORT_MODULE, Map.of())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("MODULE");
        assertThatThrownBy(() -> scripts.fill(RemoteScript.WINDOWS_IMPORT_MODULE, Map.of("MODULE", "M", "EXTRA", "x")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("EXTRA");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0730")
    @Test
    @DisplayName("S3-TP-04 exactly 10 fixed resources exist with zero GZipStream and dollar/quote-free stdin-reader and source-launcher")
    void remoteResourcesHaveNoGzipStubOrShellMetachars() {
        assertThat(RemoteScript.values()).hasSize(10);
        for (RemoteScript script : RemoteScript.values()) {
            assertThat(scripts.text(script)).as(script.resourceName()).doesNotContainIgnoringCase("GZipStream");
        }
        for (RemoteScript script : List.of(RemoteScript.WINDOWS_STDIN_READER, RemoteScript.WINDOWS_SOURCE_LAUNCHER)) {
            assertThat(scripts.line(script)).as(script.resourceName()).doesNotContainPattern("[\"$`%\\r\\n]");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0731")
    @Test
    @DisplayName("command-receiver, source-launcher, and python-receiver-windows enforce strict UTF-8, BOM rejection, exact arg/key checks, and exit 125")
    void directTemplatesEnforceStrictValidationAndDisposal() {
        String receiver = scripts.line(RemoteScript.WINDOWS_COMMAND_RECEIVER);
        assertThat(receiver)
            .contains("$ErrorActionPreference='Stop';")
            .contains("$u=[Text.UTF8Encoding]::new($false,$true);")
            .contains("if($source -and $source[0] -eq 65279){exit 125};")
            .contains("if(@@WORKDIR_BYTES@@ -gt 0){$w=$u.GetString($b,0,@@WORKDIR_BYTES@@);if($w -and $w[0] -eq 65279){exit 125}};")
            .contains("$stage=1;$code=[ScriptBlock]::Create($source);")
            .contains("exit 125");

        String launcher = scripts.line(RemoteScript.WINDOWS_SOURCE_LAUNCHER);
        assertThat(launcher)
            .doesNotContainPattern("[\"$`%\\r\\n]")
            .doesNotContainIgnoringCase("scriptblock")
            .contains("Set-Variable ErrorActionPreference 'Stop' -Scope Local")
            .contains("Set-Variable PSModuleAutoLoadingPreference 'None' -Scope Local")
            .contains("[Text.UTF8Encoding]::new([bool]0,[bool]1).GetString")
            .contains(".Kill()")
            .contains(".WaitForExit(2000)")
            .contains(".Dispose()")
            .contains("exit 125");

        String winPy = scripts.text(RemoteScript.PYTHON_RECEIVER_WINDOWS);
        assertThat(winPy)
            .contains("if len(sys.argv)!=3: raise ValueError()")
            .contains("set(v)!=set(('sourceBytes','sourceSha256','argv','cwd','elevate'))");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0732")
    @Test
    @Tag("windows-only")
    @Timeout(120)
    @DisplayName("PowerShell 5.1 command-receiver rejects empty, short, extra, tampered-SHA, BOM, invalid-UTF-8, and bad-workdir payloads with exit 125")
    void windowsCommandReceiverRejectsMalformedPayloadsAndBom(@TempDir Path tempDir) throws IOException, InterruptedException {
        String psExe = TestFiles.resolveWindowsSystemExecutable("System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        String errReport = scripts.line(RemoteScript.WINDOWS_ERROR_REPORT);
        byte[] okScript = "Write-Output 'VALID_OK'".getBytes(StandardCharsets.UTF_8);
        byte[] koScript = "[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false);Write-Output '한글OK'".getBytes(StandardCharsets.UTF_8);
        byte[] bomOnly = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] bomAndScript = concat(bomOnly, okScript);
        byte[] workdirBytes = tempDir.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8);
        byte[] okWithWorkdirCmd = "Get-Location | ForEach-Object { Write-Output ('WD=' + $_.Path) }".getBytes(StandardCharsets.UTF_8);
        byte[] okWithWorkdirFrame = concat(workdirBytes, okWithWorkdirCmd);
        String workdirPrelude = scripts.fill(RemoteScript.WINDOWS_WORKDIR, Map.of(
            "IMPORT_MANAGEMENT", scripts.fill(RemoteScript.WINDOWS_IMPORT_MODULE, Map.of("MODULE", "Microsoft.PowerShell.Management"))
        ));
        byte[] bomWorkdirFrame = concat(concat(bomOnly, workdirBytes), okScript);
        byte[] badWorkdirUtf8Frame = concat(new byte[] {(byte) 0xC0, (byte) 0xAF}, okScript);

        record ReceiverCase(byte[] frame, int declaredCount, int workdirLen, String expectedSha, String prelude, int expectedExit, String stdoutContains, boolean expectStderr) {
        }

        Map<String, ReceiverCase> cases = new LinkedHashMap<>();
        cases.put("empty", new ReceiverCase(new byte[0], 1, 0, sha256(okScript), "", 125, null, false));
        cases.put("short-stdin", new ReceiverCase(new byte[] {'a'}, 2, 0, sha256(new byte[] {'a', 'b'}), "", 125, null, false));
        cases.put("extra-byte", new ReceiverCase(concat(okScript, new byte[] {'!'}), okScript.length, 0, sha256(okScript), "", 125, null, false));
        cases.put("sha-mismatch", new ReceiverCase(okScript, okScript.length, 0, "0".repeat(64), "", 125, null, false));
        cases.put("bom-only", new ReceiverCase(bomOnly, bomOnly.length, 0, sha256(bomOnly), "", 125, null, false));
        cases.put("bom-script", new ReceiverCase(bomAndScript, bomAndScript.length, 0, sha256(bomAndScript), "", 125, null, false));
        cases.put("bom-workdir", new ReceiverCase(bomWorkdirFrame, bomWorkdirFrame.length, bomOnly.length + workdirBytes.length, sha256(bomWorkdirFrame), workdirPrelude, 125, null, false));
        cases.put("fffe", new ReceiverCase(new byte[] {(byte) 0xFF, (byte) 0xFE}, 2, 0, sha256(new byte[] {(byte) 0xFF, (byte) 0xFE}), "", 125, null, true));
        cases.put("feff", new ReceiverCase(new byte[] {(byte) 0xFE, (byte) 0xFF}, 2, 0, sha256(new byte[] {(byte) 0xFE, (byte) 0xFF}), "", 125, null, true));
        cases.put("utf32le", new ReceiverCase(new byte[] {(byte) 0xFF, (byte) 0xFE, 0, 0}, 4, 0, sha256(new byte[] {(byte) 0xFF, (byte) 0xFE, 0, 0}), "", 125, null, true));
        cases.put("bad-80", new ReceiverCase(new byte[] {(byte) 0x80}, 1, 0, sha256(new byte[] {(byte) 0x80}), "", 125, null, true));
        cases.put("overlong-c0af", new ReceiverCase(new byte[] {(byte) 0xC0, (byte) 0xAF}, 2, 0, sha256(new byte[] {(byte) 0xC0, (byte) 0xAF}), "", 125, null, true));
        cases.put("bad-workdir-utf8", new ReceiverCase(badWorkdirUtf8Frame, badWorkdirUtf8Frame.length, 2, sha256(badWorkdirUtf8Frame), workdirPrelude, 125, null, true));
        byte[] noSuchCmd = "NoSuchCmd-OpermandTest-999".getBytes(StandardCharsets.UTF_8);
        cases.put("no-such-cmd", new ReceiverCase(noSuchCmd, noSuchCmd.length, 0, sha256(noSuchCmd), "", 1, null, true));
        cases.put("ok-ko", new ReceiverCase(koScript, koScript.length, 0, sha256(koScript), "", 0, "한글OK", false));
        cases.put("ok-with-workdir", new ReceiverCase(okWithWorkdirFrame, okWithWorkdirFrame.length, workdirBytes.length, sha256(okWithWorkdirFrame), workdirPrelude, 0, "WD=" + tempDir.toAbsolutePath(), false));
        byte[] exit42 = "exit 42".getBytes(StandardCharsets.UTF_8);
        cases.put("exit-42", new ReceiverCase(exit42, exit42.length, 0, sha256(exit42), "", 42, null, false));

        for (Map.Entry<String, ReceiverCase> entry : cases.entrySet()) {
            ReceiverCase tc = entry.getValue();
            TestFiles.HelperProcessStreams res = runCommandReceiver(psExe, errReport, tc.frame(), tc.declaredCount(), tc.workdirLen(), tc.expectedSha(), tc.prelude());
            assertThat(res.finished()).as("case %s finished; err=%s", entry.getKey(), res.stderr()).isTrue();
            assertThat(res.exitCode()).as("case %s exit=%d; out=%s err=%s", entry.getKey(), tc.expectedExit(), res.stdout(), res.stderr()).isEqualTo(tc.expectedExit());
            if (tc.stdoutContains() != null) {
                assertThat(res.stdout()).as("case %s stdout", entry.getKey()).contains(tc.stdoutContains());
            }
            if (tc.expectStderr()) {
                assertThat(res.stderr()).as("case %s stderr expected", entry.getKey()).isNotBlank();
            } else {
                assertThat(res.stderr()).as("case %s stderr must be empty", entry.getKey()).isEmpty();
            }
            if (entry.getKey().startsWith("bom-")) {
                assertThat(res.stderr()).as("case %s must reject BOM at decode time", entry.getKey()).doesNotContain("CommandNotFoundException");
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0733")
    @Test
    @Tag("windows-only")
    @Timeout(120)
    @DisplayName("PowerShell 5.1 stdin-reader handles 9B, 0B, NUL, closed pipe, and 20KB streams cleanly with empty stderr, and launcher exits 125 with stderr on broken pipe")
    void windowsStdinReaderAndLauncherHandleEofAndBrokenPipe(@TempDir Path tempDir) throws IOException, InterruptedException {
        String psExe = TestFiles.resolveWindowsSystemExecutable("System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        String cmdExe = TestFiles.resolveWindowsSystemExecutable("System32", "cmd.exe");
        String safePsExe = TestFiles.requireSafeCmdPath(Path.of(psExe), "powershell");
        String readerScript = "$ErrorActionPreference='Stop';"
            + scripts.line(RemoteScript.WINDOWS_STDIN_READER)
            + "\n$b=[byte[]]::new(4096);$m=[IO.MemoryStream]::new();try{while(($n=[SshApproval.Stdin]::Read($b,0,$b.Length)) -gt 0){$m.Write($b,0,$n)};"
            + "$a=$m.ToArray();$h=[Security.Cryptography.SHA256]::Create();try{$d=([BitConverter]::ToString($h.ComputeHash($a)) -replace '-').ToLowerInvariant()}finally{$h.Dispose()};"
            + "Write-Output ('READ='+$a.Length+' SHA='+$d)}finally{$m.Dispose()}";
        Path readerFile = Files.writeString(tempDir.resolve("reader.ps1"), readerScript, StandardCharsets.UTF_8);
        String safeReader = TestFiles.requireSafeCmdPath(readerFile, "reader");

        byte[] nine = "HELLO_EOF".getBytes(StandardCharsets.US_ASCII);
        byte[] empty = new byte[0];
        byte[] big = new byte[20_000];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) (i & 0xFF);
        }

        Path okFile = Files.write(tempDir.resolve("ok.bin"), nine);
        Path zeroFile = Files.write(tempDir.resolve("zero.bin"), empty);
        Path bigFile = Files.write(tempDir.resolve("big.bin"), big);
        int wrapperIndex = 0;
        for (Map.Entry<String, byte[]> entry : Map.of(
            TestFiles.requireSafeCmdPath(okFile, "ok"), nine,
            TestFiles.requireSafeCmdPath(zeroFile, "zero"), empty,
            TestFiles.requireSafeCmdPath(bigFile, "big"), big,
            "NUL", empty
        ).entrySet()) {
            String redirectTarget = "NUL".equals(entry.getKey()) ? "NUL" : "\"" + entry.getKey() + "\"";
            Path wrapper = Files.writeString(
                tempDir.resolve("stdin-wrapper-" + (wrapperIndex++) + ".cmd"),
                "@echo off\r\n\"" + safePsExe + "\" -NoLogo -NoProfile -NonInteractive -File \"" + safeReader + "\" < " + redirectTarget + "\r\n",
                StandardCharsets.UTF_8
            );
            TestFiles.HelperProcessStreams res = TestFiles.runHelperProcessSeparateStreams(
                new ProcessBuilder(cmdExe, "/d", "/c", wrapper.toAbsolutePath().toString()),
                new byte[0],
                20
            );
            assertThat(res.finished()).as("stdin %s finished; err=%s", entry.getKey(), res.stderr()).isTrue();
            assertThat(res.exitCode()).as("stdin %s exit=0; err=%s", entry.getKey(), res.stderr()).isZero();
            assertThat(res.stderr()).as("stdin %s stderr must be empty", entry.getKey()).isEmpty();
            assertThat(res.stdout()).contains("READ=" + entry.getValue().length + " SHA=" + sha256(entry.getValue()));
        }

        for (byte[] pipeData : List.of(empty, big)) {
            TestFiles.HelperProcessStreams pipeRes = TestFiles.runHelperProcessSeparateStreams(
                new ProcessBuilder(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-File", readerFile.toAbsolutePath().toString()),
                pipeData,
                20
            );
            assertThat(pipeRes.finished()).as("pipe len=%d finished; err=%s", pipeData.length, pipeRes.stderr()).isTrue();
            assertThat(pipeRes.exitCode()).isZero();
            assertThat(pipeRes.stderr()).as("pipe len=%d stderr must be empty", pipeData.length).isEmpty();
            assertThat(pipeRes.stdout()).contains("READ=" + pipeData.length + " SHA=" + sha256(pipeData));
        }

        String launcher = scripts.fill(RemoteScript.WINDOWS_SOURCE_LAUNCHER, Map.of(
            "STDIN_READER", scripts.line(RemoteScript.WINDOWS_STDIN_READER),
            "INTERPRETER_BASE64", Base64.getEncoder().encodeToString(cmdExe.getBytes(StandardCharsets.UTF_8)),
            "ARGUMENTS_BASE64", Base64.getEncoder().encodeToString("/d /c exit 0".getBytes(StandardCharsets.UTF_8))
        ));
        TestFiles.HelperProcessStreams brokenPipe = TestFiles.runHelperProcessSeparateStreams(
            new ProcessBuilder(cmdExe, "/d", "/c", "powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", launcher),
            new byte[128 * 1024],
            20
        );
        assertThat(brokenPipe.finished()).as("launcher broken pipe finished; err=%s", brokenPipe.stderr()).isTrue();
        assertThat(brokenPipe.exitCode()).as("launcher broken pipe must exit 125; out=%s err=%s", brokenPipe.stdout(), brokenPipe.stderr()).isEqualTo(125);
        assertThat(brokenPipe.stderr()).as("launcher broken pipe must report error on stderr").isNotBlank();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0734")
    @Test
    @DisplayName("TestFiles.requireSafeCmdPath rejects cmd.exe metacharacters including parentheses and control chars")
    void requireSafeCmdPathRejectsMetacharactersAndParentheses() {
        for (String bad : List.of("a&b", "a|b", "a^b", "a<b>c", "a%b", "a!b", "a\"b", "a(b)", "a;b", "a,b", "a=b", "a\tb")) {
            assertThatThrownBy(() -> TestFiles.requireSafeCmdPath(Path.of("dir", bad), "test"))
                .as("unsafe char in %s", bad)
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private TestFiles.HelperProcessStreams runCommandReceiver(String psExe, String errReport, byte[] stdinBytes,
                                                              int declaredCount, int workdirLen, String expectedSha, String prelude)
            throws IOException, InterruptedException {
        String receiver = scripts.fill(RemoteScript.WINDOWS_COMMAND_RECEIVER, Map.of(
            "STDIN_READER", scripts.line(RemoteScript.WINDOWS_STDIN_READER),
            "BUFFER_LENGTH", Integer.toString(declaredCount + 1),
            "BYTE_COUNT", Integer.toString(declaredCount),
            "WORKDIR_BYTES", Integer.toString(workdirLen),
            "SHA256", expectedSha,
            "PRELUDE", prelude,
            "ERROR_REPORT", errReport
        ));
        String encoded = Base64.getEncoder().encodeToString(receiver.getBytes(StandardCharsets.UTF_16LE));
        return TestFiles.runHelperProcessSeparateStreams(
            new ProcessBuilder(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded),
            stdinBytes,
            15
        );
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] out = new byte[first.length + second.length];
        System.arraycopy(first, 0, out, 0, first.length);
        System.arraycopy(second, 0, out, first.length, second.length);
        return out;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java platform has SHA-256", e);
        }
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java platform has SHA-256", e);
        }
    }
}
