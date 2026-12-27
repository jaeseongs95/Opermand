package io.github.jaeseongs95.opermand.ssh.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.jaeseongs95.opermand.app.remote.CommandKind;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.WorkingDirectory;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

/**
 * The Windows PowerShell command line of {@link WindowsCommandWrapper} (S3-TP-04, S3-TP-05). The tests read the text the target would receive: the line is
 * {@code powershell.exe ... -EncodedCommand <base64 of UTF-16LE>}, and a user command's script is executed via the fixed stdin command receiver. The structural claims are
 * about the text, as in the 2.x tests; whether PowerShell accepts the text is the job of the Windows runs of the real-OpenSSH tests.
 *
 * <p>The 2.x checks of a plan object that was changed on the way (the manifest and the plan digest) have no counterpart: {@link PreparedCommand} is a value. Instead,
 * the same input must give the same line and input, and a changed input must change the line or the input.
 */
@VeridgerKind("SEC")
class WindowsCommandWrapperTest {

    private static final String ENCODED = " -EncodedCommand ";
    private static final String CLIXML_PROGRESS =
        "#< CLIXML\r\n<Objs Version=\"1.1.0.1\"><Obj S=\"progress\" RefId=\"0\"><MS><PR N=\"Record\" /></MS></Obj></Objs>";

    private final RemoteScripts scripts = new RemoteScripts();
    private final WindowsCommandWrapper wrapper = new WindowsCommandWrapper(scripts);

    //

    @VeridgerCase("SSH_PORTAL-TC-SEC-0757")
    @Test
    @DisplayName("direct wrapper and direct command receiver report the original error and position without generic messages or gzip stub")
    void everyCatchPathReportsTheOriginalErrorAndPosition() {
        String marker = "throw 'deliberate-test-error-7f3a'";
        PreparedCommand direct = wrapper.wrap(marker);
        PreparedCommand prepared = wrapper.prepare(new CommandText(marker), new WorkingDirectory.Default());
        String directScript = decodedScript(direct);
        String receiver = decodedScript(prepared);

        for (String script : List.of(directScript, receiver)) {
            assertThat(script).contains("[Console]::Error.WriteLine($_.ToString())").contains("InvocationInfo.PositionMessage")
                .doesNotContain("WriteLine('Windows command failed')")
                .doesNotContainIgnoringCase("GZipStream");
        }
        assertThat(prepared.stdin().bytes()).isEqualTo(marker.getBytes(StandardCharsets.UTF_8));
        assertThat(directScript).contains(marker).contains("$ProgressPreference='SilentlyContinue'");
        assertThat(receiver).contains("Set-Variable ProgressPreference SilentlyContinue -Scope Local");
    }

    //

    @VeridgerCase("SSH_PORTAL-TC-SEC-0758")
    @Test
    @DisplayName("진행 기록만 있는 CLIXML은 표시에서 빈 문자열이고 원문 문자열은 그대로 진행 기록을 가진다")
    void progressOnlyClixmlShowsNothing() {
        assertThat(wrapper.presentStderr(CLIXML_PROGRESS)).isEmpty();
        assertThat(CLIXML_PROGRESS).contains("progress");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0759")
    @Test
    @DisplayName("진행과 오류가 섞이면 오류 문구는 남고 progress는 빠지며 일반 stderr는 그대로다")
    void mixedClixmlKeepsTheErrorAndPlainStderrIsUntouched() {
        String mixed = CLIXML_PROGRESS.replace("</Objs>", "<S S=\"Error\">deliberate-test-error-7f3a</S></Objs>");
        String shown = wrapper.presentStderr(mixed);
        assertThat(shown).contains("deliberate-test-error-7f3a").doesNotContain("S=\"progress\"");
        assertThat(shown).isEqualTo("#< CLIXML\n<Objs Version=\"1.1.0.1\"><S S=\"Error\">deliberate-test-error-7f3a</S></Objs>");
        assertThat(wrapper.presentStderr("plain stderr\n")).isEqualTo("plain stderr\n");
        assertThat(wrapper.presentStderr("")).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0760")
    @Test
    @DisplayName("진행이 아닌 CLIXML 기록은 원문 그대로 남고 $·역슬래시도 변형되지 않으며 블록 앞뒤 글은 보존된다")
    void nonProgressRecordsStayVerbatim() {
        String error = "#< CLIXML\n<Objs Version=\"1.1.0.1\"><S S=\"Error\">cost $1 \\ ${x}</S></Objs>";
        assertThat(wrapper.presentStderr(error)).isEqualTo(error);
        assertThat(wrapper.presentStderr("before\n" + CLIXML_PROGRESS + "after")).isEqualTo("before\nafter");
        String progressString = "#< CLIXML\r\n<Objs Version=\"1.1.0.1\"><S S='progress'>noise</S><S S=\"Error\">kept</S></Objs>";
        assertThat(wrapper.presentStderr(progressString)).isEqualTo("#< CLIXML\n<Objs Version=\"1.1.0.1\"><S S=\"Error\">kept</S></Objs>");
        String prefixedNotObjs = "#< CLIXML\nplain\n" + CLIXML_PROGRESS + "tail";
        assertThat(wrapper.presentStderr(prefixedNotObjs)).isEqualTo("#< CLIXML\nplain\ntail");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0761")
    @Test
    @Timeout(5)
    @DisplayName("presentStderr handles large unclosed CLIXML progress and block payloads in linear time")
    void presentStderrHandlesLargeUnclosedClixmlInLinearTime() {
        List<String> adversarialPayloads = List.of(
            "#< CLIXML\n<Objs>" + "<S S=\"progress\">".repeat(8_192) + "</Objs>",
            "#< CLIXML\n<Objs>" + "<S S=\"progress\">".repeat(65_536) + "</Objs>",
            "#< CLIXML\n<Objs>" + "<Obj S=\"progress\">".repeat(8_192) + "</Objs>",
            "#< CLIXML\n<Objs>" + "<Obj S=\"progress\">".repeat(58_000) + "</Objs>",
            "#< CLIXML\n<Objs>".repeat(8_192),
            "#< CLIXML\n<Objs>".repeat(65_536),
            "#< CLIXML\n<Objs>" + "<S ".repeat(65_536) + ">x</S></Objs>"
        );
        for (String payload : adversarialPayloads) {
            long start = System.nanoTime();
            String result = wrapper.presentStderr(payload);
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
            assertThat(result).isEqualTo(payload);
            assertThat(elapsed).as("elapsed for payload length %d", payload.length()).isLessThan(Duration.ofMillis(500));
        }

        // Many valid closed progress elements inside a large block also strip in linear time.
        String closedMany = "#< CLIXML\n<Objs>" + "<S S=\"progress\">x</S>".repeat(20_000) + "<S S=\"Error\">kept</S></Objs>";
        long start = System.nanoTime();
        assertThat(wrapper.presentStderr(closedMany)).isEqualTo("#< CLIXML\n<Objs><S S=\"Error\">kept</S></Objs>");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(500));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0762")
    @Test
    @DisplayName("presentStderr preserves malformed CLIXML markers and unclosed tags, and processes multiple blocks in one stderr")
    void presentStderrPreservesMalformedMarkersUnclosedTagsAndHandlesMultipleBlocks() {
        // Malformed markers: EOF right after marker, trailing bare CR, bare CR without LF, or space instead of newline.
        for (String malformed : List.of(
            "#< CLIXML",
            "#< CLIXML\r",
            "#< CLIXML <Objs><Obj S=\"progress\">x</Obj></Objs>",
            "#< CLIXML\r<Objs><Obj S=\"progress\">x</Obj></Objs>",
            "#< CLIXML\n<Objs",
            "#< CLIXML\n<Objs Version=\"1.1\"",
            "#< CLIXML\n<ObjsExtra><Obj S=\"progress\">x</Obj></Objs>",
            "#< CLIXML\n<Objs0><Obj S=\"progress\">x</Obj></Objs>",
            "#< CLIXML\n<Objs_><Obj S=\"progress\">x</Obj></Objs>"
        )) {
            assertThat(wrapper.presentStderr(malformed)).as("malformed CLIXML %s", malformed).isEqualTo(malformed);
        }

        // Multiple CLIXML blocks in a single stderr payload: progress-only block collapses, mixed block keeps error, surrounding text stays intact.
        String mixedBlock = "#< CLIXML\r\n<Objs Version=\"1.1.0.1\"><Obj S=\"progress\">p</Obj><S S=\"Error\">boom</S></Objs>";
        String multi = "head\n#< CLIXML\rignored\n" + CLIXML_PROGRESS + "\nmiddle\n" + mixedBlock + "\ntail";
        assertThat(wrapper.presentStderr(multi)).isEqualTo(
            "head\n#< CLIXML\rignored\n\nmiddle\n#< CLIXML\n<Objs Version=\"1.1.0.1\"><S S=\"Error\">boom</S></Objs>\ntail"
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0763")
    @Test
    @DisplayName("presentStderr respects tag and attribute word boundaries and quote delimiters when stripping progress elements")
    void presentStderrRespectsTagAndAttributeWordBoundariesAndQuotes() {
        String nonProgressPayload = "#< CLIXML\n<Objs>"
            + "<S>plain</S>"
            + "<S AS=\"progress\">upper-prefix</S>"
            + "<S aS=\"progress\">lower-prefix</S>"
            + "<S 0S=\"progress\">digit-prefix</S>"
            + "<S _S=\"progress\">underscore-prefix</S>"
            + "<S Stream=\"progress\" Attr=\"1234567890\">not-s-attr</S>"
            + "<S S=progress x=\"1\">unquoted</S>"
            + "<S S=\"ErrorMessageLong\">long-error</S>"
            + "<S S=\"progressing\">longer-value</S>"
            + "<Obj0 S=\"progress\">obj-digit</Obj0>"
            + "<Obj_ S=\"progress\">obj-underscore</Obj_>"
            + "<S1 S=\"progress\">s-digit</S1>"
            + "</Objs>";
        assertThat(wrapper.presentStderr(nonProgressPayload)).isEqualTo(nonProgressPayload);

        // Non-ASCII non-word separator before S="progress" still matches \bS="progress" and is stripped.
        String unicodeSepProgress = "#< CLIXML\n<Objs><S\u00a0S=\"progress\">noise</S><S S=\"Error\">kept</S></Objs>";
        assertThat(wrapper.presentStderr(unicodeSepProgress)).isEqualTo("#< CLIXML\n<Objs><S S=\"Error\">kept</S></Objs>");

        String mismatchedQuotes = "#< CLIXML\n<Objs><S S=\"progress'>kept1</S><S S='progress\">kept2</S></Objs>";
        assertThat(wrapper.presentStderr(mismatchedQuotes)).isEqualTo(mismatchedQuotes);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0764")
    @Test
    @DisplayName("presentStderr collapses blocks left with only JS whitespace after stripping progress, while keeping non-whitespace")
    void presentStderrCollapsesWhitespaceOnlyBlocksAfterStrippingProgress() {
        String allJsWhitespace = "\t\n\u000B\f\r \u00a0\u1680\u2000\u200a\u2028\u2029\u202f\u205f\u3000\ufeff";
        String whitespaceOnlyAfterStrip = "#< CLIXML\n<Objs>" + allJsWhitespace + "<Obj S=\"progress\">p</Obj>" + allJsWhitespace + "</Objs>";
        assertThat(wrapper.presentStderr(whitespaceOnlyAfterStrip)).isEmpty();

        // Characters just outside the U+2000–U+200A range (U+1FFF and U+200B zero-width space) are not JS whitespace and must remain visible.
        for (String nonWs : List.of("\u1fff", "\u200b")) {
            String block = "#< CLIXML\n<Objs>" + nonWs + "<Obj S=\"progress\">p</Obj></Objs>";
            assertThat(wrapper.presentStderr(block)).isEqualTo("#< CLIXML\n<Objs>" + nonWs + "</Objs>");
        }
    }

    //

    @VeridgerCase("SSH_PORTAL-TC-SEC-0765")
    @Test
    @DisplayName("정확히 32768바이트 원문은 stdin으로 가고 수신기는 길이·해시에 결속되며 원문은 시작 명령에 없다")
    void maximumCommandTravelsAsStdinBoundToLengthAndHash() {
        String prefix = "Write-Output '한글 😀 %PATH% !X! ` $literal'; #";
        String raw = prefix + "x".repeat(CommandText.MAX_BYTES - prefix.getBytes(StandardCharsets.UTF_8).length);
        byte[] rawBytes = raw.getBytes(StandardCharsets.UTF_8);
        assertThat(rawBytes).hasSize(32768);

        PreparedCommand plan = wrapper.prepare(new CommandText(raw), new WorkingDirectory.Default());
        String receiver = receiverOf(plan);

        assertThat(plan.kind()).isEqualTo(CommandKind.COMMAND);
        assertThat(plan.stdin().bytes()).isEqualTo(rawBytes);
        assertThat(plan.commandLine().length()).isLessThan(8000);
        assertThat(receiver).doesNotContain(raw).contains(sha256(rawBytes)).contains(scripts.line(RemoteScript.WINDOWS_STDIN_READER));
        assertThat(receiver).doesNotContainPattern("OpenStandardInput|Console]::In");
        assertThat(receiver).contains("[SshApproval.Stdin]::Read($b,$c,$b.Length-$c)");
        assertThat(receiver).contains("[byte[]]::new(32769)");
        assertThat(receiver).contains("$c -ne 32768");
        assertThat(receiver).contains("$u=[Text.UTF8Encoding]::new($false,$true)");
        assertThat(receiver).contains("Microsoft.PowerShell.Core\\Out-Default");
        assertThat(receiver).contains("exit $LASTEXITCODE");
        assertThat(receiver).doesNotContainPattern("Exception\\.Message");
        assertThatThrownBy(() -> new CommandText(raw + "x")).isInstanceOf(IllegalArgumentException.class);
    }

    //

    @VeridgerCase("SSH_PORTAL-TC-SEC-0766")
    @Test
    @DisplayName("stdin 읽기 조각은 실제 파이프 종료(109)만 EOF로 보고 핸들·작업 폴더·모듈 자동 로딩을 건드리지 않으며 \" $ ` % CR LF가 없다")
    void stdinReaderTreatsOnlyTheRealPipeEndAsEof() {
        String reader = scripts.line(RemoteScript.WINDOWS_STDIN_READER);
        assertThat(reader).doesNotContainPattern("[\"$`%\\r\\n]");
        assertThat(reader).containsPattern("new SafeFileHandle\\(GetStdHandle\\(-10\\),false\\)");
        assertThat(reader).containsPattern("ReadFile\\(SafeFileHandle h,\\[Out]byte\\[] b");
        assertThat(reader).containsPattern("bool ok=ReadFile\\([^;]+;int e=Marshal.GetLastWin32Error\\(\\);if\\(!ok\\)\\{if\\(e==109\\)return 0;throw new System\\.ComponentModel\\.Win32Exception\\(e\\);}if\\(r==0\\)return 0;");
        assertThat(reader).doesNotContainPattern("for\\(;;\\)");
        assertThat(reader).doesNotContainPattern("CloseHandle|\\.Dispose|PSModuleAutoLoadingPreference|SetCurrentDirectory");
        assertThat(reader).startsWith("&{Set-Variable ProgressPreference SilentlyContinue -Scope Local;Microsoft.PowerShell.Core\\Import-Module");
        assertThat(reader).contains("-Scope Local -Force -ErrorAction Stop").contains("(Get-Variable PSHOME -ValueOnly),'Modules','Microsoft.PowerShell.Utility'");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0767")
    @Test
    @DisplayName("509개 작은따옴표 작업 폴더로 준비해도 시작 명령은 8000자 미만이고 stdin 읽기는 해시 앞, 길이 검사는 소스 생성 앞이다")
    void receiverReadsBeforeHashingAndChecksLengthBeforeCompiling() {
        String raw = "Microsoft.PowerShell.Utility\\Get-Date";
        String workdir = "C:\\" + "'".repeat(509);
        byte[] workdirBytes = workdir.getBytes(StandardCharsets.UTF_8);
        byte[] cmdBytes = raw.getBytes(StandardCharsets.UTF_8);
        PreparedCommand plan = wrapper.prepare(new CommandText(raw), at(workdir));
        String receiver = receiverOf(plan);

        assertThat(plan.commandLine().length()).isLessThan(8000);
        assertThat(Arrays.copyOfRange(plan.stdin().bytes(), 0, workdirBytes.length)).isEqualTo(workdirBytes);
        assertThat(Arrays.copyOfRange(plan.stdin().bytes(), workdirBytes.length, plan.stdin().bytes().length)).isEqualTo(cmdBytes);
        assertThat(receiver.indexOf("$r=[SshApproval.Stdin]::Read")).isPositive().isLessThan(receiver.indexOf("$h="));
        assertThat(receiver.indexOf("if($c -ne ")).isPositive().isLessThan(receiver.indexOf("$source="));
        assertThat(receiver.indexOf("$h=")).isLessThan(receiver.indexOf("if($a -ne "));
        assertThat(receiver.indexOf("if($a -ne ")).isLessThan(receiver.indexOf("[ScriptBlock]::Create($source)"));
        assertThat(receiver).containsPattern("if\\(\\$r -eq 0\\)\\{break}");
    }

    //

    @VeridgerCase("SSH_PORTAL-TC-SEC-0768")
    @Test
    @DisplayName("128자 태그 + 의사난수 512바이트 작업 폴더 + 32KiB 원문·모듈 한정 명령 3종 모두 시작 명령 8000자 이하이고 폴더는 stdin 프레임으로만 간다")
    void variedMaximumDirectoryStaysInsideTheLimit() {
        List<Character> alphabet = new ArrayList<>();
        for (char c = 33; c <= 126; c++) {
            if ("<>\"|?*:/\\".indexOf(c) < 0) {
                alphabet.add(c);
            }
        }
        Random random = new Random(25);
        StringBuilder directory = new StringBuilder("C:\\");
        for (int i = 0; i < 508; i++) {
            directory.append(alphabet.get(random.nextInt(alphabet.size())));
        }
        String workdir = directory.append('x').toString();
        byte[] workdirBytes = workdir.getBytes(StandardCharsets.UTF_8);
        assertThat(workdirBytes).hasSize(512);

        String prefix = "[Console]::Write('ok');#";
        String big = prefix + "x".repeat(CommandText.MAX_BYTES - prefix.length());
        String maxTag = "t".repeat(128);
        for (String command : List.of(big, "Microsoft.PowerShell.Utility\\Get-Date", "Microsoft.PowerShell.Management\\Get-Location")) {
            PreparedCommand plan = wrapper.prepare(new CommandText(command), at(workdir), maxTag);
            assertThat(plan.commandLine().length()).as("line length for %s", command.substring(0, 12)).isLessThanOrEqualTo(8000);
            byte[] frame = plan.stdin().bytes();
            assertThat(Arrays.copyOfRange(frame, 0, workdirBytes.length)).isEqualTo(workdirBytes);
            assertThat(Arrays.copyOfRange(frame, workdirBytes.length, frame.length)).isEqualTo(command.getBytes(StandardCharsets.UTF_8));
            String receiver = receiverOf(plan);
            assertThat(receiver).doesNotContain(workdir).contains("$w=$u.GetString($b,0,512)");
        }
    }

    //

    @VeridgerCase("SSH_PORTAL-TC-SEC-0769")
    @Test
    @DisplayName("작업 폴더는 stdin 프레임 접두에서 엄격 UTF-8 복원되고 평문이 없으며 Set-Location·SetCurrentDirectory·읽기 전용 모듈 고정을 가진다")
    void directoryIsBoundAsDataAndReadOnlyModulesStayPinned() {
        String workdir = "C:\\한글\\owner's files";
        byte[] workdirBytes = workdir.getBytes(StandardCharsets.UTF_8);
        PreparedCommand plan = wrapper.prepare(new CommandText("Microsoft.PowerShell.Utility\\Get-Date"), at(workdir));
        String receiver = receiverOf(plan);
        assertThat(receiver).contains("$w=$u.GetString($b,0," + workdirBytes.length + ")");
        assertThat(receiver).doesNotContain(workdir);
        assertThat(receiver).contains("Set-Location -LiteralPath $w").contains("SetCurrentDirectory($w)");
        assertThat(receiver).contains("$PSHOME,'Modules','Microsoft.PowerShell.Utility'").contains("$PSModuleAutoLoadingPreference='None'");
        assertThat(Arrays.copyOfRange(plan.stdin().bytes(), 0, workdirBytes.length)).isEqualTo(workdirBytes);

        String normal = receiverOf(wrapper.prepare(new CommandText("whoami.exe"), at("C:\\work")));
        assertThat(normal).as("an ordinary command's directory does not change module autoloading").doesNotContain("$PSModuleAutoLoadingPreference='None'");
        assertThat(wrapper.prepare(new CommandText("whoami.exe"), at("C:\\" + "'".repeat(509))).commandLine().length()).isLessThan(8000);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0770")
    @Test
    @DisplayName("거부 목록 9건은 WindowsRemotePath가 거절해 래퍼에 닿지 않고, 래퍼는 POSIX 경로와 512바이트 초과 경로를 거절한다")
    void badDirectoriesNeverReachTheWrapperOrAreRefused() {
        for (String bad : List.of("C:relative", "\\\\host\\share", "/tmp", "C:\\a\\..\\b", "C:\\a:stream", "C:\\a?", "C:\\a\n", "C:\\a.", "C:\\a\"b")) {
            assertThatThrownBy(() -> new WindowsRemotePath(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
        CommandText command = new CommandText("whoami.exe");
        assertThatThrownBy(() -> wrapper.prepare(command, new WorkingDirectory.At(new PosixRemotePath("/tmp/work")))).isInstanceOf(IllegalArgumentException.class);
        String tooLong = "C:\\" + "a".repeat(510);
        assertThat(tooLong.getBytes(StandardCharsets.UTF_8)).hasSize(513);
        assertThatThrownBy(() -> wrapper.prepare(command, at(tooLong))).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0771")
    @Test
    @DisplayName("일반·곡선 작은따옴표와 곡선 큰따옴표가 든 작업 폴더도 코드가 아니라 stdin 프레임 데이터로 복원되고 calc.exe 평문이 없다")
    void quotesInTheDirectoryNeverBecomeCode() {
        for (String quote : List.of("'", Character.toString(0x2018), Character.toString(0x2019), Character.toString(0x201c), Character.toString(0x201d))) {
            String workdir = "C:\\한글\\owner" + quote + "; calc.exe; # files";
            byte[] workdirBytes = workdir.getBytes(StandardCharsets.UTF_8);
            PreparedCommand plan = wrapper.prepare(new CommandText("whoami.exe"), at(workdir));
            String receiver = receiverOf(plan);
            assertThat(receiver).contains("$w=$u.GetString($b,0," + workdirBytes.length + ")");
            assertThat(receiver).doesNotContain(workdir).doesNotContain("calc.exe");
            byte[] frame = plan.stdin().bytes();
            assertThat(new String(Arrays.copyOfRange(frame, 0, workdirBytes.length), StandardCharsets.UTF_8)).isEqualTo(workdir);
            assertThat(new String(Arrays.copyOfRange(frame, workdirBytes.length, frame.length), StandardCharsets.UTF_8)).isEqualTo("whoami.exe");
        }
    }

    //

    @VeridgerCase("SSH_PORTAL-TC-SEC-0772")
    @Test
    @DisplayName("한글·이모지·따옴표·%PATH%·!X!·$env:TEMP·역따옴표·exit 7 원문이 복원 스크립트에 정확히 한 번 있고 바깥 명령에는 평문이 없다")
    void wrappedSentenceKeepsTheTextAndOutsideHasNoPlainText() {
        String raw = "Write-Output '한글 😀 \"따옴표\" %PATH% !X! $env:TEMP'; Write-Output 'x`y'; exit 7";
        PreparedCommand wrapped = wrapper.wrap(raw);
        String script = decodedScript(wrapped);

        assertThat(wrapped.commandLine()).matches("powershell\\.exe -NoLogo -NoProfile -NonInteractive -WindowStyle Hidden -InputFormat Text -OutputFormat Text -EncodedCommand [A-Za-z0-9+/=]+");
        assertThat(script.indexOf(raw)).isNotNegative().isEqualTo(script.lastIndexOf(raw));
        assertThat(wrapped.commandLine()).doesNotContain(raw);
        assertThat(script).contains("[Console]::OutputEncoding=").contains("exit $LASTEXITCODE");
        assertThat(wrapped.kind()).isEqualTo(CommandKind.COMMAND);
        assertThat(wrapped.stdin().length()).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0773")
    @Test
    @DisplayName("빈 문장·공백·NUL·CR·ESC·DEL·U+0085·짝 없는 서로게이트는 래퍼가 거절한다")
    void wrapRefusesHiddenOrBlankSentences() {
        for (String bad : List.of("", " ", "x\0y", "x\ry", "x\u001by", "x\u007fy", "x\u0085y", "\uD800")) {
            assertThatThrownBy(() -> wrapper.wrap(bad)).as("sentence %s", bad.length()).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0774")
    @Test
    @DisplayName("ASCII·한글·이모지 모두 인코딩 뒤 8000자 경계를 지키고 자르지 않으며 초과는 WINDOWS_COMMAND_TOO_LARGE다")
    void theEncodedLineBoundaryIsExactForEveryScript() {
        for (String unit : List.of("x", "가", "😀")) {
            int low = 1;
            int high = 4096;
            while (low + 1 < high) {
                int middle = (low + high) / 2;
                if (accepts(unit.repeat(middle))) {
                    low = middle;
                } else {
                    high = middle;
                }
            }
            String raw = unit.repeat(low);
            String oneMore = unit.repeat(low + 1);
            PreparedCommand wrapped = wrapper.wrap(raw);
            assertThat(wrapped.commandLine().length()).as("longest accepted line of %s", unit).isLessThanOrEqualTo(8000).isGreaterThanOrEqualTo(7993);
            assertThat(decodedScript(wrapped)).contains(raw);
            assertThatThrownBy(() -> wrapper.wrap(oneMore)).isInstanceOfSatisfying(RequestRefusedException.class, e -> {
                assertThat(e.code()).isEqualTo(TransferErrorCode.WINDOWS_COMMAND_TOO_LARGE);
                assertThat(e.attempt()).as("refused before anything is sent").isEqualTo(ExecutionAttempt.NOT_ATTEMPTED);
                assertThat(e.retryable()).isFalse();
            });
        }
    }

    // ---------------------------------------------------------------- the two read-only modules, determinism

    @VeridgerCase("SSH_PORTAL-TC-SEC-0775")
    @Test
    @DisplayName("모듈 한정 Get-Date·Get-Location(대소문자·앞뒤 공백 무시)만 모듈 경로를 고정하고 다른 명령은 아니다")
    void onlyTheTwoQualifiedQueriesPinTheirModule() {
        String date = decodedScript(wrapper.wrap("Microsoft.PowerShell.Utility\\Get-Date"));
        assertThat(date).contains("$PSModuleAutoLoadingPreference='None'").contains("$PSHOME,'Modules','Microsoft.PowerShell.Utility','Microsoft.PowerShell.Utility.psd1'");
        String location = decodedScript(wrapper.wrap("  microsoft.powershell.management\\get-location \t"));
        assertThat(location).contains("$PSModuleAutoLoadingPreference='None'").contains("'Modules','Microsoft.PowerShell.Management','Microsoft.PowerShell.Management.psd1'");
        assertThat(decodedScript(wrapper.wrap("whoami.exe"))).doesNotContain("PSModuleAutoLoadingPreference").doesNotContain("Import-Module");
        assertThat(decodedScript(wrapper.wrap("Microsoft.PowerShell.Utility\\Get-Date -Format yyyy"))).doesNotContain("PSModuleAutoLoadingPreference");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0776")
    @Test
    @DisplayName("S3-TP-04 같은 입력은 같은 명령 줄·stdin을 내고, 원문·작업 폴더가 달라지면 명령 줄 또는 stdin이 달라진다")
    void sameInputSameOutputAndAnyChangeShowsUp() {
        PreparedCommand base = wrapper.prepare(new CommandText("whoami.exe"), at("C:\\work"));
        assertThat(wrapper.prepare(new CommandText("whoami.exe"), at("C:\\work"))).isEqualTo(base);
        assertThat(wrapper.wrap("whoami.exe")).isEqualTo(wrapper.wrap("whoami.exe"));

        PreparedCommand otherCommand = wrapper.prepare(new CommandText("whoami.exr"), at("C:\\work"));
        assertThat(otherCommand.stdin()).isNotEqualTo(base.stdin());
        assertThat(otherCommand.commandLine()).as("same length, other bytes: the receiver holds another hash").isNotEqualTo(base.commandLine());
        assertThat(wrapper.prepare(new CommandText("whoami.exe"), at("C:\\other")).commandLine()).isNotEqualTo(base.commandLine());
        assertThat(wrapper.prepare(new CommandText("whoami.exe"), new WorkingDirectory.Default()).commandLine()).isNotEqualTo(base.commandLine());
        byte[] crlfFrame = wrapper.prepare(new CommandText("a\r\nb"), at("C:\\work")).stdin().bytes();
        assertThat(new String(crlfFrame, StandardCharsets.UTF_8)).as("CR LF is kept").endsWith("a\r\nb");
    }

    // process-tree tagging & cleanup

    @VeridgerCase("SSH_PORTAL-TC-SEC-0777")
    @Test
    @DisplayName("tagged preparation embeds a 6-byte-aligned base64 match token and builds a taskkill /T /F cleanup script")
    void taggedExecutionAndProcessTreeKillCommand() {
        PreparedCommand tagged = wrapper.prepare(new CommandText("ping.exe -n 30 127.0.0.1"), at("C:\\work"), "op-tag-01");
        assertThat(decodedScript(tagged)).contains("$__opermandTag='op-tag-01';");

        String token = wrapper.matchTokenIfTagged(tagged, "op-tag-01");
        assertThat(token).isNotBlank();
        assertThat(tagged.commandLine()).contains(token);
        assertThat(wrapper.matchTokenIfTagged(tagged, "other-tag")).isNull();

        PreparedCommand killCmd = wrapper.processTreeKillCommand(token);
        assertThat(killCmd.commandLine().length()).isLessThanOrEqualTo(8000);
        String decodedKill = decodedScript(killCmd);
        assertThat(decodedKill).contains("Win32_Process")
            .contains("$tk=[IO.Path]::Combine($env:SystemRoot,'System32','taskkill.exe');")
            .contains("& $tk /PID $p.ProcessId /T /F")
            .contains(token);

        assertThatThrownBy(() -> wrapper.prepare(new CommandText("whoami.exe"), new WorkingDirectory.Default(), "bad;tag"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wrapper.prepare(new CommandText("whoami.exe"), new WorkingDirectory.Default(), "a".repeat(7)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wrapper.prepare(new CommandText("whoami.exe"), new WorkingDirectory.Default(), "a".repeat(129)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wrapper.processTreeKillCommand("invalid!token"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wrapper.processTreeKillCommand("a".repeat(393)))
            .isInstanceOf(IllegalArgumentException.class);

        for (int len : new int[] {8, 78, 79, 128}) {
            String boundaryTag = "t".repeat(len);
            PreparedCommand preparedBoundary = wrapper.prepare(new CommandText("whoami.exe"), new WorkingDirectory.Default(), boundaryTag);
            String boundaryToken = wrapper.matchTokenIfTagged(preparedBoundary, boundaryTag);
            assertThat(boundaryToken).as("tag length %d", len).isNotBlank();
            PreparedCommand boundaryKill = wrapper.processTreeKillCommand(boundaryToken);
            assertThat(boundaryKill.commandLine().length()).isLessThanOrEqualTo(8000);
            assertThat(decodedScript(boundaryKill)).contains(boundaryToken);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1015")
    @Test
    @DisplayName("processTreeKillCommand calls System32 taskkill.exe and fails closed on non-0/non-128 exit codes")
    void processTreeKillCommandUsesAbsoluteTaskkillAndChecksExitCode() {
        String token = Base64.getEncoder().encodeToString("$__opermandTag='tag-1234';".getBytes(StandardCharsets.UTF_16LE));
        PreparedCommand kill = wrapper.processTreeKillCommand(token);
        String script = decodedScript(kill);

        assertThat(script)
            .contains("if([string]::IsNullOrWhiteSpace($env:SystemRoot)){exit 1};")
            .contains("$tk=[IO.Path]::Combine($env:SystemRoot,'System32','taskkill.exe');")
            .contains("$prevEap=$ErrorActionPreference;$ErrorActionPreference='Continue';")
            .contains("try{& $tk /PID $p.ProcessId /T /F *> $null;$rc=$LASTEXITCODE}finally{$ErrorActionPreference=$prevEap};")
            .contains("if($rc -eq 0 -or $rc -eq 128){$killed++}else{$failed=1}")
            .contains("if($failed -ne 0){exit 1};if($killed -eq 0){exit 3};exit 0")
            .doesNotContain("& taskkill.exe");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1017")
    @org.junit.jupiter.api.Tag("windows-only")
    @Test
    @DisplayName("processTreeKillCommand script propagates taskkill failure as exit 1, 0/128 as exit 0, and no match as exit 3 in PowerShell")
    void processTreeKillCommandExitCodesInPowerShell() throws Exception {
        String token = Base64.getEncoder().encodeToString("$__opermandTag='tag-1234';".getBytes(StandardCharsets.UTF_16LE));
        String script = decodedScript(wrapper.processTreeKillCommand(token));
        String psExe = io.github.jaeseongs95.opermand.ssh.profile.TestFiles.resolveWindowsSystemExecutable(
            "System32", "WindowsPowerShell", "v1.0", "powershell.exe"
        );
        String cmdExe = io.github.jaeseongs95.opermand.ssh.profile.TestFiles.resolveWindowsSystemExecutable(
            "System32", "cmd.exe"
        );
        String encodedCmd = Base64.getEncoder().encodeToString(cmdExe.getBytes(StandardCharsets.UTF_8));
        String matchProc = "function Get-WmiObject($c){@([pscustomobject]@{ProcessId=999999;CommandLine=$tok})};";
        String noMatchProc = "function Get-WmiObject($c){@()};";
        for (int[] pair : new int[][] { {5, 1}, {0, 0}, {128, 0} }) {
            int stubRc = pair[0];
            int expected = pair[1];
            // Emit stderr on non-zero exits just like real taskkill.exe so $ErrorActionPreference='Stop' + *>$null regressions fail immediately.
            String cmdTail = stubRc == 0 ? "exit 0" : ("echo ERROR: process failed 1>&2 & exit " + stubRc);
            String harness = "$stub=[Text.UTF8Encoding]::new($false,$true).GetString([Convert]::FromBase64String('" + encodedCmd + "'));"
                + matchProc
                + script.replace(
                    "$tk=[IO.Path]::Combine($env:SystemRoot,'System32','taskkill.exe');",
                    "$tk={param($a,$b,$c,$d) & $stub /c ('" + cmdTail + "')};"
                );
            String encoded = Base64.getEncoder().encodeToString(harness.getBytes(StandardCharsets.UTF_16LE));
            io.github.jaeseongs95.opermand.ssh.profile.TestFiles.HelperProcessResult res =
                io.github.jaeseongs95.opermand.ssh.profile.TestFiles.runHelperProcess(
                    List.of(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded),
                    new byte[0],
                    20
                );
            assertThat(res.finished()).as("stubRc=%d out=%s", stubRc, res.output()).isTrue();
            assertThat(res.exitCode()).as("stubRc=%d expected=%d out=%s", stubRc, expected, res.output()).isEqualTo(expected);
        }
        // Multi-process loop: first PID returns stderr + exit 128 (already gone); second PID MUST still be invoked and killed.
        String multiHarness = "$stub=[Text.UTF8Encoding]::new($false,$true).GetString([Convert]::FromBase64String('" + encodedCmd + "'));"
            + "$seen=@();"
            + "function Get-WmiObject($c){@([pscustomobject]@{ProcessId=999998;CommandLine=$tok},[pscustomobject]@{ProcessId=999999;CommandLine=$tok})};"
            + script.replace(
                "$tk=[IO.Path]::Combine($env:SystemRoot,'System32','taskkill.exe');",
                "$tk={param($a,$pidArg,$c,$d) $script:seen+=$pidArg; if($pidArg -eq 999998){ & $stub /c 'echo ERROR: not found 1>&2 & exit 128' } else { & $stub /c 'exit 0' }};"
            ).replace(
                "if($failed -ne 0){exit 1};if($killed -eq 0){exit 3};exit 0",
                "if($seen.Count -ne 2 -or $seen[1] -ne 999999){exit 9};if($failed -ne 0){exit 1};if($killed -ne 2){exit 8};exit 0"
            );
        io.github.jaeseongs95.opermand.ssh.profile.TestFiles.HelperProcessResult multiRes =
            io.github.jaeseongs95.opermand.ssh.profile.TestFiles.runHelperProcess(
                List.of(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand",
                    Base64.getEncoder().encodeToString(multiHarness.getBytes(StandardCharsets.UTF_16LE))),
                new byte[0],
                20
            );
        assertThat(multiRes.finished()).as("multi out=%s", multiRes.output()).isTrue();
        assertThat(multiRes.exitCode()).as("multi out=%s", multiRes.output()).isEqualTo(0);

        // Blank SystemRoot must fail closed with exit 1 instead of falling back to relative System32\taskkill.exe.
        String blankRootHarness = "$env:SystemRoot='';" + matchProc + script;
        io.github.jaeseongs95.opermand.ssh.profile.TestFiles.HelperProcessResult blankRootRes =
            io.github.jaeseongs95.opermand.ssh.profile.TestFiles.runHelperProcess(
                List.of(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand",
                    Base64.getEncoder().encodeToString(blankRootHarness.getBytes(StandardCharsets.UTF_16LE))),
                new byte[0],
                20
            );
        assertThat(blankRootRes.finished()).as("blankRoot out=%s", blankRootRes.output()).isTrue();
        assertThat(blankRootRes.exitCode()).as("blankRoot out=%s", blankRootRes.output()).isEqualTo(1);

        String emptyEncoded = Base64.getEncoder().encodeToString((noMatchProc + script).getBytes(StandardCharsets.UTF_16LE));
        io.github.jaeseongs95.opermand.ssh.profile.TestFiles.HelperProcessResult emptyRes =
            io.github.jaeseongs95.opermand.ssh.profile.TestFiles.runHelperProcess(
                List.of(psExe, "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand", emptyEncoded),
                new byte[0],
                20
            );
        assertThat(emptyRes.finished()).as("no-match out=%s", emptyRes.output()).isTrue();
        assertThat(emptyRes.exitCode()).as("no-match out=%s", emptyRes.output()).isEqualTo(3);
    }

    // ---------------------------------------------------------------- helpers

    private static WorkingDirectory at(String windowsPath) {
        return new WorkingDirectory.At(new WindowsRemotePath(windowsPath));
    }

    private boolean accepts(String sentence) {
        try {
            wrapper.wrap(sentence);
            return true;
        } catch (RequestRefusedException e) {
            assertThat(e.code()).isEqualTo(TransferErrorCode.WINDOWS_COMMAND_TOO_LARGE);
            return false;
        }
    }

    /** The script a line carries: the base64 after {@code -EncodedCommand}, read as UTF-16LE. */
    private static String decodedScript(PreparedCommand command) {
        String line = command.commandLine();
        String encoded = line.substring(line.indexOf(ENCODED) + ENCODED.length());
        return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_16LE);
    }

    /** The receiver text of a prepared user command (direct, no gzip stub). */
    private static String receiverOf(PreparedCommand command) {
        return decodedScript(command);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java platform has SHA-256", e);
        }
    }
}
