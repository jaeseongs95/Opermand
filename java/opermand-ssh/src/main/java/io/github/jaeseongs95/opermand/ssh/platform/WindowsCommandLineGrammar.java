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
import java.util.Map;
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

    /** PowerShell parameters that redirect output to files or run arbitrary code on non-module executables. */
    private static final Set<String> UNIVERSAL_UNSAFE_FLAGS = Set.of(
        "-outfile", "-filepath", "-scriptblock", "-encodedcommand", "-enc", "-ec"
    );
    /** Read-only PowerShell common diagnostic parameters allowed across allowlisted module cmdlets (variable/remote params excluded). */
    private static final Set<String> SAFE_COMMON_PS_PARAMS = Set.of(
        "-verbose", "-debug", "-erroraction", "-ea", "-warningaction", "-wa"
    );
    /**
     * Explicit read-only built-in module-qualified PowerShell cmdlets and their exact safe parameter allowlists.
     * Unlisted cmdlets, unrecognized parameters, and shortened ambiguous/remote/credential/variable prefixes fail closed.
     * {@code Invoke-WebRequest} and {@code Invoke-RestMethod} are validated separately by {@link Reader#isUnsafeWebRequestArgs(List)}.
     */
    private static final Map<String, Set<String>> SAFE_MODULE_CMDLET_PARAMS = Map.ofEntries(
        Map.entry("microsoft.powershell.utility\\get-date", Set.of(
            "-date", "-year", "-month", "-day", "-hour", "-minute", "-second", "-millisecond", "-displayhint", "-uformat", "-format"
        )),
        Map.entry("microsoft.powershell.utility\\select-object", Set.of(
            "-inputobject", "-property", "-excludeproperty", "-expandproperty", "-unique", "-last", "-first", "-skip", "-skiplast", "-wait", "-index"
        )),
        Map.entry("microsoft.powershell.utility\\sort-object", Set.of(
            "-descending", "-unique", "-inputobject", "-property", "-culture", "-casesensitive"
        )),
        Map.entry("microsoft.powershell.utility\\group-object", Set.of(
            "-noelement", "-ashashtable", "-asstring", "-inputobject", "-property", "-culture", "-casesensitive"
        )),
        Map.entry("microsoft.powershell.utility\\measure-object", Set.of(
            "-inputobject", "-property", "-sum", "-average", "-maximum", "-minimum", "-line", "-word", "-character", "-ignorewhitespace"
        )),
        Map.entry("microsoft.powershell.utility\\compare-object", Set.of(
            "-referenceobject", "-differenceobject", "-syncwindow", "-property", "-excludedifferent", "-includeequal", "-passthru", "-culture", "-casesensitive"
        )),
        Map.entry("microsoft.powershell.utility\\select-string", Set.of(
            "-inputobject", "-pattern", "-path", "-literalpath", "-simplematch", "-casesensitive", "-quiet", "-list", "-include", "-exclude", "-notmatch", "-allmatches", "-encoding", "-context"
        )),
        Map.entry("microsoft.powershell.utility\\format-table", Set.of(
            "-autosize", "-repeatheader", "-hidetableheaders", "-wrap", "-property", "-groupby", "-view", "-showerror", "-displayerror", "-force", "-expand", "-inputobject"
        )),
        Map.entry("microsoft.powershell.utility\\format-list", Set.of(
            "-property", "-groupby", "-view", "-showerror", "-displayerror", "-force", "-expand", "-inputobject"
        )),
        Map.entry("microsoft.powershell.utility\\format-wide", Set.of(
            "-property", "-autosize", "-column", "-groupby", "-view", "-showerror", "-displayerror", "-force", "-expand", "-inputobject"
        )),
        Map.entry("microsoft.powershell.utility\\format-custom", Set.of(
            "-property", "-depth", "-groupby", "-view", "-showerror", "-displayerror", "-force", "-expand", "-inputobject"
        )),
        Map.entry("microsoft.powershell.utility\\format-hex", Set.of(
            "-path", "-literalpath", "-inputobject", "-encoding", "-raw"
        )),
        Map.entry("microsoft.powershell.utility\\out-string", Set.of(
            "-stream", "-width", "-inputobject"
        )),
        Map.entry("microsoft.powershell.utility\\write-output", Set.of(
            "-inputobject", "-noenumerate"
        )),
        Map.entry("microsoft.powershell.utility\\get-filehash", Set.of(
            "-path", "-literalpath", "-algorithm"
        )),
        Map.entry("microsoft.powershell.utility\\get-host", Set.of()),
        Map.entry("microsoft.powershell.utility\\get-culture", Set.of()),
        Map.entry("microsoft.powershell.utility\\get-uiculture", Set.of()),
        Map.entry("microsoft.powershell.utility\\convertto-json", Set.of(
            "-inputobject", "-depth", "-compress"
        )),
        Map.entry("microsoft.powershell.utility\\convertfrom-json", Set.of("-inputobject")),
        Map.entry("microsoft.powershell.utility\\convertto-csv", Set.of(
            "-inputobject", "-delimiter", "-useculture", "-notypeinformation"
        )),
        Map.entry("microsoft.powershell.utility\\convertfrom-csv", Set.of(
            "-delimiter", "-useculture", "-inputobject", "-header"
        )),
        Map.entry("microsoft.powershell.utility\\invoke-webrequest", Set.of()),
        Map.entry("microsoft.powershell.utility\\invoke-restmethod", Set.of()),
        Map.entry("microsoft.powershell.management\\get-location", Set.of(
            "-psprovider", "-psdrive", "-stack", "-stackname"
        )),
        Map.entry("microsoft.powershell.management\\test-path", Set.of(
            "-path", "-literalpath", "-filter", "-include", "-exclude", "-pathtype", "-type", "-isvalid", "-olderthan", "-newerthan"
        )),
        Map.entry("microsoft.powershell.management\\get-childitem", Set.of(
            "-path", "-literalpath", "-filter", "-include", "-exclude", "-recurse", "-depth", "-force", "-name", "-attributes", "-directory", "-file", "-hidden", "-readonly", "-system"
        )),
        Map.entry("microsoft.powershell.management\\get-content", Set.of(
            "-readcount", "-totalcount", "-first", "-head", "-tail", "-last", "-path", "-literalpath", "-filter", "-include", "-exclude", "-force", "-delimiter", "-wait", "-raw", "-encoding", "-stream"
        )),
        Map.entry("microsoft.powershell.management\\get-item", Set.of(
            "-path", "-literalpath", "-filter", "-include", "-exclude", "-force", "-stream"
        )),
        Map.entry("microsoft.powershell.management\\get-itemproperty", Set.of(
            "-path", "-literalpath", "-name", "-filter", "-include", "-exclude"
        )),
        Map.entry("microsoft.powershell.management\\get-process", Set.of(
            "-name", "-processname", "-id", "-pid", "-inputobject", "-includeusername", "-module", "-fileversioninfo"
        )),
        Map.entry("microsoft.powershell.management\\get-service", Set.of(
            "-name", "-servicename", "-dependentservices", "-requiredservices", "-displayname", "-include", "-exclude", "-inputobject"
        )),
        Map.entry("microsoft.powershell.management\\get-computerinfo", Set.of("-property")),
        Map.entry("microsoft.powershell.management\\get-timezone", Set.of("-id", "-listavailable", "-name")),
        Map.entry("microsoft.powershell.management\\resolve-path", Set.of("-path", "-literalpath", "-relative")),
        Map.entry("microsoft.powershell.management\\split-path", Set.of(
            "-path", "-literalpath", "-qualifier", "-noqualifier", "-parent", "-leaf", "-resolve", "-isabsolute"
        )),
        Map.entry("microsoft.powershell.management\\join-path", Set.of("-path", "-childpath", "-resolve")),
        Map.entry("microsoft.powershell.management\\get-psdrive", Set.of("-name", "-literalname", "-scope", "-psprovider")),
        Map.entry("microsoft.powershell.core\\get-command", Set.of(
            "-name", "-verb", "-noun", "-module", "-fullyqualifiedmodule", "-commandtype", "-type", "-totalcount", "-syntax", "-listimported", "-parametername", "-parametertype"
        )),
        Map.entry("microsoft.powershell.core\\get-module", Set.of(
            "-name", "-fullyqualifiedname", "-all", "-listavailable", "-psedition", "-refresh"
        ))
    );
    /** Matches RFC 3986 URI schemes with 2+ scheme characters so Windows drive paths like {@code C:\file} are not misclassified. */
    private static final Pattern URI_SCHEME_PREFIX = Pattern.compile("^[a-z][a-z0-9+.-]+:.*");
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
    private static final Set<String> TAR_UNSAFE_FLAGS = Set.of(
        "--to-command", "--checkpoint-action", "--use-compress-program", "--rsh-command",
        "--new-volume-script", "--info-script", "--files-from",
        "--extract", "--get", "--create", "--append", "--update", "--catenate", "--concatenate", "--delete",
        "-I", "-F", "-T", "-x", "-c", "-r", "-u", "-A", "-W"
    );
    private static final Set<String> SORT_UNSAFE_FLAGS = Set.of("-o", "--output", "/o", "--compress-program");
    /** Read-only certutil.exe verbs; all other flags/verbs (-encodehex, -addstore, -delstore, -importpfx, -exportpfx, -f, etc.) fail closed. */
    private static final Set<String> CERTUTIL_SAFE_VERBS = Set.of(
        "-hashfile", "/hashfile", "-verify", "/verify", "-dump", "/dump",
        "-store", "/store", "-verifystore", "/verifystore", "-?", "/?"
    );
    private static final Set<String> CERTUTIL_SAFE_AUX_FLAGS = Set.of(
        "-v", "/v", "-user", "/user", "-enterprise", "/enterprise", "-silent", "/silent"
    );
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
            if (isUnsafeModuleCmdlet(headKey) || ALWAYS_UNSAFE_EXECUTABLES.contains(exe)) {
                throw new Unknown();
            }
            if (WINDOWS_SHELL_EXES.contains(exe) && args.isEmpty()) {
                throw new Unknown();
            }
            if ("tar.exe".equals(exe) && !args.isEmpty() && !args.get(0).text().startsWith("-")) {
                String cluster = args.get(0).text();
                if (cluster.chars().anyMatch(ch -> ch == 'I' || ch == 'F' || ch == 'T' || ch == 'x' || ch == 'c' || ch == 'r' || ch == 'u' || ch == 'A' || ch == 'W')) {
                    throw new Unknown();
                }
            }
            if (isUnsafePortedUtility(exe, args)
                || ("certutil.exe".equals(exe) && isUnsafeCertutilArgs(args))
                || (WINDOWS_WEB_CMDLETS.contains(exe) && isUnsafeWebRequestArgs(args))
                || (isModuleCmdlet(headKey) && !WINDOWS_WEB_CMDLETS.contains(exe) && isUnsafeModuleCmdletArgs(headKey, args))) {
                throw new Unknown();
            }
            boolean optionsEnded = false;
            for (Word arg : args) {
                String raw = arg.text();
                if (hasWindowsUncOrDevicePath(raw)) {
                    throw new Unknown();
                }
                String lower = raw.toLowerCase(Locale.ROOT);
                String flagHead = stripFlagValue(lower);
                if (WINDOWS_SHELL_EXES.contains(exe) && !SAFE_SHELL_INFO_FLAGS.contains(lower)) {
                    throw new Unknown();
                }
                if (isUnsafePowerShellFlag(flagHead)
                    || ("sort.exe".equals(exe) && flagHead.startsWith("/o"))) {
                    throw new Unknown();
                }
                if (!optionsEnded && "--".equals(raw)) {
                    optionsEnded = true;
                    continue;
                }
                if (!optionsEnded) {
                    checkExecutableFlag(exe, raw);
                }
            }
        }

        private static boolean isModuleCmdlet(String headKey) {
            int slash = headKey.lastIndexOf('\\');
            return slash > 0 && headKey.charAt(1) != ':';
        }

        private static boolean isUnsafeModuleCmdlet(String headKey) {
            return isModuleCmdlet(headKey) && !SAFE_MODULE_CMDLET_PARAMS.containsKey(headKey);
        }

        private static boolean isUnsafeModuleCmdletArgs(String headKey, List<Word> args) {
            Set<String> allowed = SAFE_MODULE_CMDLET_PARAMS.get(headKey);
            boolean optionsEnded = false;
            for (Word arg : args) {
                String raw = arg.text();
                if (!optionsEnded && "--".equals(raw)) {
                    optionsEnded = true;
                    continue;
                }
                if (!optionsEnded && !arg.quoted() && raw.startsWith("-")) {
                    String lower = raw.toLowerCase(Locale.ROOT);
                    int colon = lower.indexOf(':');
                    String flagHead = colon > 0 ? lower.substring(0, colon) : lower;
                    if (!allowed.contains(flagHead) && !SAFE_COMMON_PS_PARAMS.contains(flagHead)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private static boolean isUnsafeCertutilArgs(List<Word> args) {
            String verb = null;
            List<String> positionals = new ArrayList<>();
            for (Word arg : args) {
                String lower = arg.text().toLowerCase(Locale.ROOT);
                if (lower.startsWith("-") || lower.startsWith("/")) {
                    if (CERTUTIL_SAFE_VERBS.contains(lower)) {
                        if (verb != null) {
                            return true;
                        }
                        verb = lower;
                    } else if (!CERTUTIL_SAFE_AUX_FLAGS.contains(lower)) {
                        return true;
                    }
                } else {
                    if (hasUriSchemeOrUnc(lower)) {
                        return true;
                    }
                    positionals.add(arg.text());
                }
            }
            if (verb == null) {
                return true;
            }
            if ("-?".equals(verb) || "/?".equals(verb)) {
                return !positionals.isEmpty();
            }
            if (positionals.isEmpty() || positionals.size() > 2) {
                return true;
            }
            if ("-store".equals(verb) || "/store".equals(verb) || "-verifystore".equals(verb) || "/verifystore".equals(verb)) {
                String storeName = positionals.get(0).trim();
                return storeName.isEmpty() || storeName.indexOf('\\') >= 0 || storeName.indexOf('/') >= 0;
            }
            return false;
        }

        private static boolean hasUriSchemeOrUnc(String lower) {
            String trimmed = lower.trim();
            if (startsWithUncOrDevicePrefix(trimmed)) {
                return true;
            }
            return trimmed.contains("://") || URI_SCHEME_PREFIX.matcher(trimmed).matches();
        }

        private static boolean hasWindowsUncOrDevicePath(String raw) {
            String trimmed = raw.trim();
            if (isUncOrDeviceSegment(trimmed)) {
                return true;
            }
            if (trimmed.startsWith("-") || trimmed.startsWith("/")) {
                int colon = trimmed.indexOf(':');
                int eq = trimmed.indexOf('=');
                int sep = colon > 0 && eq > 0 ? Math.min(colon, eq) : Math.max(colon, eq);
                if (sep > 0 && hasUncInSemicolonList(trimmed.substring(sep + 1))) {
                    return true;
                }
                if (trimmed.startsWith("-") && !trimmed.startsWith("--") && hasGluedShortOptionUnc(trimmed)) {
                    return true;
                }
            }
            return trimmed.indexOf(';') >= 0 && hasUncInSemicolonList(trimmed);
        }

        private static boolean hasUncInSemicolonList(String text) {
            int start = 0;
            while (start < text.length()) {
                int semi = text.indexOf(';', start);
                int end = semi < 0 ? text.length() : semi;
                if (isUncOrDeviceSegment(text.substring(start, end).trim())) {
                    return true;
                }
                if (semi < 0) {
                    break;
                }
                start = semi + 1;
            }
            return false;
        }

        private static boolean isUncOrDeviceSegment(String trimmed) {
            if (startsWithUncOrDevicePrefix(trimmed)) {
                return true;
            }
            if (trimmed.length() >= 7 && trimmed.regionMatches(true, 0, "file://", 0, 7)) {
                return true;
            }
            int providerSep = trimmed.indexOf("::");
            return providerSep >= 0 && startsWithUncOrDevicePrefix(trimmed.substring(providerSep + 2).trim());
        }

        private static boolean hasGluedShortOptionUnc(String trimmed) {
            int i = 1;
            while (i < trimmed.length() && Character.isLetterOrDigit(trimmed.charAt(i))) {
                i++;
            }
            return i > 1 && startsWithUncOrDevicePrefix(trimmed.substring(i));
        }

        private static boolean startsWithUncOrDevicePrefix(String text) {
            if (text.length() < 2) {
                return false;
            }
            char c0 = text.charAt(0);
            char c1 = text.charAt(1);
            return (c0 == '\\' || c0 == '/') && (c1 == '\\' || c1 == '/');
        }

        private static boolean isUnsafeWebRequestArgs(List<Word> args) {
            boolean optionsEnded = false;
            int uriCount = 0;
            for (int i = 0; i < args.size(); i++) {
                String raw = args.get(i).text();
                if (!optionsEnded && "--".equals(raw)) {
                    optionsEnded = true;
                    continue;
                }
                if (!optionsEnded && raw.startsWith("-")) {
                    int next = inspectSafeWebRequestOption(args, i, raw);
                    if (next == -1) {
                        return true;
                    }
                    if (next == -2) {
                        uriCount++;
                    } else if (next == -3) {
                        uriCount++;
                        i++;
                    } else {
                        i = next;
                    }
                    continue;
                }
                if (!PosixCommandLineGrammar.isExplicitHttpUrl(raw)) {
                    return true;
                }
                uriCount++;
            }
            return uriCount != 1;
        }

        private static int inspectSafeWebRequestOption(List<Word> args, int index, String raw) {
            String lower = raw.toLowerCase(Locale.ROOT);
            int colon = lower.indexOf(':');
            String flagHead = colon > 0 ? lower.substring(0, colon) : lower;
            String attachedVal = colon > 0 ? raw.substring(colon + 1) : null;
            if (matchesPrefix(flagHead, "-uri", 3)) {
                if (attachedVal != null) {
                    return PosixCommandLineGrammar.isExplicitHttpUrl(attachedVal) ? -2 : -1;
                }
                if (index + 1 >= args.size() || !PosixCommandLineGrammar.isExplicitHttpUrl(args.get(index + 1).text())) {
                    return -1;
                }
                return -3;
            }
            if (matchesPrefix(flagHead, "-timeoutsec", 3)
                || matchesPrefix(flagHead, "-maximumredirection", 4)
                || matchesPrefix(flagHead, "-useragent", 5)) {
                if (attachedVal != null) {
                    return index;
                }
                return index + 1 < args.size() ? index + 1 : -1;
            }
            if (attachedVal == null
                && (matchesPrefix(flagHead, "-usebasicparsing", 5) || matchesPrefix(flagHead, "-disablekeepalive", 4))) {
                return index;
            }
            return -1;
        }

        private static boolean isUnsafePortedUtility(String exe, List<Word> args) {
            return switch (exe) {
                case "git.exe" -> PosixCommandLineGrammar.isUnsafeGitArgs(argTexts(args));
                case "curl.exe" -> PosixCommandLineGrammar.isUnsafeCurlArgs(argTexts(args));
                case "wget.exe" -> PosixCommandLineGrammar.isUnsafeWgetArgs(argTexts(args));
                case "rsync.exe" -> PosixCommandLineGrammar.isUnsafeRsyncArgs(argTexts(args));
                case "uniq.exe" -> PosixCommandLineGrammar.isUnsafeUniqArgs(argTexts(args));
                case "sed.exe" -> PosixCommandLineGrammar.isUnsafeSedArgs(argTexts(args));
                case "find.exe" -> PosixCommandLineGrammar.isUnsafeFindArgs(argTexts(args));
                default -> WINDOWS_AWK_EXES.contains(exe) && PosixCommandLineGrammar.isUnsafeAwkArgs(argTexts(args));
            };
        }

        private static void checkExecutableFlag(String exe, String raw) {
            switch (exe) {
                case "tar.exe" -> failIfUnsafe(raw, TAR_UNSAFE_FLAGS, TAR_SAFE_LONG_FLAGS, TAR_SAFE_LONG_PREFIXES);
                case "sort.exe" -> failIfUnsafe(raw, SORT_UNSAFE_FLAGS, SORT_SAFE_LONG_FLAGS, SORT_SAFE_LONG_PREFIXES);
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
