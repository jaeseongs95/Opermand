package io.github.jaeseongs95.opermand.ssh.platform;

import io.github.jaeseongs95.opermand.domain.command.CommandLineAnalysis;
import io.github.jaeseongs95.opermand.domain.command.CommandLineGrammar;
import io.github.jaeseongs95.opermand.domain.command.Completeness;
import io.github.jaeseongs95.opermand.domain.command.NormalizedName;
import io.github.jaeseongs95.opermand.domain.command.SudoUse;
import io.github.jaeseongs95.opermand.domain.command.WindowsPolicyName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Reads the program and cmdlet names out of a Windows PowerShell 5.1 command line, as far as the line is plain literal text: a list of commands separated by
 * {@code ;} or {@code |}, each starting with a name that is a module-qualified cmdlet, an executable file name or an absolute executable path (optionally behind the
 * call operator {@code &} and, then only, quoted). Quotes contain literal arguments only. A bare name without an extension may be an alias or a function, so it is not
 * a name; expansion, script blocks, redirection, stop-parsing ({@code --%}), curved quotes and line breaks make the answer {@link Completeness#INCOMPLETE}, and the
 * line goes to the full evaluation. The answer is never an exception, and PowerShell never uses {@code sudo}.
 *
 * <p>The command-line name grammar is a reading that lets the approval policy compare names only; it is neither a shell evaluator nor a risk classifier
 * (명령줄 이름 문법은 승인 정책이 이름만 비교하게 하는 읽기이며 셸 평가기도 위험 분류기도 아니다). It is the port of 2.x {@code windows-command-line.mjs}; a name is the
 * comparison key of {@link WindowsPolicyName}.
 *
 * <p>The reading keeps state (the position in the line, the names found), so every call to {@link #analyze(CommandText)} makes a reader of its own; the bean
 * itself holds nothing that changes. It runs inside the JVM and starts no program.
 */
@Component
public final class WindowsCommandLineGrammar implements CommandLineGrammar {

    /** PowerShell 5.1 reads ASCII and Unicode quotes (U+2018..U+201E) and dashes (U+2013..U+2015) specially. */
    private static final Pattern CURVED_OR_DASH = Pattern.compile("[\\u2013-\\u2015\\u2018\\u2019\\u201a\\u201b\\u201c\\u201d\\u201e]");
    /** The control characters of the C0 and C1 ranges; a TAB or a line break in the line is one of them (2.x windows-command-line.mjs). */
    private static final Pattern CONTROL = Pattern.compile("[\\u0000-\\u001f\\u007f-\\u009f]");
    /** The characters that end a word. */
    private static final String WORD_END = " \t;|";
    /** The characters an unquoted word may not contain: quoting, expansion, grouping, redirection, call and comment syntax. */
    private static final String UNQUOTED_FORBIDDEN = "'\"`$@(){}[],&<>#~";
    private static final String STOP_PARSING = "--%";

    /** PowerShell parameters that redirect output to files or run arbitrary code. */
    private static final Set<String> UNIVERSAL_UNSAFE_FLAGS = Set.of(
        "-outfile", "-filepath", "-scriptblock", "-encodedcommand", "-enc", "-ec"
    );
    /** PowerShell cmdlets that execute arbitrary scripts, write files, or stop/modify system state unconditionally. */
    private static final Set<String> ALWAYS_UNSAFE_CMDLETS = Set.of(
        "invoke-expression", "invoke-command", "start-process",
        "out-file", "set-content", "add-content", "clear-content",
        "new-item", "remove-item", "copy-item", "move-item", "rename-item",
        "stop-process", "stop-service", "restart-service",
        "microsoft.powershell.utility\\invoke-expression",
        "microsoft.powershell.core\\invoke-command",
        "microsoft.powershell.management\\start-process",
        "microsoft.powershell.utility\\out-file",
        "microsoft.powershell.management\\set-content",
        "microsoft.powershell.management\\add-content",
        "microsoft.powershell.management\\clear-content",
        "microsoft.powershell.management\\new-item",
        "microsoft.powershell.management\\remove-item",
        "microsoft.powershell.management\\copy-item",
        "microsoft.powershell.management\\move-item",
        "microsoft.powershell.management\\rename-item",
        "microsoft.powershell.management\\stop-process",
        "microsoft.powershell.management\\stop-service",
        "microsoft.powershell.management\\restart-service"
    );
    /** Windows script-host executables that execute arbitrary scripts regardless of flags. */
    private static final Set<String> ALWAYS_UNSAFE_EXECUTABLES = Set.of(
        "wscript.exe", "cscript.exe", "mshta.exe"
    );
    /** Windows shell executables whose arguments (including positional commands and prefix flags) execute arbitrary commands. */
    private static final Set<String> WINDOWS_SHELL_EXES = Set.of(
        "powershell.exe", "pwsh.exe", "powershell_ise.exe", "cmd.exe"
    );
    private static final Set<String> WINDOWS_AWK_EXES = Set.of(
        "awk.exe", "gawk.exe", "mawk.exe", "nawk.exe"
    );
    private static final Set<String> WINDOWS_WEB_CMDLETS = Set.of(
        "invoke-webrequest", "invoke-restmethod"
    );
    private static final Set<String> SAFE_SHELL_INFO_FLAGS = Set.of(
        "-?", "/?", "-h", "-help", "--help", "-v", "-version", "--version"
    );
    private static final Set<String> GIT_UNSAFE_FLAGS = Set.of(
        "-c", "-C", "-u", "--config", "--config-env", "--exec-path", "--upload-pack", "--receive-pack", "--output", "-o", "--ext-diff"
    );
    private static final Set<String> CURL_UNSAFE_FLAGS = Set.of(
        "-o", "--output", "-O", "--remote-name", "--remote-name-all", "-T", "--upload-file", "-d", "--data",
        "--data-raw", "--data-binary", "--data-urlencode", "-F", "--form", "-X", "--request", "-K", "--config",
        "-D", "--dump-header", "-c", "--cookie-jar", "-Q", "--quote", "-J", "--remote-header-name", "-a", "--append",
        "--trace", "--trace-ascii",
        "--stderr", "--output-dir", "-w", "--write-out", "-:", "--next", "--url", "--etag-save", "--libcurl", "--trace-config"
    );
    private static final Set<String> TAR_UNSAFE_FLAGS = Set.of(
        "--to-command", "--checkpoint-action", "--use-compress-program", "--rsh-command",
        "--new-volume-script", "--info-script", "--files-from",
        "--extract", "--get", "--create", "--append", "--update", "--catenate", "--concatenate", "--delete",
        "-I", "-F", "-T", "-x", "-c", "-r", "-u", "-A", "-W"
    );
    private static final Set<String> SORT_UNSAFE_FLAGS = Set.of("-o", "--output", "/o", "--compress-program");
    private static final Set<String> CERTUTIL_UNSAFE_FLAGS = Set.of(
        "-urlcache", "-decode", "-encode", "-decodehex", "-f",
        "/urlcache", "/decode", "/encode", "/decodehex", "/f"
    );
    private static final Set<String> GIT_SAFE_LONG_FLAGS = Set.of(
        "--version", "--help", "--no-pager", "--paginate", "--oneline", "--stat", "--short", "--porcelain", "--branch", "--all", "--graph",
        "--decorate", "--name-only", "--name-status", "--cached", "--staged", "--format", "--pretty", "--max-count", "--since", "--until",
        "--author", "--grep", "--abbrev-commit", "--no-merges", "--show-toplevel", "--is-inside-work-tree", "--shortstat", "--numstat",
        "--summary", "--word-diff", "--color", "--no-color", "--patch", "--unified"
    );
    private static final Set<String> GIT_SAFE_LONG_PREFIXES = Set.of(
        "--format=", "--pretty=", "--max-count=", "--since=", "--until=", "--author=", "--grep=", "--word-diff=", "--color=", "--unified=", "--decorate="
    );
    private static final Set<String> CURL_SAFE_LONG_FLAGS = Set.of(
        "--silent", "--show-error", "--fail", "--location", "--head", "--include", "--verbose", "--max-time", "--connect-timeout",
        "--header", "--user-agent", "--compressed", "--http1.1", "--http2", "--ipv4", "--ipv6", "--version", "--help"
    );
    private static final Set<String> CURL_SAFE_LONG_PREFIXES = Set.of("--max-time=", "--connect-timeout=", "--header=", "--user-agent=");
    private static final Set<String> TAR_SAFE_LONG_FLAGS = Set.of(
        "--list", "--verbose", "--gzip", "--bzip2", "--xz", "--zstd", "--file", "--directory", "--numeric-owner", "--utc", "--full-time", "--version", "--help"
    );
    private static final Set<String> TAR_SAFE_LONG_PREFIXES = Set.of("--file=", "--directory=");
    private static final Set<String> SORT_SAFE_LONG_FLAGS = Set.of(
        "--reverse", "--numeric-sort", "--general-numeric-sort", "--human-numeric-sort", "--month-sort", "--version-sort", "--unique",
        "--ignore-case", "--ignore-leading-blanks", "--dictionary-order", "--stable", "--check", "--merge", "--key", "--field-separator",
        "--zero-terminated", "--version", "--help"
    );
    private static final Set<String> SORT_SAFE_LONG_PREFIXES = Set.of("--key=", "--field-separator=", "--check=");

    @Override
    public CommandLineAnalysis analyze(CommandText command) {
        Reading reading = new Reader(command.value()).read();
        Completeness completeness = reading.complete() && !reading.names().isEmpty() ? Completeness.COMPLETE : Completeness.INCOMPLETE;
        return new CommandLineAnalysis(reading.names(), completeness, SudoUse.NO_SUDO);
    }

    @Override
    public NormalizedName normalize(String proposedName) {
        return WindowsPolicyName.parse(proposedName);
    }

    @Override
    public TargetOs platform() {
        return TargetOs.WINDOWS;
    }

    /** What one reader found: the names (comparison keys) in the order they were found and whether it is sure of the line. */
    private record Reading(List<String> names, boolean complete) {
    }

    /** A word of a command and whether it was written in quotes. */
    private record Word(String text, boolean quoted) {
    }

    /**
     * The "this line is not something the grammar knows" signal of the reader. It is control flow inside one {@link Reader#read()}, the counterpart of the
     * JavaScript {@code unknown()} that throws, and it never leaves the reader: the answer of the grammar is a value.
     */
    private static final class Unknown extends RuntimeException {

        @Serial
        private static final long serialVersionUID = 1L;

        Unknown() {
            super(null, null, false, false);
        }
    }

    /** One reading of one line. It is made for one call and thrown away, so its state never reaches another call. */
    private static final class Reader {

        /** What {@link #at(int)} answers beyond the end of the line. */
        private static final int END = -1;

        private final String source;
        private final Set<String> names = new LinkedHashSet<>();
        private int index;

        Reader(String source) {
            this.source = source;
        }

        Reading read() {
            boolean complete = true;
            try {
                if (!withinLimit() || new Utf8Text(source).isBlank() || CURVED_OR_DASH.matcher(source).find() || CONTROL.matcher(source).find()) {
                    throw new Unknown();
                }
                commands();
            } catch (Unknown refused) {
                // The line is not one the grammar knows: the names found so far are kept and the answer is incomplete.
                complete = false;
            }
            return new Reading(new ArrayList<>(names), complete);
        }

        private boolean withinLimit() {
            return source.length() <= CommandText.MAX_BYTES && Utf8Text.isWellFormed(source)
                && source.getBytes(StandardCharsets.UTF_8).length <= CommandText.MAX_BYTES;
        }

        /** The UTF-16 code unit at the position, or {@link #END}. */
        private int at(int position) {
            return position >= 0 && position < source.length() ? source.charAt(position) : END;
        }

        private void whitespace() {
            while (at(index) == ' ' || at(index) == '\t') {
                index++;
            }
        }

        private void commands() {
            while (index < source.length()) {
                whitespace();
                boolean callOperator = false;
                if (at(index) == '&') {
                    callOperator = true;
                    index++;
                    whitespace();
                }
                Word head = word();
                if (!(WindowsPolicyName.parse(head.text()) instanceof NormalizedName.Accepted accepted) || (head.quoted() && !callOperator)) {
                    throw new Unknown();
                }
                String key = accepted.name().key();
                names.add(key);
                List<Word> args = new ArrayList<>();
                whitespace();
                while (index < source.length() && source.charAt(index) != ';' && source.charAt(index) != '|') {
                    args.add(word());
                    whitespace();
                }
                checkDangerousFlags(key, args);
                if (index == source.length()) {
                    break;
                }
                char separator = source.charAt(index);
                index++;
                whitespace();
                if (index == source.length()) {
                    if (separator == '|') {
                        throw new Unknown();
                    }
                    break;
                }
                if (source.charAt(index) == ';' || source.charAt(index) == '|') {
                    throw new Unknown();
                }
            }
        }

        private Word word() {
            char quote = at(index) == '\'' || at(index) == '"' ? source.charAt(index++) : 0;
            StringBuilder text = new StringBuilder();
            if (quote != 0) {
                boolean closed = false;
                while (index < source.length()) {
                    char character = source.charAt(index);
                    index++;
                    if (character == quote) {
                        if (quote == '\'' && at(index) == '\'') {
                            text.append('\'');
                            index++;
                            continue;
                        }
                        closed = true;
                        break;
                    }
                    if (quote == '"' && (character == '$' || character == '`')) {
                        throw new Unknown();
                    }
                    text.append(character);
                }
                if (!closed || (index < source.length() && WORD_END.indexOf(source.charAt(index)) < 0)) {
                    throw new Unknown();
                }
            } else {
                while (index < source.length() && WORD_END.indexOf(source.charAt(index)) < 0) {
                    char character = source.charAt(index);
                    index++;
                    if (UNQUOTED_FORBIDDEN.indexOf(character) >= 0) {
                        throw new Unknown();
                    }
                    text.append(character);
                }
                if (text.isEmpty() || STOP_PARSING.contentEquals(text)) {
                    throw new Unknown();
                }
            }
            return new Word(text.toString(), quote != 0);
        }

        /**
         * Flags known file-writing, code-execution, and interpreter flags on Windows PowerShell cmdlets and common executables
         * as {@link Unknown} ({@code INCOMPLETE}) so {@code COMMAND_SET} cannot auto-approve arbitrary mutation or execution.
         */
        private void checkDangerousFlags(String headKey, List<Word> args) {
            String exe = executableBasename(headKey);
            if (ALWAYS_UNSAFE_CMDLETS.contains(headKey) || ALWAYS_UNSAFE_EXECUTABLES.contains(exe)) {
                throw new Unknown();
            }
            if (args.isEmpty()) {
                return;
            }
            if ("git.exe".equals(exe) && args.stream().anyMatch(w -> "config".equalsIgnoreCase(w.text()))) {
                throw new Unknown();
            }
            if ("tar.exe".equals(exe) && !args.get(0).text().startsWith("-")) {
                String cluster = args.get(0).text();
                if (cluster.chars().anyMatch(ch -> ch == 'I' || ch == 'F' || ch == 'T' || ch == 'x' || ch == 'c' || ch == 'r' || ch == 'u' || ch == 'A' || ch == 'W')) {
                    throw new Unknown();
                }
            }
            if (isUnsafePortedUtility(exe, args)) {
                throw new Unknown();
            }
            boolean optionsEnded = false;
            for (Word arg : args) {
                String raw = arg.text();
                String lower = raw.toLowerCase(Locale.ROOT);
                String flagHead = stripFlagValue(lower);
                if (WINDOWS_SHELL_EXES.contains(exe) && !SAFE_SHELL_INFO_FLAGS.contains(lower)) {
                    throw new Unknown();
                }
                if (isUnsafePowerShellFlag(flagHead)
                    || (WINDOWS_WEB_CMDLETS.contains(exe) && isUnsafeWebRequestFlag(flagHead))
                    || ("sort.exe".equals(exe) && flagHead.startsWith("/o"))) {
                    throw new Unknown();
                }
                if (!optionsEnded && "--".equals(raw)) {
                    optionsEnded = true;
                    continue;
                }
                if (!optionsEnded) {
                    checkExecutableFlag(exe, raw, flagHead);
                }
            }
        }

        private static boolean isUnsafePortedUtility(String exe, List<Word> args) {
            return switch (exe) {
                case "wget.exe" -> PosixCommandLineGrammar.isUnsafeWgetArgs(argTexts(args));
                case "rsync.exe" -> PosixCommandLineGrammar.isUnsafeRsyncArgs(argTexts(args));
                case "uniq.exe" -> PosixCommandLineGrammar.isUnsafeUniqArgs(argTexts(args));
                case "sed.exe" -> PosixCommandLineGrammar.isUnsafeSedArgs(argTexts(args));
                case "find.exe" -> PosixCommandLineGrammar.isUnsafeFindArgs(argTexts(args));
                default -> WINDOWS_AWK_EXES.contains(exe) && PosixCommandLineGrammar.isUnsafeAwkArgs(argTexts(args));
            };
        }

        private static void checkExecutableFlag(String exe, String raw, String flagHead) {
            switch (exe) {
                case "git.exe" -> failIfUnsafe(raw, GIT_UNSAFE_FLAGS, GIT_SAFE_LONG_FLAGS, GIT_SAFE_LONG_PREFIXES);
                case "curl.exe" -> failIfUnsafe(raw, CURL_UNSAFE_FLAGS, CURL_SAFE_LONG_FLAGS, CURL_SAFE_LONG_PREFIXES);
                case "tar.exe" -> failIfUnsafe(raw, TAR_UNSAFE_FLAGS, TAR_SAFE_LONG_FLAGS, TAR_SAFE_LONG_PREFIXES);
                case "sort.exe" -> failIfUnsafe(raw, SORT_UNSAFE_FLAGS, SORT_SAFE_LONG_FLAGS, SORT_SAFE_LONG_PREFIXES);
                case "certutil.exe" -> {
                    if (CERTUTIL_UNSAFE_FLAGS.contains(flagHead)) {
                        throw new Unknown();
                    }
                }
                default -> {
                    // No additional executable-specific flags.
                }
            }
        }

        private static void failIfUnsafe(String arg, Set<String> unsafeFlags, Set<String> safeLongExact, Set<String> safeLongPrefixes) {
            if (matchesPosixFlag(arg, unsafeFlags) || !isAllowedLongFlag(arg, safeLongExact, safeLongPrefixes)) {
                throw new Unknown();
            }
        }

        private static boolean isAllowedLongFlag(String arg, Set<String> safeExact, Set<String> safePrefixes) {
            if (!arg.startsWith("--") || safeExact.contains(arg)) {
                return true;
            }
            for (String prefix : safePrefixes) {
                if (arg.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        private static List<String> argTexts(List<Word> args) {
            List<String> out = new ArrayList<>(args.size());
            for (Word w : args) {
                out.add(w.text());
            }
            return out;
        }

        private static String executableBasename(String key) {
            int slash = Math.max(key.lastIndexOf('\\'), key.lastIndexOf('/'));
            return slash >= 0 ? key.substring(slash + 1) : key;
        }

        private static String stripFlagValue(String lowerArg) {
            int sep = lowerArg.indexOf(':');
            int eq = lowerArg.indexOf('=');
            int cut = sep >= 0 && eq >= 0 ? Math.min(sep, eq) : Math.max(sep, eq);
            return cut > 0 ? lowerArg.substring(0, cut) : lowerArg;
        }

        private static boolean isUnsafePowerShellFlag(String flagHead) {
            if (UNIVERSAL_UNSAFE_FLAGS.contains(flagHead)) {
                return true;
            }
            return matchesPrefix(flagHead, "-outfile", 4)
                || matchesPrefix(flagHead, "-filepath", 6)
                || matchesPrefix(flagHead, "-scriptblock", 7)
                || matchesPrefix(flagHead, "-encodedcommand", 4);
        }

        private static boolean isUnsafeWebRequestFlag(String flagHead) {
            return matchesPrefix(flagHead, "-method", 3)
                || matchesPrefix(flagHead, "-infile", 3)
                || matchesPrefix(flagHead, "-body", 2)
                || matchesPrefix(flagHead, "-form", 3);
        }

        private static boolean matchesPrefix(String flagHead, String canonicalFlag, int minLength) {
            return flagHead.length() >= minLength && canonicalFlag.startsWith(flagHead);
        }

        private static boolean matchesPosixFlag(String arg, Set<String> flags) {
            if (flags.contains(arg)) {
                return true;
            }
            int eq = arg.indexOf('=');
            if (eq > 0 && flags.contains(arg.substring(0, eq))) {
                return true;
            }
            if (arg.length() > 2 && arg.charAt(0) == '-' && arg.charAt(1) != '-') {
                if (flags.contains(arg.substring(0, 2))) {
                    return true;
                }
                for (int k = 1; k < arg.length(); k++) {
                    char flag = arg.charAt(k);
                    if (flags.contains("-" + flag)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }
}
