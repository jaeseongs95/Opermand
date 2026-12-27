package io.github.jaeseongs95.opermand.domain.classify;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.jaeseongs95.opermand.domain.text.CommandText;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class ClassifierBoundaryUnitTest {

    private final ShellText text = new ShellText();
    private final CommandTokenizer tokenizer = new CommandTokenizer(text);
    private final LaunchPrefixes prefixes = new LaunchPrefixes(text, tokenizer);
    private final ReaderTable readers = new ReaderTable();
    private final ProgramCarriers carriers = new ProgramCarriers(text, tokenizer, prefixes, readers);
    private final AwkReader awkReader = new AwkReader(text, tokenizer, prefixes, carriers);
    private final NestedCommands nested = new NestedCommands(text, tokenizer, carriers, awkReader, new EncodedCommandDecoder(text));

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3613")
    @Test
    @DisplayName("AwkReader exercises option parsing, lexer escapes, regex/number/comment boundaries, and pipe/system/redirection walking")
    void awkReaderComprehensiveBoundaries() {
        // Standalone '-' stops option scanning and acts as program word
        assertThat(awkReader.read(List.of("-"))).isPresent();
        // Leading regex, regex after newline, division after number/string/regex
        assertThat(awkReader.read(List.of("{ a = 10 / 2; b = \"x\" / 2; c = /re/ / 2; \n /after-nl/ { print $1 } }"))).isPresent();
        // Tabs, CR, line continuation backslash-newline, and '#' comments (both ending at newline and at EOF)
        assertThat(awkReader.read(List.of("BEGIN {\t\r \\\n # comment to nl\n x = .5e+2 + 1.2E-3 + 0x1aF + 0X2b - 3 + 4; print x } # comment to eof"))).isPresent();
        // Regex with bracket class containing '/' and escaped '\/'
        assertThat(awkReader.read(List.of("/[a/b]\\/c/ { print $0 }"))).isPresent();
        // Unterminated regex after bracket
        assertThat(awkReader.read(List.of("/[a]unterminated")).orElseThrow().unreadable()).isTrue();
        // Escape sequences inside strings: octal (1, 2, 3 digits), hex (1, 2 digits, uppercase A-F, non-hex after \x), and all simple escapes
        AwkFindings escFindings = awkReader.read(List.of(
            "{ system(\"\\1 \\12 \\123 \\x4 \\x4A \\x4f \\xZ \\n\\t\\r\\\\\\\"\\/\\a\\b\\f\\v\\q\") }")).orElseThrow();
        assertThat(escFindings.commands()).hasSize(1);
        // Nested parens/brackets inside print reset printDepth on unmatched close
        AwkFindings printNest = awkReader.read(List.of("{ (print $1) > \"out.txt\"; a[1] = 2; print $1 | \"cat\" \"extra\"; print $1 |& \"sh\" }")).orElseThrow();
        assertThat(printNest.unreadable()).isTrue();
        assertThat(printNest.pipedInto()).containsExactly("sh");
        // Pipe to getline: valid literal, concatenated literal (unreadable), and pipe NOT followed by getline
        AwkFindings getlineCases = awkReader.read(List.of("{ \"ls\" | getline; \"a\" \"b\" | getline; \"ls\" |& getline; x | y; system = 1; system(\"ok\") }")).orElseThrow();
        assertThat(getlineCases.commands()).contains("ls", "ok");
        assertThat(getlineCases.unreadable()).isTrue();
        // hasDangerousAwk with empty pipe target (stage.isEmpty()) and non-stdin pipe target
        assertThat(awkReader.hasDangerousAwk("awk '{ print $1 | \"   \" }'", Dialect.POSIX)).isFalse();
        assertThat(awkReader.hasDangerousAwk("awk '{ print $1 | \"cat /etc/hosts\" }'", Dialect.POSIX)).isFalse();
        assertThat(awkReader.hasDangerousAwk("awk '{ print $1 | \"sh\" }'", Dialect.POSIX)).isTrue();
        // AwkToken value/kind equality boundaries
        assertThat(AwkToken.word("print").isWord("printf")).isFalse();
        assertThat(AwkToken.NUMBER.isWord("print")).isFalse();
        assertThat(AwkToken.punct("(").isPunct(")")).isFalse();
        assertThat(AwkToken.NUMBER.isPunct("(")).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3614")
    @Test
    @DisplayName("CommandTokenizer handles double-quote escapes, PowerShell non-backslash dialect, and unquoted glob words")
    void commandTokenizerBoundaries() {
        // Double-quote backslash escapes: escapable char, non-escapable char (kept verbatim), and trailing backslash at EOF
        List<Segment> posixEsc = tokenizer.segments("echo \"a\\$b\\q\\`c\\\\d\\\"e\"", Dialect.POSIX);
        assertThat(posixEsc.getFirst().words()).containsExactly("echo", "a$b\\q`c\\d\"e");
        // Trailing backslash inside unclosed double quote triggers fallback scan
        assertThat(tokenizer.segments("echo \"abc\\", Dialect.POSIX)).isNotEmpty();
        // Non-POSIX dialect (Windows) does not treat backslash as escape inside or outside quotes
        assertThat(tokenizer.segments("echo \"a\\b\" c\\d", Dialect.WINDOWS).getFirst().words())
            .containsExactly("echo", "a\\b", "c\\d");
        // Normalized replaces words containing space or separators (;, &, |, \n) with NUL
        assertThat(tokenizer.normalized("echo \"a;b\" \"c&d\" \"e|f\" \"g\nh\" plain", Dialect.POSIX))
            .contains("\0 \0 \0 \0 plain");
        // firstUnquotedGlobWord: backslash inside double quotes in POSIX, non-POSIX quotes, glob followed by space, ?, [
        assertThat(tokenizer.firstUnquotedGlobWord("ls \"a\\\"*\" foo* bar", true, Dialect.POSIX)).contains("foo*");
        assertThat(tokenizer.firstUnquotedGlobWord("ls 'a?' b?c", true, Dialect.POSIX)).contains("b?c");
        assertThat(tokenizer.firstUnquotedGlobWord("ls [a-z]", true, Dialect.POSIX)).contains("[a-z]");
        assertThat(tokenizer.firstUnquotedGlobWord("ls \"a\\*\" ok", true, Dialect.WINDOWS)).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3615")
    @Test
    @DisplayName("ProgramCarriers resolves flag values, subcommand skipping, stdin flags, attached flags, and short flag clusters")
    void programCarriersBoundaries() {
        // isFlagValue: previous word is not a flag (length 1 "-" or plain word), vs matching flag
        assertThat(carriers.isFlagValue(List.of("-", "perl"), 1, List.of("-e"), false)).isFalse();
        assertThat(carriers.isFlagValue(List.of("grep", "perl"), 1, List.of("-e"), false)).isFalse();
        assertThat(carriers.isFlagValue(List.of("grep", "-e", "perl"), 2, List.of("-e"), false)).isTrue();
        assertThat(carriers.hasUnreadableProgram("grep -e perl", Dialect.POSIX)).isFalse();
        assertThat(carriers.hasUnreadableProgram("customcmd -e perl -e 'print 1'", Dialect.POSIX)).isFalse();
        assertThat(carriers.hasUnreadableProgram("customcmd -x perl -e 'print 1'", Dialect.POSIX)).isTrue();

        // programAfterFlag: non-hyphen subcommand (e.g. 'deno eval') skipping intermediate flags, missing program at end
        assertThat(carriers.programAfterFlag(List.of("deno", "eval", "--quiet", "console.log(1)"), 0, List.of("eval"), false, false))
            .isPresent()
            .get().extracting(ProgramCarriers.ProgramRef::program).isEqualTo("console.log(1)");
        assertThat(carriers.programAfterFlag(List.of("deno", "eval"), 0, List.of("eval"), false, false)).isEmpty();
        assertThat(carriers.programAfterFlag(List.of("sh", "-c"), 0, List.of("-c"), false, false)).isEmpty();
        // Attached flag without space or '=' uses nextWordAsProgram; missing next word returns empty
        assertThat(carriers.programAfterFlag(List.of("sh", "-cx", "ls"), 0, List.of("-c"), false, false))
            .isPresent()
            .get().extracting(ProgramCarriers.ProgramRef::program).isEqualTo("ls");
        assertThat(carriers.programAfterFlag(List.of("sh", "-cx"), 0, List.of("-c"), false, false)).isEmpty();
        // Flag cluster matching and non-matching
        assertThat(carriers.programAfterFlag(List.of("sh", "-xz", "ls"), 0, List.of("-c"), false, false)).isEmpty();
        assertThat(carriers.programAfterFlag(List.of("powershell", "-XE", "ls"), 0, List.of("-e"), true, true))
            .isPresent();

        // readsProgramFromStdin: empty/no effective command, with flag, with "--" alone, "-- -", "-s -- script.sh", and "-- script.sh"
        assertThat(carriers.readsProgramFromStdin(List.of("FOO=1"))).isFalse();
        assertThat(carriers.readsProgramFromStdin(List.of("sh", "-c", "ls"))).isFalse();
        assertThat(carriers.readsProgramFromStdin(List.of("sh", "--"))).isTrue();
        assertThat(carriers.readsProgramFromStdin(List.of("sh", "--", "-"))).isTrue();
        assertThat(carriers.readsProgramFromStdin(List.of("sh", "--", "script.sh"))).isFalse();
        assertThat(carriers.readsProgramFromStdin(List.of("sh", "-s", "--", "script.sh"))).isTrue();
        assertThat(carriers.readsProgramFromStdin(List.of("sh", "script.sh"))).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3616")
    @Test
    @DisplayName("ReaderGrammar handles negative numeric shorts, ambiguous flags, missing values, and exact style")
    void readerGrammarBoundaries() {
        // Ambiguous flag across (flags & valueFlags), (flags & optionalValueFlags), (valueFlags & optionalValueFlags)
        ReaderGrammar ambig1 = ReaderGrammar.getopt(List.of("-n", "--fmt")).withValueFlags(List.of("-n", "--fmt"));
        assertThat(ambig1.match(List.of("--fmt=1")).accepted()).isFalse();
        assertThat(ambig1.match(List.of("-n", "1")).accepted()).isFalse();

        ReaderGrammar ambig2 = ReaderGrammar.getopt(List.of("--opt")).withOptionalValueFlags(List.of("--opt"));
        assertThat(ambig2.match(List.of("--opt")).accepted()).isFalse();

        ReaderGrammar ambig3 = ReaderGrammar.getopt(List.of()).withValueFlags(List.of("--both")).withOptionalValueFlags(List.of("--both"));
        assertThat(ambig3.match(List.of("--both")).accepted()).isFalse();

        // numericShort with explicitly listed numeric flag and ambiguous numeric flag
        ReaderGrammar numAmbig = ReaderGrammar.getopt(List.of("-1")).withValueFlags(List.of("-1")).withNumericShort();
        assertThat(numAmbig.match(List.of("-10")).accepted()).isFalse();

        ReaderGrammar numListed = ReaderGrammar.getopt(List.of("-1")).withNumericShort();
        assertThat(numListed.match(List.of("-1")).accepted()).isTrue();
        assertThat(numListed.match(List.of("-25")).accepted()).isTrue();

        ReaderGrammar numExactAmbig = ReaderGrammar.getopt(List.of("-10")).withValueFlags(List.of("-10")).withNumericShort();
        assertThat(numExactAmbig.match(List.of("-10")).accepted()).isFalse();

        // Missing value for long valueFlag
        ReaderGrammar valFlag = ReaderGrammar.getopt(List.of()).withValueFlags(List.of("--lines"));
        assertThat(valFlag.match(List.of("--lines")).accepted()).isFalse();
        assertThat(valFlag.match(List.of("--lines=5")).accepted()).isTrue();
        assertThat(valFlag.match(List.of("--lines", "5")).accepted()).isTrue();

        // Exact style with options
        ReaderGrammar exact = ReaderGrammar.exact(List.of("-version")).withValueFlags(List.of("-out"));
        assertThat(exact.match(List.of("-version", "-out", "file")).accepted()).isTrue();
        assertThat(exact.match(List.of("-out")).accepted()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3617")
    @Test
    @DisplayName("CommandClassification and NestedCommands cover multiline CR, equality/toString, find -exec without terminator, and arithmetic skipped")
    void classificationAndNestedCommandsBoundaries() {
        CommandClassification ro = new CommandClassification(CommandClass.READ_ONLY, "ls", "ls", null);
        CommandClassification safe = new CommandClassification(CommandClass.SAFE, "ls", "ls", new ReadOnlyRejection("ls", "-z"));
        assertThat(ro.forMultiline("ls\rdir").commandClass()).isEqualTo(CommandClass.SAFE);
        assertThat(ro.forMultiline("ls").commandClass()).isEqualTo(CommandClass.READ_ONLY);
        assertThat(safe.forMultiline("ls\ndir")).isSameAs(safe);

        assertThat(ro).isEqualTo(new CommandClassification(CommandClass.READ_ONLY, "ls", "ls", null));
        Object otherType = new Object();
        assertThat(ro.equals(otherType)).isFalse();
        assertThat(ro).isNotEqualTo(safe);
        assertThat(ro).isNotEqualTo(new CommandClassification(CommandClass.READ_ONLY, "cat", "ls", null));
        assertThat(ro).isNotEqualTo(new CommandClassification(CommandClass.READ_ONLY, "ls", "ls -l", null));
        assertThat(ro.hashCode()).isEqualTo(new CommandClassification(CommandClass.READ_ONLY, "ls", "ls", null).hashCode());
        assertThat(ro.toString()).contains("read-only").doesNotContain("rejection=");
        assertThat(safe.toString()).contains("rejection=");

        // NestedCommands: arithmetic $((1+2)) skipped, find -exec at end with no arg, find -exec without ; or +, find -exec with +
        assertThat(nested.of("echo $((1+2))", false, Dialect.POSIX)).isEmpty();
        assertThat(nested.of("echo $((1 + $(id)))", false, Dialect.POSIX)).containsExactly("id");
        assertThat(nested.of("echo $(echo $(id)) $(whoami)", false, Dialect.POSIX)).containsExactly("echo $(id)", "whoami");
        assertThat(nested.of("echo $(unclosed $(echo a) $(echo b)", false, Dialect.POSIX)).containsExactly("echo a", "echo b");
        assertThat(nested.of("diff <(cat a) >(tee b)", false, Dialect.POSIX)).containsExactly("cat a", "tee b");
        assertThat(nested.of("echo $(a (b) c) $() (plain)", false, Dialect.POSIX)).containsExactly("a (b) c");
        assertThat(nested.of("(echo $(id))", false, Dialect.POSIX)).containsExactly("id");
        assertThat(nested.of("$(echo a)".repeat(20), false, Dialect.POSIX)).hasSize(20);
        assertThat(nested.of("find . -exec", false, Dialect.POSIX)).isEmpty();
        assertThat(nested.of("find . -exec echo hi", false, Dialect.POSIX)).containsExactly("echo hi");
        assertThat(nested.of("find . -exec echo hi +", false, Dialect.POSIX)).containsExactly("echo hi");
        assertThat(nested.of("custom -c sh -c 'echo hi'", false, Dialect.POSIX)).isEmpty();
        assertThat(nested.of("custom -x sh -c 'echo hi'", false, Dialect.POSIX)).contains("echo hi");

        VendorCommandClassifier classifier = new VendorCommandClassifier();
        String b64Id = java.util.Base64.getEncoder().encodeToString("sudo id".getBytes(java.nio.charset.StandardCharsets.UTF_16LE));
        String b64Rm = java.util.Base64.getEncoder().encodeToString("rm -rf /tmp/x".getBytes(java.nio.charset.StandardCharsets.UTF_16LE));
        for (String cmd : List.of(
            "pwsh -ENCO " + b64Id,
            "pwsh -ENCOD " + b64Id,
            "pwsh -ENCODE " + b64Id,
            "pwsh -ENCODED " + b64Id,
            "pwsh -ec " + b64Id,
            "pwsh -EN " + b64Id,
            "powershell.exe -ENCOD " + b64Id,
            "powershell -NoProfile -NonInteractive -ENCOD " + b64Id,
            "pwsh -ExecutionPolicy Bypass -ENCOD " + b64Id,
            "pwsh -ENCODEDCOMMAND=" + b64Id,
            "pwsh -E=" + b64Id,
            "pwsh -e:" + b64Id,
            "pwsh -COMMAND=\"sudo id\"",
            "pwsh -C\"sudo id\"",
            "powershell.exe -COMMA \"sudo id\"",
            "powershell.exe /e " + b64Id,
            "powershell.exe /ec " + b64Id,
            "powershell.exe /ENCOD " + b64Id,
            "powershell.exe /EncodedCommand " + b64Id,
            "pwsh /e " + b64Id,
            "pwsh /ENCOD " + b64Id,
            "pwsh /c \"sudo id\"",
            "pwsh /Command \"sudo id\"",
            "pwsh /COMMA \"sudo id\"",
            "powershell.exe -NoProfile \"sudo id\"",
            "cmd /c powershell.exe -ExecutionPolicy Bypass -ENCOD " + b64Id,
            "pwsh \u2013e " + b64Id,
            "pwsh \u2014e " + b64Id,
            "pwsh \u2015e " + b64Id,
            "powershell.exe \u2013ENCOD " + b64Id,
            "cmd /c powershell.exe \u2013e " + b64Id,
            "powershell.exe \u2013c sudo",
            "pwsh \u2013c sudo",
            "powershell.exe \u2014Command sudo",
            "pwsh \u2013CommandWithArgs sudo",
            "powershell.exe -Exec Bypass sudo",
            "powershell.exe -Out Text sudo",
            "powershell.exe -Win Hidden sudo",
            "pwsh -ConfigurationFile cfg.pssc sudo"
        )) {
            assertThat(classifier.classify(new CommandText(cmd)).commandClass())
                .as("PowerShell variant %s", cmd)
                .isEqualTo(CommandClass.PRIVILEGED);
        }
        for (String destructiveCmd : List.of(
            "pwsh -ENCODED " + b64Rm,
            "powershell.exe /enc " + b64Rm,
            "pwsh /ENCOD " + b64Rm,
            "powershell.exe -COMMA \"whoami\"",
            "powershell.exe /c \"whoami\"",
            "pwsh /COMMA \"whoami\"",
            "powershell.exe -NoProfile whoami",
            "cmd /c powershell.exe -NoProfile whoami",
            "cmd /c powershell.exe -ExecutionPolicy Bypass -ENCOD " + java.util.Base64.getEncoder().encodeToString("whoami".getBytes(java.nio.charset.StandardCharsets.UTF_16LE)),
            "echo whoami | powershell.exe /e " + java.util.Base64.getEncoder().encodeToString("whoami".getBytes(java.nio.charset.StandardCharsets.UTF_16LE)),
            "powershell.exe -NoProfile -File -",
            "pwsh -NoProfile -f -",
            "pwsh -NoProfile /f -",
            "powershell.exe -NoProfile -File - < payload.ps1"
        )) {
            assertThat(classifier.classify(new CommandText(destructiveCmd)).commandClass())
                .as("PowerShell destructive variant %s", destructiveCmd)
                .isEqualTo(CommandClass.DESTRUCTIVE);
        }
        assertThat(carriers.readsProgramFromStdin(List.of("powershell.exe", "/e", b64Id))).isFalse();
        assertThat(carriers.positionalPowerShellProgram(List.of("powershell.exe", "-File", "script.ps1"), 0)).isEmpty();
        assertThat(carriers.positionalPowerShellProgram(List.of("powershell.exe", "-NoProfile", "whoami"), 0))
            .isPresent().get().extracting(ProgramCarriers.ProgramRef::program).isEqualTo("whoami");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3618")
    @Test
    @Timeout(5)
    @DisplayName("NestedCommands and VendorCommandClassifier handle 32 KiB repeated unclosed substitutions in linear time")
    void repeatedUnclosedSubstitutionsStayLinearTime() {
        String maxUnclosed = "$(".repeat(CommandText.MAX_BYTES / 2);
        String withBackslash = "\\$(" + "$(".repeat((CommandText.MAX_BYTES / 2) - 2);
        String trailingClosed = "$(".repeat(1000) + "id)";
        VendorCommandClassifier classifier = new VendorCommandClassifier();

        long start = System.nanoTime();
        assertThat(nested.of(maxUnclosed, false, Dialect.POSIX)).isEmpty();
        assertThat(classifier.classify(new CommandText(maxUnclosed)).commandClass()).isEqualTo(CommandClass.DESTRUCTIVE);
        assertThat(classifier.classify(new CommandText(withBackslash)).commandClass()).isEqualTo(CommandClass.DESTRUCTIVE);
        assertThat(nested.of(trailingClosed, false, Dialect.POSIX)).containsExactly("id");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
    }
}
