package io.github.jaeseongs95.opermand.ssh.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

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
        Map.entry(RemoteScript.WINDOWS_STDIN_READER, "183ed3d701a383e4d9c07d6ea4bebf6ce543bcbcf08d1ba82049101eb6f35238"),
        Map.entry(RemoteScript.WINDOWS_ERROR_REPORT, "2767bca413d3ffdbc11d350b2b9917d63b6ce63d93a697210fd15faf0615c1c1"),
        Map.entry(RemoteScript.WINDOWS_AUTOLOAD_OFF, "40a6def954cd3926e8e0275fa279697646377c1b6df73a6d421349c7fbbea16e"),
        Map.entry(RemoteScript.WINDOWS_IMPORT_MODULE, "ff283e519a9c93b30d1ab1e8945fda4cecb9fd4412eaf09f8f3f1346f7a5e17c"),
        Map.entry(RemoteScript.WINDOWS_WORKDIR, "007b0e30e2c08cbbfaaac189d5f0e8d02657e243e3664fe030479cf9c1e15874"),
        Map.entry(RemoteScript.WINDOWS_WRAPPED_COMMAND, "83032b4bd7d8318cb2c6cf12d53cc4e192c2d39f3a8800f9cb04ce72c7517960"),
        Map.entry(RemoteScript.WINDOWS_COMMAND_RECEIVER, "79cebd4ac2e8150edbc0f38e187e1b299bb5a4b3eb630c587f79dd1d009dbf79"),
        Map.entry(RemoteScript.WINDOWS_RECEIVER_STUB, "aba2a3ae95c88713e97a7867310c2fdda85163896a6772fecbc0ab4c04820c2e"),
        Map.entry(RemoteScript.WINDOWS_SOURCE_LAUNCHER, "ba2368bacb35c7c76e8fca00780e845d139039177758c7bfc4cf4c307ad7b496"),
        Map.entry(RemoteScript.WINDOWS_SOURCE_BOOTSTRAP, "141633166826db946bf99a8e3ab79a96d9bfbad9123bbbc67067ba8c7a4e9520"),
        Map.entry(RemoteScript.PYTHON_RECEIVER_POSIX, "608dbdebb1fee88ef2f57bd610324ceb27c7498b79022670b4d511f568515777"),
        Map.entry(RemoteScript.PYTHON_RECEIVER_WINDOWS, "4f09ead4530cdcb184aa8353eb4a9b1966329cfb48964f118b5abef243ae2629"));

    /** The marks each file holds; the Javadoc of {@link RemoteScript} lists the same names. */
    private static final Map<RemoteScript, Set<String>> MARKS = Map.ofEntries(
        Map.entry(RemoteScript.WINDOWS_STDIN_READER, Set.of()),
        Map.entry(RemoteScript.WINDOWS_ERROR_REPORT, Set.of()),
        Map.entry(RemoteScript.WINDOWS_AUTOLOAD_OFF, Set.of()),
        Map.entry(RemoteScript.WINDOWS_IMPORT_MODULE, Set.of("MODULE")),
        Map.entry(RemoteScript.WINDOWS_WORKDIR, Set.of("IMPORT_MANAGEMENT", "WORKDIR_BASE64")),
        Map.entry(RemoteScript.WINDOWS_WRAPPED_COMMAND, Set.of("PRELUDE", "COMMAND", "ERROR_REPORT")),
        Map.entry(RemoteScript.WINDOWS_COMMAND_RECEIVER, Set.of("STDIN_READER", "BUFFER_LENGTH", "BYTE_COUNT", "SHA256", "PRELUDE", "ERROR_REPORT")),
        Map.entry(RemoteScript.WINDOWS_RECEIVER_STUB, Set.of("PACKED", "ERROR_REPORT")),
        Map.entry(RemoteScript.WINDOWS_SOURCE_LAUNCHER, Set.of("STDIN_READER", "INTERPRETER_BASE64", "ARGUMENTS", "ERROR_REPORT")),
        Map.entry(RemoteScript.WINDOWS_SOURCE_BOOTSTRAP, Set.of("PACKED")),
        Map.entry(RemoteScript.PYTHON_RECEIVER_POSIX, Set.of()),
        Map.entry(RemoteScript.PYTHON_RECEIVER_WINDOWS, Set.of()));

    private final RemoteScripts scripts = new RemoteScripts();

    @VeridgerCase("SSH_PORTAL-TC-SEC-0721")
    @Test
    @DisplayName("S3-TP-04 고정 원문 12개 파일의 SHA-256(LF·UTF-8 기준)이 시험에 고정된 값과 같다")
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
                assertThat(stored).as("no byte order mark in %s", script.resourceName()).doesNotStartWith("﻿");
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
    @DisplayName("S3-TP-04 gzipBase64는 풀면 원문 UTF-8과 같고 base64 문자만 낸다")
    void gzipBase64UnpacksToTheText() throws IOException {
        String text = "한글 😀 'quote' \"double\" $x `y` %PATH% !X!\r\n" + "x".repeat(3000);
        String packed = scripts.gzipBase64(text);
        assertThat(packed).matches("[A-Za-z0-9+/]+={0,2}");
        try (GZIPInputStream gunzip = new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(packed)))) {
            assertThat(new String(gunzip.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(text);
        }
        assertThat(packed.length()).as("repeated text packs smaller").isLessThan(text.length());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0731")
    @Test
    @DisplayName("stub, bootstrap, and command-receiver enforce ErrorActionPreference=Stop, strict UTF-8, BOM rejection, empty/truncation guards, nested disposal, and exit 125")
    void stubAndBootstrapEnforceStrictUtf8DisposalAndExit125() {
        String stub = scripts.line(RemoteScript.WINDOWS_RECEIVER_STUB);
        assertThat(stub)
            .startsWith("$ErrorActionPreference='Stop';")
            .contains("[IO.StreamReader]::new($z,[Text.UTF8Encoding]::new(0,1),0)")
            .contains("finally{$r.Dispose()}")
            .contains("finally{$z.Dispose()}")
            .contains("finally{$m.Dispose()}")
            .contains("if(!$s -or $s[0] -eq 65279){exit 125}")
            .contains("exit 125");

        String bootstrap = scripts.line(RemoteScript.WINDOWS_SOURCE_BOOTSTRAP);
        assertThat(bootstrap)
            .contains("Set-Variable ErrorActionPreference 'Stop' -Scope Local")
            .contains("[IO.StreamReader]::new((Get-Variable g -ValueOnly),[Text.UTF8Encoding]::new([bool]0,[bool]1),[bool]0)")
            .contains("finally{(Get-Variable r -ValueOnly).Dispose()}")
            .contains("finally{(Get-Variable g -ValueOnly).Dispose()}")
            .contains("finally{(Get-Variable m -ValueOnly).Dispose()}")
            .contains("-eq 65279")
            .contains("-cne (Get-Variable s1 -ValueOnly)")
            .contains("[Text.Encoding]::UTF8.GetByteCount((Get-Variable s0 -ValueOnly))")
            .contains("&([scriptblock]::Create((Get-Variable s0 -ValueOnly)))")
            .contains("catch{[Console]::Error.WriteLine('Source launcher bootstrap failed');exit 125}");

        String receiver = scripts.line(RemoteScript.WINDOWS_COMMAND_RECEIVER);
        assertThat(receiver).contains("if($source -and $source[0] -eq 65279){exit 125};$stage=1;");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0732")
    @Test
    @Tag("windows-only")
    @Timeout(120)
    @DisplayName("PowerShell 5.1 rejects empty, truncated, corrupt, BOM, and invalid-UTF-8 payloads in stub, bootstrap, and command-receiver with exit 125")
    void windowsPowerShellTemplatesRejectMalformedPayloadsAndBom(@org.junit.jupiter.api.io.TempDir Path tempDir) throws IOException, InterruptedException {
        String psExe = TestFiles.resolveWindowsSystemExecutable("System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        String errReport = scripts.line(RemoteScript.WINDOWS_ERROR_REPORT);
        byte[] okScript = "Write-Output 'VALID_OK'".getBytes(StandardCharsets.UTF_8);
        byte[] koScript = "[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false);Write-Output '한글OK'".getBytes(StandardCharsets.UTF_8);
        byte[] okGz = gzipBytes(okScript);
        byte[] badCrc = okGz.clone();
        badCrc[badCrc.length - 8] ^= 1;
        byte[] badIsize = okGz.clone();
        badIsize[badIsize.length - 1] ^= 1;
        byte[] plusOne = new byte[okGz.length + 1];
        System.arraycopy(okGz, 0, plusOne, 0, okGz.length);
        byte[] trunc16 = java.util.Arrays.copyOf(okGz, 16);
        byte[] trunc26 = java.util.Arrays.copyOf(okGz, Math.min(26, okGz.length - 9));
        byte[] truncMinus8 = java.util.Arrays.copyOf(okGz, okGz.length - 8);
        byte[] truncMinus1 = java.util.Arrays.copyOf(okGz, okGz.length - 1);
        byte[] bomOnly = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] bomAndScript = concat(bomOnly, okScript);
        byte[] concatGzip = concat(gzipBytes("Write-Output 'ONE';".getBytes(StandardCharsets.UTF_8)), gzipBytes("Write-Output 'TWO'".getBytes(StandardCharsets.UTF_8)));

        Map<String, String> stubCases = new java.util.LinkedHashMap<>();
        stubCases.put("empty", "");
        stubCases.put("h4si", "H4sI");
        stubCases.put("trunc16", Base64.getEncoder().encodeToString(trunc16));
        stubCases.put("trunc26", Base64.getEncoder().encodeToString(trunc26));
        stubCases.put("empty-gz", "H4sIAAAAAAAEAwAAAAAAAA==");
        stubCases.put("bad-crc", Base64.getEncoder().encodeToString(badCrc));
        stubCases.put("bad-isize", Base64.getEncoder().encodeToString(badIsize));
        stubCases.put("bom-only", Base64.getEncoder().encodeToString(gzipBytes(bomOnly)));
        stubCases.put("bom-script", Base64.getEncoder().encodeToString(gzipBytes(bomAndScript)));
        stubCases.put("fffe", Base64.getEncoder().encodeToString(gzipBytes(new byte[] {(byte) 0xFF, (byte) 0xFE})));
        stubCases.put("feff", Base64.getEncoder().encodeToString(gzipBytes(new byte[] {(byte) 0xFE, (byte) 0xFF})));
        stubCases.put("utf32le", Base64.getEncoder().encodeToString(gzipBytes(new byte[] {(byte) 0xFF, (byte) 0xFE, 0, 0})));
        stubCases.put("bad-80", Base64.getEncoder().encodeToString(gzipBytes(new byte[] {(byte) 0x80})));
        stubCases.put("overlong-c0af", Base64.getEncoder().encodeToString(gzipBytes(new byte[] {(byte) 0xC0, (byte) 0xAF})));
        stubCases.put("no-such-cmd", Base64.getEncoder().encodeToString(gzipBytes("NoSuchCmd-OpermandTest-999".getBytes(StandardCharsets.UTF_8))));
        stubCases.put("ok-ko", Base64.getEncoder().encodeToString(gzipBytes(koScript)));
        stubCases.put("exit-42", Base64.getEncoder().encodeToString(gzipBytes("exit 42".getBytes(StandardCharsets.UTF_8))));

        Map<String, String> stubScripts = new java.util.LinkedHashMap<>();
        stubCases.forEach((k, v) -> stubScripts.put(k, scripts.fill(RemoteScript.WINDOWS_RECEIVER_STUB, Map.of("PACKED", v, "ERROR_REPORT", errReport))));
        Map<String, TestFiles.HelperProcessStreams> stubResults = runPowershellBatch(psExe, tempDir.resolve("stub"), stubScripts);
        for (String key : stubCases.keySet()) {
            TestFiles.HelperProcessStreams res = stubResults.get(key);
            assertThat(res).as("stub %s result present", key).isNotNull();
            if ("ok-ko".equals(key)) {
                assertThat(res.exitCode()).as("stub ok-ko; err=%s", res.stderr()).isZero();
                assertThat(res.stdout()).contains("한글OK");
            } else if ("exit-42".equals(key)) {
                assertThat(res.exitCode()).isEqualTo(42);
            } else {
                assertThat(res.exitCode()).as("stub %s exit=125; out=%s err=%s", key, res.stdout(), res.stderr()).isEqualTo(125);
                if (key.startsWith("bom-")) {
                    assertThat(res.stderr()).as("stub %s must reject BOM at decode time", key).doesNotContain("CommandNotFoundException");
                }
            }
        }

        Map<String, String> bootCases = new java.util.LinkedHashMap<>();
        bootCases.put("empty", "");
        bootCases.put("h4si", "H4sI");
        bootCases.put("trunc-minus8", Base64.getEncoder().encodeToString(truncMinus8));
        bootCases.put("trunc-minus1", Base64.getEncoder().encodeToString(truncMinus1));
        bootCases.put("plus-one", Base64.getEncoder().encodeToString(plusOne));
        bootCases.put("concat-gz", Base64.getEncoder().encodeToString(concatGzip));
        bootCases.put("empty-gz", "H4sIAAAAAAAEAwAAAAAAAA==");
        bootCases.put("bad-crc", Base64.getEncoder().encodeToString(badCrc));
        bootCases.put("bad-isize", Base64.getEncoder().encodeToString(badIsize));
        bootCases.put("bom-only", Base64.getEncoder().encodeToString(gzipBytes(bomOnly)));
        bootCases.put("bom-script", Base64.getEncoder().encodeToString(gzipBytes(bomAndScript)));
        bootCases.put("fffe", Base64.getEncoder().encodeToString(gzipBytes(new byte[] {(byte) 0xFF, (byte) 0xFE})));
        bootCases.put("bad-80", Base64.getEncoder().encodeToString(gzipBytes(new byte[] {(byte) 0x80})));
        bootCases.put("overlong-c0af", Base64.getEncoder().encodeToString(gzipBytes(new byte[] {(byte) 0xC0, (byte) 0xAF})));
        bootCases.put("no-such-cmd", Base64.getEncoder().encodeToString(gzipBytes("NoSuchCmd-OpermandTest-999".getBytes(StandardCharsets.UTF_8))));
        bootCases.put("ok-ko", Base64.getEncoder().encodeToString(gzipBytes(koScript)));
        bootCases.put("exit-127", Base64.getEncoder().encodeToString(gzipBytes("exit 127".getBytes(StandardCharsets.UTF_8))));

        Map<String, String> bootScripts = new java.util.LinkedHashMap<>();
        bootCases.forEach((k, v) -> bootScripts.put(k, scripts.fill(RemoteScript.WINDOWS_SOURCE_BOOTSTRAP, Map.of("PACKED", v))));
        Map<String, TestFiles.HelperProcessStreams> bootResults = runPowershellBatch(psExe, tempDir.resolve("boot"), bootScripts);
        for (String key : bootCases.keySet()) {
            TestFiles.HelperProcessStreams res = bootResults.get(key);
            assertThat(res).as("bootstrap %s result present", key).isNotNull();
            if ("ok-ko".equals(key)) {
                assertThat(res.exitCode()).as("boot ok-ko; err=%s", res.stderr()).isZero();
                assertThat(res.stdout()).contains("한글OK");
                assertThat(res.stderr()).isEmpty();
            } else if ("exit-127".equals(key)) {
                assertThat(res.exitCode()).isEqualTo(127);
            } else {
                assertThat(res.exitCode()).as("bootstrap %s exit=125; out=%s err=%s", key, res.stdout(), res.stderr()).isEqualTo(125);
                assertThat(res.stderr()).contains("Source launcher bootstrap failed");
            }
        }

        TestFiles.HelperProcessStreams recvBom = runCommandReceiver(psExe, errReport, bomAndScript);
        assertThat(recvBom.finished()).isTrue();
        assertThat(recvBom.exitCode()).as("command-receiver must reject leading UTF-8 BOM with exit 125; err=%s", recvBom.stderr()).isEqualTo(125);
        assertThat(recvBom.stderr()).doesNotContain("CommandNotFoundException");
        TestFiles.HelperProcessStreams recvOk = runCommandReceiver(psExe, errReport, okScript);
        assertThat(recvOk.exitCode()).isZero();
        assertThat(recvOk.stdout()).contains("VALID_OK");
        assertThat(recvOk.stderr()).isEmpty();
    }

    private static Map<String, TestFiles.HelperProcessStreams> runPowershellBatch(String psExe, Path dir, Map<String, String> caseScripts)
            throws IOException, InterruptedException {
        java.nio.file.Files.createDirectories(dir);
        StringBuilder driver = new StringBuilder();
        driver.append("$ErrorActionPreference='Continue'\n");
        driver.append("$enc=[Text.UTF8Encoding]::new($false)\n");
        driver.append("$origOut=[Console]::Out\n");
        driver.append("$origErr=[Console]::Error\n");
        driver.append("$results=New-Object System.Collections.Generic.List[string]\n");
        for (Map.Entry<String, String> entry : caseScripts.entrySet()) {
            Path caseFile = dir.resolve(entry.getKey() + ".ps1");
            java.nio.file.Files.writeString(caseFile, entry.getValue(), StandardCharsets.UTF_8);
            String escaped = caseFile.toAbsolutePath().toString().replace("'", "''");
            driver.append("$outSw=New-Object IO.StringWriter\n");
            driver.append("$errSw=New-Object IO.StringWriter\n");
            driver.append("[Console]::SetOut($outSw)\n");
            driver.append("[Console]::SetError($errSw)\n");
            driver.append("$global:LASTEXITCODE=0\n");
            driver.append("$pipe=''\n");
            driver.append("try {\n");
            driver.append("  $pipe=(& '").append(escaped).append("' | Out-String)\n");
            driver.append("} catch {\n");
            driver.append("  $errSw.WriteLine($_.Exception.Message)\n");
            driver.append("  if($global:LASTEXITCODE -eq 0){$global:LASTEXITCODE=1}\n");
            driver.append("} finally {\n");
            driver.append("  [Console]::SetOut($origOut)\n");
            driver.append("  [Console]::SetError($origErr)\n");
            driver.append("}\n");
            driver.append("$code=$global:LASTEXITCODE\n");
            driver.append("$o=[Convert]::ToBase64String($enc.GetBytes($pipe + $outSw.ToString()))\n");
            driver.append("$e=[Convert]::ToBase64String($enc.GetBytes($errSw.ToString()))\n");
            driver.append("$results.Add('").append(entry.getKey()).append("|'+$code+'|'+$o+'|'+$e)\n");
            driver.append("$outSw.Dispose();$errSw.Dispose()\n");
        }
        driver.append("$results | ForEach-Object { [Console]::Out.WriteLine($_) }\n");
        Path driverFile = dir.resolve("driver.ps1");
        java.nio.file.Files.writeString(driverFile, driver.toString(), StandardCharsets.UTF_8);
        TestFiles.HelperProcessStreams batch = TestFiles.runHelperProcessSeparateStreams(
            new ProcessBuilder(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-File", driverFile.toAbsolutePath().toString()),
            new byte[0],
            60
        );
        assertThat(batch.finished()).as("PowerShell batch finished; err=%s", batch.stderr()).isTrue();
        assertThat(batch.exitCode()).as("PowerShell batch exit=0; out=%s err=%s", batch.stdout(), batch.stderr()).isZero();
        Map<String, TestFiles.HelperProcessStreams> results = new java.util.LinkedHashMap<>();
        for (String line : batch.stdout().lines().map(String::trim).filter(l -> !l.isEmpty()).toList()) {
            String[] parts = line.split("\\|", 4);
            if (parts.length == 4) {
                String out = parts[2].isEmpty() ? "" : new String(Base64.getDecoder().decode(parts[2]), StandardCharsets.UTF_8);
                String err = parts[3].isEmpty() ? "" : new String(Base64.getDecoder().decode(parts[3]), StandardCharsets.UTF_8);
                results.put(parts[0], new TestFiles.HelperProcessStreams(true, Integer.parseInt(parts[1]), out, err));
            }
        }
        return results;
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0733")
    @Test
    @Tag("windows-only")
    @Timeout(120)
    @DisplayName("PowerShell 5.1 stdin-reader handles 9B, 0B, NUL, closed pipe, and 20KB streams cleanly with empty stderr, and launcher exits 125 on broken pipe")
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
            "ARGUMENTS", "/d /c exit 0",
            "ERROR_REPORT", scripts.line(RemoteScript.WINDOWS_ERROR_REPORT)
        ));
        String launcherEncoded = Base64.getEncoder().encodeToString(launcher.getBytes(StandardCharsets.UTF_16LE));
        TestFiles.HelperProcessStreams brokenPipe = TestFiles.runHelperProcessSeparateStreams(
            new ProcessBuilder(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand", launcherEncoded),
            new byte[128 * 1024],
            20
        );
        assertThat(brokenPipe.finished()).as("launcher broken pipe finished; err=%s", brokenPipe.stderr()).isTrue();
        assertThat(brokenPipe.exitCode()).as("launcher broken pipe must exit 125; out=%s err=%s", brokenPipe.stdout(), brokenPipe.stderr()).isEqualTo(125);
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

    private TestFiles.HelperProcessStreams runStub(String psExe, String errReport, String packed) throws IOException, InterruptedException {
        String stub = scripts.fill(RemoteScript.WINDOWS_RECEIVER_STUB, Map.of("PACKED", packed, "ERROR_REPORT", errReport));
        String encoded = Base64.getEncoder().encodeToString(stub.getBytes(StandardCharsets.UTF_16LE));
        return TestFiles.runHelperProcessSeparateStreams(
            new ProcessBuilder(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded),
            new byte[0],
            15
        );
    }

    private TestFiles.HelperProcessStreams runBootstrap(String psExe, String packed) throws IOException, InterruptedException {
        String bootstrap = scripts.fill(RemoteScript.WINDOWS_SOURCE_BOOTSTRAP, Map.of("PACKED", packed));
        return TestFiles.runHelperProcessSeparateStreams(
            new ProcessBuilder(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", bootstrap),
            new byte[0],
            15
        );
    }

    private TestFiles.HelperProcessStreams runCommandReceiver(String psExe, String errReport, byte[] stdinBytes) throws IOException, InterruptedException {
        String receiver = scripts.fill(RemoteScript.WINDOWS_COMMAND_RECEIVER, Map.of(
            "STDIN_READER", scripts.line(RemoteScript.WINDOWS_STDIN_READER),
            "BUFFER_LENGTH", Integer.toString(stdinBytes.length + 1),
            "BYTE_COUNT", Integer.toString(stdinBytes.length),
            "SHA256", sha256(stdinBytes),
            "PRELUDE", "",
            "ERROR_REPORT", errReport
        ));
        String encoded = Base64.getEncoder().encodeToString(receiver.getBytes(StandardCharsets.UTF_16LE));
        return TestFiles.runHelperProcessSeparateStreams(
            new ProcessBuilder(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded),
            stdinBytes,
            15
        );
    }

    private static byte[] gzipBytes(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(raw);
        }
        return out.toByteArray();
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
