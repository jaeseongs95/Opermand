package io.github.jaeseongs95.opermand.ssh.platform;

import io.github.jaeseongs95.opermand.domain.command.CommandLineAnalysis;
import io.github.jaeseongs95.opermand.domain.command.CommandLineGrammar;
import io.github.jaeseongs95.opermand.domain.command.Completeness;
import io.github.jaeseongs95.opermand.domain.command.LinuxPolicyName;
import io.github.jaeseongs95.opermand.domain.command.NormalizedName;
import io.github.jaeseongs95.opermand.domain.command.SudoUse;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the program names out of a POSIX shell command line (the grammar of {@code sh}, {@code bash}, {@code dash} and {@code zsh} as far as a name policy needs
 * it): every simple command of a list, pipeline or {@code &&}/{@code ||} chain, the literal command of {@code $(...)} and back-quote substitutions, the program
 * behind {@code sudo} and its flags, and the line given to {@code sh|bash|dash|zsh -c}. It also says whether the line uses {@code sudo}. A construct it does not
 * know (an expansion, a here-document, a subshell, a reserved word, a line break, more than 16 levels of nesting) makes the answer
 * {@link Completeness#INCOMPLETE}; the answer is never an exception.
 *
 * <p>The command-line name grammar is a reading that lets the approval policy compare names only; it is neither a shell evaluator nor a risk classifier
 * (명령줄 이름 문법은 승인 정책이 이름만 비교하게 하는 읽기이며 셸 평가기도 위험 분류기도 아니다). It is the port of 2.x {@code command-line.mjs}. What a program
 * does with its arguments is not looked at: a registered program owns its argument capabilities, including interpreters.
 *
 * <p>The reading keeps state (the position in the line, the names found), so every call to {@link #analyze(CommandText)} makes a reader of its own; the bean
 * itself holds nothing that changes. It runs inside the JVM and starts no program.
 */
public final class PosixCommandLineGrammar implements CommandLineGrammar {

    /** The depth of nested wrappers ({@code sudo}, {@code sh -c}, prefix wrappers) and substitutions a line may have. */
    private static final int MAX_NESTING = 16;
    /** Shell reserved words: a line that starts a command with one of them is compound syntax this grammar does not read. */
    private static final Set<String> RESERVED = Set.of("if", "then", "else", "elif", "fi", "for", "while", "until", "do", "done", "case", "esac", "function", "select",
        "time", "!", "{", "}");
    /** Programs that escalate or switch user privileges. */
    private static final Set<String> PRIVILEGE_WRAPPERS = Set.of("sudo", "su", "doas", "runuser", "pkexec", "run0", "sudo-rs", "gosu", "su-exec", "pfexec", "setpriv");
    /** Prefix wrappers whose inner command must be unwrapped recursively so privilege wrappers and denied commands cannot hide behind them. */
    private static final Set<String> PREFIX_WRAPPERS = Set.of("env", "timeout", "nice", "ionice", "stdbuf", "nohup", "setsid", "command", "builtin", "exec");
    /** Command-launching wrappers whose inner invocation cannot be statically bounded: always INCOMPLETE, while scanning literal arguments for privilege wrappers. */
    private static final Set<String> OPAQUE_WRAPPERS = Set.of("xargs", "parallel", "watch", "strace", "ltrace", "chrt", "taskset", "eval", "source", ".", "nsenter",
        "chroot", "unshare", "flock", "script");
    private static final Set<String> SUDO_PLAIN_FLAGS = Set.of("-n", "--non-interactive", "-H", "-E", "--preserve-env", "-S", "-k");
    /** The sudo flags that take the next word as their value. */
    private static final Set<String> SUDO_VALUE_FLAGS = Set.of("-u", "--user", "-g", "--group", "-h", "--host", "-p", "--prompt", "-C", "-T", "-R", "-D");
    /** The sudo flags that only ask for information; they are accepted when nothing follows them. */
    private static final Set<String> SUDO_INFO_FLAGS = Set.of("-l", "--list", "-v", "--validate", "-V", "--version", "--help");
    private static final Set<String> DOAS_PLAIN_FLAGS = Set.of("-n", "-s", "-L");
    private static final Set<String> DOAS_VALUE_FLAGS = Set.of("-u", "-C");
    private static final Set<String> PKEXEC_PLAIN_FLAGS = Set.of("--keep-cwd", "--disable-internal-agent");
    private static final Set<String> PKEXEC_VALUE_FLAGS = Set.of("--user");
    private static final Set<String> PKEXEC_ASSIGNED_PREFIXES = Set.of("--user=");
    private static final Set<String> PFEXEC_VALUE_FLAGS = Set.of("-P");
    private static final Set<String> RUN0_PLAIN_FLAGS = Set.of("--no-ask-password", "--pipe", "--pty");
    private static final Set<String> RUN0_VALUE_FLAGS = Set.of("-u", "--user", "-g", "--group", "-D", "--chdir", "--description", "--unit", "--slice");
    private static final Set<String> RUN0_ASSIGNED_PREFIXES = Set.of("--user=", "--group=", "--chdir=", "--description=", "--unit=", "--slice=");
    private static final Set<String> SETPRIV_PLAIN_FLAGS = Set.of("--clear-groups", "--init-groups", "--keep-groups", "--no-new-privs", "--reset-env");
    private static final Set<String> SETPRIV_VALUE_FLAGS = Set.of("--reuid", "--regid", "--groups", "--inh-caps", "--ambient-caps", "--bounding-set", "--securebits", "--pdeathsig",
        "--selinux-label", "--apparmor-profile");
    private static final Set<String> SETPRIV_ASSIGNED_PREFIXES = Set.of("--reuid=", "--regid=", "--groups=", "--inh-caps=", "--ambient-caps=", "--bounding-set=", "--securebits=",
        "--pdeathsig=", "--selinux-label=", "--apparmor-profile=");
    private static final Set<String> ENV_PLAIN_FLAGS = Set.of("-i", "-0", "--ignore-environment", "--null", "-v", "--debug");
    private static final Set<String> ENV_VALUE_FLAGS = Set.of("-u", "--unset", "-C", "--chdir");
    private static final Set<String> TIMEOUT_PLAIN_FLAGS = Set.of("--preserve-status", "--foreground", "-v", "--verbose");
    private static final Set<String> TIMEOUT_VALUE_FLAGS = Set.of("-k", "--kill-after", "-s", "--signal");
    private static final Set<String> IONICE_PLAIN_FLAGS = Set.of("-t", "--ignore");
    private static final Set<String> IONICE_VALUE_FLAGS = Set.of("-c", "--class", "-n", "--classdata");
    private static final Set<String> IONICE_PID_FLAGS = Set.of("-p", "-P", "-u");
    private static final Set<String> STDBUF_VALUE_FLAGS = Set.of("-i", "--input", "-o", "--output", "-e", "--error");
    private static final Set<String> SETSID_PLAIN_FLAGS = Set.of("-c", "--ctty", "-f", "--fork", "-w", "--wait");
    private static final Set<String> SHELLS = Set.of("sh", "bash", "dash", "zsh");
    private static final Set<String> SHELL_PLAIN_FLAGS = Set.of("--noprofile", "--norc", "--posix", "--restricted");
    private static final Set<String> AWK_NAMES = Set.of("awk", "gawk", "mawk", "nawk");
    private static final Set<String> FIND_EXEC_FLAGS = Set.of("-exec", "-execdir", "-ok", "-okdir");
    private static final Set<String> FIND_MUTATING_FLAGS = Set.of("-delete", "-fprint", "-fprint0", "-fprintf", "-fls");
    private static final SharedCommandUtilityRules UTILITY_RULES = new SharedCommandUtilityRules();
    private static final Set<String> SED_SAFE_LONG_FLAGS = Set.of(
        "--quiet", "--silent", "--regexp-extended", "--posix", "--separate", "--unbuffered", "--null-data", "--zero-terminated", "--debug", "--version", "--help"
    );
    private static final Set<Character> SED_SAFE_SHORT_BOOLEAN_FLAGS = Set.of('n', 'E', 'r', 's', 'u', 'z');
    private static final Set<String> AWK_SAFE_LONG_BOOLEAN_FLAGS = Set.of(
        "--posix", "--traditional", "--non-decimal-data", "--bignum", "--version", "--help"
    );
    private static final Set<String> AWK_SAFE_LONG_VALUE_FLAGS = Set.of("--field-separator", "--assign");
    private static final Set<String> AWK_SAFE_LONG_VALUE_PREFIXES = Set.of("--field-separator=", "--assign=");
    private static final Set<Character> AWK_SAFE_SHORT_BOOLEAN_FLAGS = Set.of('P', 'c', 'n', 'M', 'V', 'h', 'b', 'r', 'N', 'O', 's');
    private static final Set<Character> AWK_SAFE_SHORT_VALUE_FLAGS = Set.of('F', 'v');
    private static final Set<String> CURL_SAFE_LONG_FLAGS = Set.of(
        "--silent", "--show-error", "--fail", "--location", "--head", "--include", "--verbose",
        "--compressed", "--http1.1", "--http2", "--ipv4", "--ipv6", "--version", "--help"
    );
    private static final Set<String> CURL_SAFE_LONG_VALUE_FLAGS = Set.of("--max-time", "--connect-timeout", "--user-agent");
    private static final Set<String> CURL_SAFE_LONG_VALUE_PREFIXES = Set.of("--max-time=", "--connect-timeout=", "--user-agent=");
    private static final Set<Character> CURL_SAFE_SHORT_BOOLEAN_FLAGS = Set.of('s', 'S', 'f', 'L', 'I', 'i', 'v', '4', '6', 'V', 'h', 'k', 'g', 'N');
    private static final Set<Character> CURL_SAFE_SHORT_VALUE_FLAGS = Set.of('m', 'A');
    private static final Set<String> WGET_SAFE_LONG_FLAGS = Set.of(
        "--spider", "--server-response", "--quiet", "--verbose", "--no-verbose", "--version", "--help", "--inet4-only", "--inet6-only"
    );
    private static final Set<String> WGET_SAFE_LONG_VALUE_FLAGS = Set.of(
        "--timeout", "--dns-timeout", "--connect-timeout", "--read-timeout", "--tries", "--max-redirect", "--user-agent", "--header"
    );
    private static final Set<Character> WGET_SAFE_SHORT_BOOLEAN_FLAGS = Set.of('q', 'v', 'S', 'V', 'h', '4', '6');
    private static final Set<Character> WGET_SAFE_SHORT_VALUE_FLAGS = Set.of('T', 't', 'U');
    private static final Set<String> UNIQ_SAFE_LONG_FLAGS = Set.of(
        "--count", "--repeated", "--unique", "--ignore-case", "--zero-terminated", "--version", "--help"
    );
    private static final Set<String> UNIQ_SAFE_LONG_OPTIONAL_FLAGS = Set.of("--all-repeated", "--group");
    private static final Set<String> UNIQ_SAFE_LONG_VALUE_FLAGS = Set.of("--skip-fields", "--skip-chars", "--check-chars");
    private static final Set<Character> UNIQ_SAFE_SHORT_BOOLEAN_FLAGS = Set.of('c', 'd', 'u', 'i', 'z', 'D');
    private static final Set<Character> UNIQ_SAFE_SHORT_VALUE_FLAGS = Set.of('f', 's', 'w');
    /** The text of a program name that is written literally (the 2.x character class; the policy name adds its own 80-character limit). */
    private static final Pattern PROGRAM_NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.+-]*");
    private static final Pattern ENV_ASSIGNMENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*=.*");
    private static final Pattern NICE_SHORT_ADJUSTMENT = Pattern.compile("-[0-9]+");
    private static final Pattern STDBUF_SHORT_COMBINED = Pattern.compile("-[ioe](?:[0-9]+[KMGTP]?|L)");
    /** The option letters of a shell, with at most one {@code c} (2.x command-line.mjs). */
    private static final Pattern SHELL_FLAG = Pattern.compile("[+-][abefhkmnprtuvxBCEHPTils]*(?:c[abefhkmnprtuvxBCEHPTils]*)?");
    private static final Pattern SUDO_ASSIGNED_OPTION = Pattern.compile("--(?:user|group|host|prompt|preserve-env)=");
    /** A file descriptor number in front of a redirection operator, such as the {@code 2} of {@code 2>/tmp/file}. */
    private static final Pattern DESCRIPTOR = Pattern.compile("[0-9]+(?=[<>])");
    private static final Pattern VARIABLE = Pattern.compile("\\$(?:[A-Za-z_][A-Za-z0-9_]*|[0-9@*#?$!-])");
    /** The characters that end a word when no quote is open (the JavaScript class {@code [ \t;&|()<>]}). */
    private static final String WORD_END = " \t;&|()<>";
    /** The characters that make a word a pattern or expansion (the JavaScript class {@code [*?\[\]{}~]}). */
    private static final String PATTERN_CHARACTERS = "*?[]{}~";
    /** The characters a backslash keeps escaping inside double quotes. */
    private static final String ESCAPED_IN_DOUBLE_QUOTES = "$`\"\\";
    private static final String SUDO = "sudo";

    @Override
    public CommandLineAnalysis analyze(CommandText command) {
        Reading reading = new Reader(command.value(), 0).read();
        Completeness completeness = reading.complete() && !reading.names().isEmpty() ? Completeness.COMPLETE : Completeness.INCOMPLETE;
        SudoUse sudo = reading.usesSudo() ? SudoUse.USES_SUDO : SudoUse.NO_SUDO;
        return new CommandLineAnalysis(reading.names(), completeness, sudo);
    }

    @Override
    public NormalizedName normalize(String proposedName) {
        return LinuxPolicyName.parse(proposedName);
    }

    @Override
    public TargetOs platform() {
        return TargetOs.LINUX;
    }

    static boolean isUnsafeFindArgs(List<String> args) {
        for (String arg : args) {
            String lower = arg.toLowerCase(java.util.Locale.ROOT);
            if (FIND_MUTATING_FLAGS.contains(lower) || FIND_EXEC_FLAGS.contains(lower)) {
                return true;
            }
        }
        return false;
    }

    static boolean isUnsafeSedArgs(List<String> args) {
        return evaluateSedArgs(args).unsafeEffect();
    }

    static boolean isUnsafeAwkArgs(List<String> args) {
        return evaluateAwkArgs(args).unsafeEffect();
    }

    private record ArgCheck(boolean unsafeEffect, boolean usesSudo) {
    }

    private static ArgCheck evaluateSedArgs(List<String> args) {
        SedScanState state = new SedScanState();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (!state.endOfFlags && "--".equals(arg)) {
                state.endOfFlags = true;
                continue;
            }
            if (!state.endOfFlags && arg.startsWith("-") && arg.length() > 1) {
                i = scanSedOption(args, i, arg, state);
                continue;
            }
            if (!state.hasExplicitExpression && !state.positionalScriptChecked) {
                state.positionalScriptChecked = true;
                state.inspectScript(arg);
            }
        }
        return new ArgCheck(state.unsafe, state.sudo);
    }

    private static int scanSedOption(List<String> args, int index, String arg, SedScanState state) {
        if ("--expression".equals(arg)) {
            state.hasExplicitExpression = true;
            if (index + 1 < args.size()) {
                state.inspectScript(args.get(index + 1));
                return index + 1;
            }
            return index;
        }
        if (arg.startsWith("--expression=")) {
            state.hasExplicitExpression = true;
            state.inspectScript(arg.substring("--expression=".length()));
            return index;
        }
        if (arg.startsWith("--")) {
            if (!SED_SAFE_LONG_FLAGS.contains(arg)) {
                state.unsafe = true;
            }
            return index;
        }
        return scanSedShortFlags(args, index, arg, state);
    }

    private static int scanSedShortFlags(List<String> args, int index, String arg, SedScanState state) {
        for (int k = 1; k < arg.length(); k++) {
            char flag = arg.charAt(k);
            if (flag == 'i' || flag == 'I' || flag == 'f') {
                state.unsafe = true;
                if (flag == 'f' && k + 1 == arg.length() && index + 1 < args.size()) {
                    state.sudo |= Reader.containsPrivilegeWrapper(args.get(index + 1));
                    return index + 1;
                }
                return index;
            }
            if (flag == 'e') {
                state.hasExplicitExpression = true;
                if (k + 1 < arg.length()) {
                    state.inspectScript(arg.substring(k + 1));
                    return index;
                }
                if (index + 1 < args.size()) {
                    state.inspectScript(args.get(index + 1));
                    return index + 1;
                }
                return index;
            }
            if (flag == 'l') {
                return scanSedLineLengthFlag(args, index, arg, k, state);
            }
            if (!SED_SAFE_SHORT_BOOLEAN_FLAGS.contains(flag)) {
                state.unsafe = true;
            }
        }
        return index;
    }

    private static int scanSedLineLengthFlag(List<String> args, int index, String arg, int flagPos, SedScanState state) {
        if (flagPos + 1 < arg.length()) {
            if (!isAsciiDigits(arg.substring(flagPos + 1))) {
                state.unsafe = true;
            }
            return index;
        }
        if (index + 1 < args.size() && isAsciiDigits(args.get(index + 1))) {
            return index + 1;
        }
        state.unsafe = true;
        return index;
    }

    private static boolean isAsciiDigits(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static final class SedScanState {
        boolean unsafe;
        boolean sudo;
        boolean hasExplicitExpression;
        boolean endOfFlags;
        boolean positionalScriptChecked;

        void inspectScript(String script) {
            if (Reader.isDangerousSedScript(script)) {
                unsafe = true;
                sudo |= Reader.containsPrivilegeWrapper(script);
            }
        }
    }

    private static ArgCheck evaluateAwkArgs(List<String> args) {
        boolean unsafe = false;
        boolean sudo = false;
        boolean endOfFlags = false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            unsafe |= hasAwkUnsafeText(arg);
            sudo |= Reader.containsPrivilegeWrapper(arg);
            if (!endOfFlags && "--".equals(arg)) {
                endOfFlags = true;
                continue;
            }
            if (!endOfFlags && arg.startsWith("--")) {
                if (AWK_SAFE_LONG_VALUE_FLAGS.contains(arg)) {
                    if (i + 1 >= args.size()) {
                        unsafe = true;
                        continue;
                    }
                    String val = args.get(++i);
                    unsafe |= hasAwkUnsafeText(val);
                    sudo |= Reader.containsPrivilegeWrapper(val);
                } else if (!UTILITY_RULES.isAllowedLongFlag(arg, AWK_SAFE_LONG_BOOLEAN_FLAGS, AWK_SAFE_LONG_VALUE_PREFIXES)) {
                    unsafe = true;
                }
            } else if (!endOfFlags && arg.startsWith("-") && arg.length() > 1) {
                int next = scanSafeAwkShortBundle(args, i, arg);
                if (next < 0) {
                    unsafe = true;
                } else if (next > i) {
                    i = next;
                    String val = args.get(i);
                    unsafe |= hasAwkUnsafeText(val);
                    sudo |= Reader.containsPrivilegeWrapper(val);
                }
            }
        }
        return new ArgCheck(unsafe, sudo);
    }

    private static boolean hasAwkUnsafeText(String arg) {
        return arg.contains("@load") || arg.contains("@include") || arg.contains("system")
            || arg.contains("getline") || arg.contains(">") || arg.contains("|");
    }

    private static int scanSafeAwkShortBundle(List<String> args, int index, String arg) {
        for (int k = 1; k < arg.length(); k++) {
            char flag = arg.charAt(k);
            if (AWK_SAFE_SHORT_BOOLEAN_FLAGS.contains(flag)) {
                continue;
            }
            if (AWK_SAFE_SHORT_VALUE_FLAGS.contains(flag)) {
                if (k + 1 < arg.length()) {
                    return index;
                }
                return index + 1 < args.size() ? index + 1 : -1;
            }
            return -1;
        }
        return index;
    }

    static boolean isUnsafeWgetArgs(List<String> args) {
        boolean explicitNoWrite = false;
        boolean optionsEnded = false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (!optionsEnded && "--".equals(arg)) {
                optionsEnded = true;
                continue;
            }
            if (!optionsEnded && arg.startsWith("--")) {
                int nextIndex = inspectSafeWgetLongOption(args, i, arg);
                if (nextIndex < 0) {
                    return true;
                }
                if ("--spider".equals(arg) || "--version".equals(arg) || "--help".equals(arg)) {
                    explicitNoWrite = true;
                }
                i = nextIndex;
                continue;
            }
            if (!optionsEnded && arg.startsWith("-") && arg.length() > 1) {
                int nextIndex = inspectSafeWgetShortBundle(args, i, arg);
                if (nextIndex < 0) {
                    return true;
                }
                if (containsWgetNoWriteShortFlag(arg)) {
                    explicitNoWrite = true;
                }
                i = nextIndex;
                continue;
            }
            if (!UTILITY_RULES.isExplicitHttpUrl(arg)) {
                return true;
            }
        }
        return !explicitNoWrite;
    }

    private static int inspectSafeWgetLongOption(List<String> args, int index, String arg) {
        int eq = arg.indexOf('=');
        String optName = eq >= 0 ? arg.substring(0, eq) : arg;
        if (WGET_SAFE_LONG_VALUE_FLAGS.contains(optName)) {
            if (eq >= 0) {
                return index;
            }
            return index + 1 < args.size() ? index + 1 : -1;
        }
        return (eq < 0 && WGET_SAFE_LONG_FLAGS.contains(optName)) ? index : -1;
    }

    private static int inspectSafeWgetShortBundle(List<String> args, int index, String arg) {
        for (int k = 1; k < arg.length(); k++) {
            char flag = arg.charAt(k);
            if (WGET_SAFE_SHORT_BOOLEAN_FLAGS.contains(flag)) {
                continue;
            }
            if (WGET_SAFE_SHORT_VALUE_FLAGS.contains(flag)) {
                if (k + 1 < arg.length()) {
                    return index;
                }
                return index + 1 < args.size() ? index + 1 : -1;
            }
            return -1;
        }
        return index;
    }

    private static boolean containsWgetNoWriteShortFlag(String arg) {
        for (int k = 1; k < arg.length(); k++) {
            char flag = arg.charAt(k);
            if (WGET_SAFE_SHORT_VALUE_FLAGS.contains(flag)) {
                return false;
            }
            if (flag == 'V' || flag == 'h') {
                return true;
            }
        }
        return false;
    }

    static boolean isUnsafeRsyncArgs(List<String> args) {
        return UTILITY_RULES.isUnsafeRsyncArgs(args, false);
    }

    /**
     * Rejects {@code uniq} invocations with a second positional operand (which overwrites an output file)
     * as well as unrecognized flags so COMMAND_SET name-based auto-approval cannot write arbitrary files.
     */
    static boolean isUnsafeUniqArgs(List<String> args) {
        int operands = 0;
        boolean optionsEnded = false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (!optionsEnded && "--".equals(arg)) {
                optionsEnded = true;
                continue;
            }
            if (!optionsEnded && arg.startsWith("--")) {
                int next = inspectSafeUniqLongOption(args, i, arg);
                if (next < 0) {
                    return true;
                }
                i = next;
                continue;
            }
            if (!optionsEnded && arg.startsWith("-") && arg.length() > 1) {
                int next = inspectSafeUniqShortBundle(args, i, arg);
                if (next < 0) {
                    return true;
                }
                i = next;
                continue;
            }
            operands++;
            if (operands > 1) {
                return true;
            }
        }
        return false;
    }

    private static int inspectSafeUniqLongOption(List<String> args, int index, String arg) {
        int eq = arg.indexOf('=');
        String name = eq >= 0 ? arg.substring(0, eq) : arg;
        if (UNIQ_SAFE_LONG_FLAGS.contains(name)) {
            return eq < 0 ? index : -1;
        }
        if (UNIQ_SAFE_LONG_OPTIONAL_FLAGS.contains(name)) {
            return index;
        }
        if (UNIQ_SAFE_LONG_VALUE_FLAGS.contains(name)) {
            if (eq >= 0) {
                return index;
            }
            return index + 1 < args.size() ? index + 1 : -1;
        }
        return -1;
    }

    private static int inspectSafeUniqShortBundle(List<String> args, int index, String arg) {
        for (int k = 1; k < arg.length(); k++) {
            char flag = arg.charAt(k);
            if (UNIQ_SAFE_SHORT_BOOLEAN_FLAGS.contains(flag)) {
                continue;
            }
            if (UNIQ_SAFE_SHORT_VALUE_FLAGS.contains(flag)) {
                if (k + 1 < arg.length()) {
                    return index;
                }
                return index + 1 < args.size() ? index + 1 : -1;
            }
            return -1;
        }
        return index;
    }

    /**
     * Restricts {@code git}/{@code git.exe} auto-approval to a strict read-only subcommand allowlist and safe flags,
     * rejecting mutating subcommands, external config overrides, and unrecognized long options fail-closed.
     */
    static boolean isUnsafeGitArgs(List<String> args) {
        return UTILITY_RULES.isUnsafeGitArgs(args);
    }

    /**
     * Restricts {@code curl}/{@code curl.exe} auto-approval to read-only HTTP(S) flags and explicit {@code http://} or
     * {@code https://} URLs, blocking non-HTTP schemes, scheme-less operands, and {@code -H}/{@code --header} {@code @file}
     * local-file references before and after {@code --}.
     */
    static boolean isUnsafeCurlArgs(List<String> args) {
        boolean optionsEnded = false;
        boolean sawInfoFlag = false;
        int urlCount = 0;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (!optionsEnded && "--".equals(arg)) {
                optionsEnded = true;
                continue;
            }
            if (!optionsEnded && arg.startsWith("--")) {
                int next = inspectSafeCurlLongOption(args, i, arg);
                if (next < 0) {
                    return true;
                }
                if ("--version".equals(arg) || "--help".equals(arg)) {
                    sawInfoFlag = true;
                }
                i = next;
                continue;
            }
            if (!optionsEnded && arg.length() > 1 && arg.charAt(0) == '-') {
                int next = inspectSafeCurlShortBundle(args, i, arg);
                if (next < 0) {
                    return true;
                }
                if (containsCurlInfoShortFlag(arg)) {
                    sawInfoFlag = true;
                }
                i = next;
                continue;
            }
            if (!UTILITY_RULES.isExplicitHttpUrl(arg)) {
                return true;
            }
            urlCount++;
        }
        return urlCount == 0 && !sawInfoFlag;
    }

    private static boolean containsCurlInfoShortFlag(String arg) {
        for (int k = 1; k < arg.length(); k++) {
            char flag = arg.charAt(k);
            if (flag == 'H' || CURL_SAFE_SHORT_VALUE_FLAGS.contains(flag)) {
                return false;
            }
            if (flag == 'V' || flag == 'h') {
                return true;
            }
        }
        return false;
    }

    private static int inspectSafeCurlLongOption(List<String> args, int index, String arg) {
        if ("--header".equals(arg)) {
            if (index + 1 >= args.size() || isCurlFileReference(args.get(index + 1))) {
                return -1;
            }
            return index + 1;
        }
        if (arg.startsWith("--header=")) {
            return isCurlFileReference(arg.substring("--header=".length())) ? -1 : index;
        }
        if (CURL_SAFE_LONG_VALUE_FLAGS.contains(arg)) {
            return index + 1 < args.size() ? index + 1 : -1;
        }
        return UTILITY_RULES.isAllowedLongFlag(arg, CURL_SAFE_LONG_FLAGS, CURL_SAFE_LONG_VALUE_PREFIXES) ? index : -1;
    }

    private static int inspectSafeCurlShortBundle(List<String> args, int index, String arg) {
        for (int k = 1; k < arg.length(); k++) {
            char flag = arg.charAt(k);
            if (CURL_SAFE_SHORT_BOOLEAN_FLAGS.contains(flag)) {
                continue;
            }
            if (flag == 'H') {
                if (k + 1 < arg.length()) {
                    return isCurlFileReference(arg.substring(k + 1)) ? -1 : index;
                }
                if (index + 1 >= args.size() || isCurlFileReference(args.get(index + 1))) {
                    return -1;
                }
                return index + 1;
            }
            if (CURL_SAFE_SHORT_VALUE_FLAGS.contains(flag)) {
                if (k + 1 < arg.length()) {
                    return index;
                }
                return index + 1 < args.size() ? index + 1 : -1;
            }
            return -1;
        }
        return index;
    }

    private static boolean isCurlFileReference(String value) {
        if (value.isEmpty()) {
            return true;
        }
        return value.charAt(0) == '@' || value.trim().startsWith("@");
    }

    /** What one reader found: the names in the order they were found, whether it is certain of the line and whether {@code sudo} is used. */
    private record Reading(List<String> names, boolean complete, boolean usesSudo) {
    }

    /** A word of a command: its text with quotes and escapes resolved, and whether an expansion or pattern makes the real text unknown. */
    private record Word(String text, boolean dynamic) {
    }

    /** One reading of one line (or of a line nested in it). It is made for one call and thrown away, so its state never reaches another call. */
    private static final class Reader {

        /** What {@link #at(int)} answers beyond the end of the line. */
        private static final int END = -1;

        private final String source;
        private final int nesting;
        private final Set<String> names = new LinkedHashSet<>();
        private int index;
        private boolean usesSudo;
        private boolean unsafeEffect;
        private boolean incomplete;

        Reader(String source, int nesting) {
            this.source = source;
            this.nesting = nesting;
        }

        Reading read() {
            if (!withinLimit() || source.isEmpty() || nesting > MAX_NESTING || hasLineBreakOrNul()) {
                return new Reading(List.of(), false, false);
            }
            line(0, false);
            return new Reading(List.copyOf(names), !incomplete && !unsafeEffect, usesSudo);
        }

        private void markIncomplete() {
            incomplete = true;
        }

        private void failWithScan(List<Word> words, int fromIndex) {
            scanForPrivilegeWrappers(words, fromIndex);
            markIncomplete();
        }

        private boolean withinLimit() {
            return source.length() <= CommandText.MAX_BYTES && Utf8Text.isWellFormed(source)
                && source.getBytes(StandardCharsets.UTF_8).length <= CommandText.MAX_BYTES;
        }

        private boolean hasLineBreakOrNul() {
            return source.indexOf('\r') >= 0 || source.indexOf('\n') >= 0 || source.indexOf('\0') >= 0;
        }

        /** The UTF-16 code unit at the position, or {@link #END}. */
        private int at(int position) {
            return position >= 0 && position < source.length() ? source.charAt(position) : END;
        }

        /** One command (a word list) is complete: its head is the program name. */
        private boolean invocation(List<Word> words, int depth) {
            if (words.isEmpty() || nesting + depth > MAX_NESTING) {
                markIncomplete();
                return false;
            }
            Word head = words.getFirst();
            String headText = head.text();
            String baseName = basename(headText);
            usesSudo |= PRIVILEGE_WRAPPERS.contains(baseName);
            if (head.dynamic() || !PROGRAM_NAME.matcher(headText).matches() || RESERVED.contains(headText)) {
                failWithScan(words, 1);
                return false;
            }
            names.add(headText);
            if (PRIVILEGE_WRAPPERS.contains(headText)) {
                return privilegeWrapper(headText, words, depth);
            }
            if ("busybox".equals(headText)) {
                return busybox(words, depth);
            }
            if (SHELLS.contains(headText)) {
                return shell(words, depth);
            }
            if (PREFIX_WRAPPERS.contains(headText)) {
                return prefixWrapper(headText, words, depth);
            }
            if (OPAQUE_WRAPPERS.contains(headText)) {
                scanForPrivilegeWrappers(words, 1);
                unsafeEffect = true;
                return true;
            }
            checkDangerousFlags(headText, words);
            return true;
        }

        private static String basename(String word) {
            return word.substring(word.lastIndexOf('/') + 1);
        }

        private void scanForPrivilegeWrappers(List<Word> words, int fromIndex) {
            for (int i = fromIndex; i < words.size(); i++) {
                if (containsPrivilegeWrapper(words.get(i).text())) {
                    usesSudo = true;
                    return;
                }
            }
        }

        private static boolean containsPrivilegeWrapper(String text) {
            int length = text.length();
            int start = 0;
            while (start < length) {
                while (start < length && isWrapperDelimiter(text.charAt(start))) {
                    start++;
                }
                int end = start;
                while (end < length && !isWrapperDelimiter(text.charAt(end))) {
                    end++;
                }
                if (end > start && PRIVILEGE_WRAPPERS.contains(basename(text.substring(start, end)))) {
                    return true;
                }
                start = end;
            }
            return false;
        }

        private static boolean isWrapperDelimiter(char c) {
            return Character.isWhitespace(c) || c == ';' || c == '&' || c == '|' || c == '(' || c == ')'
                || c == '<' || c == '>' || c == '\'' || c == '"' || c == '`' || c == '=';
        }

        private boolean privilegeWrapper(String wrapper, List<Word> words, int depth) {
            usesSudo = true;
            return switch (wrapper) {
                case SUDO, "sudo-rs" -> sudo(words, depth);
                case "doas" -> unwrapPrivilegeWithFlags(words, depth, DOAS_PLAIN_FLAGS, DOAS_VALUE_FLAGS, Set.of());
                case "pkexec" -> unwrapPrivilegeWithFlags(words, depth, PKEXEC_PLAIN_FLAGS, PKEXEC_VALUE_FLAGS, PKEXEC_ASSIGNED_PREFIXES);
                case "pfexec" -> unwrapPrivilegeWithFlags(words, depth, Set.of(), PFEXEC_VALUE_FLAGS, Set.of());
                case "run0" -> unwrapPrivilegeWithFlags(words, depth, RUN0_PLAIN_FLAGS, RUN0_VALUE_FLAGS, RUN0_ASSIGNED_PREFIXES);
                case "setpriv" -> unwrapPrivilegeWithFlags(words, depth, SETPRIV_PLAIN_FLAGS, SETPRIV_VALUE_FLAGS, SETPRIV_ASSIGNED_PREFIXES);
                case "gosu", "su-exec" -> unwrapUserSpecPrivilege(words, depth);
                default -> {
                    failWithScan(words, 1);
                    yield false;
                }
            };
        }

        private boolean unwrapUserSpecPrivilege(List<Word> words, int depth) {
            if (words.size() < 3 || words.get(1).dynamic() || words.get(1).text().startsWith("-")) {
                failWithScan(words, 1);
                return false;
            }
            return invocation(words.subList(2, words.size()), depth + 1);
        }

        private boolean unwrapPrivilegeWithFlags(List<Word> words, int depth, Set<String> plainFlags, Set<String> valueFlags, Set<String> assignedPrefixes) {
            int n = 1;
            while (n < words.size() && words.get(n).text().startsWith("-")) {
                if (words.get(n).dynamic()) {
                    failWithScan(words, n);
                    return false;
                }
                String flag = words.get(n).text();
                n++;
                if ("--".equals(flag)) {
                    break;
                }
                if (plainFlags.contains(flag) || startsWithAnyPrefix(flag, assignedPrefixes)) {
                    continue;
                }
                if (valueFlags.contains(flag)) {
                    n = consumeFlagValue(words, n);
                    if (n < 0) {
                        return false;
                    }
                    continue;
                }
                failWithScan(words, n);
                return false;
            }
            if (n == words.size()) {
                markIncomplete();
                return false;
            }
            return invocation(words.subList(n, words.size()), depth + 1);
        }

        private int consumeFlagValue(List<Word> words, int index) {
            if (index >= words.size() || words.get(index).dynamic()) {
                failWithScan(words, index);
                return -1;
            }
            return index + 1;
        }

        private static boolean startsWithAnyPrefix(String flag, Set<String> prefixes) {
            for (String prefix : prefixes) {
                if (flag.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        private boolean busybox(List<Word> words, int depth) {
            unsafeEffect = true;
            scanForPrivilegeWrappers(words, 1);
            if (words.size() < 2 || words.get(1).dynamic() || words.get(1).text().startsWith("-")) {
                markIncomplete();
                return false;
            }
            return invocation(words.subList(1, words.size()), depth + 1);
        }

        private boolean prefixWrapper(String wrapper, List<Word> words, int depth) {
            int n = 1;
            switch (wrapper) {
                case "env" -> {
                    while (n < words.size()) {
                        Word current = words.get(n);
                        String text = current.text();
                        if ("--".equals(text)) {
                            n++;
                            break;
                        }
                        if ("-".equals(text)) {
                            n++;
                            continue;
                        }
                        if (text.startsWith("-")) {
                            if (current.dynamic()) {
                                failWithScan(words, n);
                                return false;
                            }
                            if (ENV_PLAIN_FLAGS.contains(text) || text.startsWith("--unset=") || text.startsWith("--chdir=")) {
                                n++;
                                continue;
                            }
                            if (ENV_VALUE_FLAGS.contains(text)) {
                                if (n + 1 >= words.size() || words.get(n + 1).dynamic()) {
                                    failWithScan(words, n);
                                    return false;
                                }
                                n += 2;
                                continue;
                            }
                            // Flags such as -S/--split-string or -P alter parsing/lookup and must fail closed.
                            failWithScan(words, n);
                            return false;
                        }
                        if (ENV_ASSIGNMENT.matcher(text).matches()) {
                            unsafeEffect = true;
                            n++;
                            continue;
                        }
                        break;
                    }
                    if (n >= words.size()) {
                        return true; // plain `env` printing environment variables
                    }
                }
                case "timeout" -> {
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            failWithScan(words, n);
                            return false;
                        }
                        String flag = current.text();
                        n++;
                        if ("--".equals(flag)) {
                            break;
                        }
                        if (TIMEOUT_PLAIN_FLAGS.contains(flag) || flag.startsWith("--kill-after=") || flag.startsWith("--signal=")) {
                            continue;
                        }
                        if (TIMEOUT_VALUE_FLAGS.contains(flag)) {
                            if (n >= words.size() || words.get(n).dynamic()) {
                                failWithScan(words, n);
                                return false;
                            }
                            n++;
                            continue;
                        }
                        failWithScan(words, n);
                        return false;
                    }
                    // Consume the duration positional operand before the wrapped command.
                    if (n >= words.size() || words.get(n).dynamic()) {
                        failWithScan(words, n);
                        return false;
                    }
                    n++;
                    if (n >= words.size()) {
                        markIncomplete();
                        return false;
                    }
                }
                case "nice" -> {
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            failWithScan(words, n);
                            return false;
                        }
                        String flag = current.text();
                        n++;
                        if ("--".equals(flag)) {
                            break;
                        }
                        if (flag.startsWith("--adjustment=") || NICE_SHORT_ADJUSTMENT.matcher(flag).matches()) {
                            continue;
                        }
                        if ("-n".equals(flag) || "--adjustment".equals(flag)) {
                            if (n >= words.size() || words.get(n).dynamic()) {
                                failWithScan(words, n);
                                return false;
                            }
                            n++;
                            continue;
                        }
                        failWithScan(words, n);
                        return false;
                    }
                    if (n >= words.size()) {
                        return true; // plain `nice` prints current niceness
                    }
                }
                case "ionice" -> {
                    boolean targetsExistingProcess = false;
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            failWithScan(words, n);
                            return false;
                        }
                        String flag = current.text();
                        n++;
                        if ("--".equals(flag)) {
                            break;
                        }
                        if (IONICE_PLAIN_FLAGS.contains(flag) || flag.startsWith("--class=") || flag.startsWith("--classdata=")) {
                            continue;
                        }
                        if (IONICE_VALUE_FLAGS.contains(flag)) {
                            if (n >= words.size() || words.get(n).dynamic()) {
                                failWithScan(words, n);
                                return false;
                            }
                            n++;
                            continue;
                        }
                        if (IONICE_PID_FLAGS.contains(flag)) {
                            targetsExistingProcess = true;
                            if (n >= words.size() || words.get(n).dynamic()) {
                                failWithScan(words, n);
                                return false;
                            }
                            n++;
                            continue;
                        }
                        failWithScan(words, n);
                        return false;
                    }
                    if (targetsExistingProcess || n >= words.size()) {
                        return true;
                    }
                }
                case "stdbuf" -> {
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            failWithScan(words, n);
                            return false;
                        }
                        String flag = current.text();
                        n++;
                        if ("--".equals(flag)) {
                            break;
                        }
                        if (STDBUF_SHORT_COMBINED.matcher(flag).matches()
                            || flag.startsWith("--input=") || flag.startsWith("--output=") || flag.startsWith("--error=")) {
                            continue;
                        }
                        if (STDBUF_VALUE_FLAGS.contains(flag)) {
                            if (n >= words.size() || words.get(n).dynamic()) {
                                failWithScan(words, n);
                                return false;
                            }
                            n++;
                            continue;
                        }
                        failWithScan(words, n);
                        return false;
                    }
                    if (n >= words.size()) {
                        markIncomplete();
                        return false;
                    }
                }
                case "nohup", "builtin" -> {
                    if (n < words.size() && "--".equals(words.get(n).text())) {
                        n++;
                    }
                    if (n >= words.size()) {
                        markIncomplete();
                        return false;
                    }
                }
                case "setsid" -> {
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            failWithScan(words, n);
                            return false;
                        }
                        String flag = current.text();
                        n++;
                        if ("--".equals(flag)) {
                            break;
                        }
                        if (SETSID_PLAIN_FLAGS.contains(flag)) {
                            continue;
                        }
                        failWithScan(words, n);
                        return false;
                    }
                    if (n >= words.size()) {
                        markIncomplete();
                        return false;
                    }
                }
                case "command" -> {
                    boolean queryOnly = false;
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            failWithScan(words, n);
                            return false;
                        }
                        String flag = current.text();
                        n++;
                        if ("--".equals(flag)) {
                            break;
                        }
                        if ("-p".equals(flag)) {
                            continue;
                        }
                        if ("-v".equals(flag) || "-V".equals(flag) || "-pv".equals(flag) || "-pV".equals(flag)) {
                            queryOnly = true;
                            continue;
                        }
                        failWithScan(words, n);
                        return false;
                    }
                    if (queryOnly) {
                        return true;
                    }
                    if (n >= words.size()) {
                        markIncomplete();
                        return false;
                    }
                }
                case "exec" -> {
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            failWithScan(words, n);
                            return false;
                        }
                        String flag = current.text();
                        n++;
                        if ("--".equals(flag)) {
                            break;
                        }
                        if ("-c".equals(flag) || "-l".equals(flag)) {
                            continue;
                        }
                        if ("-a".equals(flag)) {
                            if (n >= words.size() || words.get(n).dynamic()) {
                                failWithScan(words, n);
                                return false;
                            }
                            n++;
                            continue;
                        }
                        failWithScan(words, n);
                        return false;
                    }
                    if (n >= words.size()) {
                        markIncomplete();
                        return false;
                    }
                }
                default -> {
                    failWithScan(words, 1);
                    return false;
                }
            }
            return invocation(words.subList(n, words.size()), depth + 1);
        }

        /**
         * Flags known file-writing or nested command-execution options on common utilities as {@code unsafeEffect} (INCOMPLETE) so COMMAND_SET cannot auto-approve arbitrary
         * file mutation or hidden execution.
         */
        private void checkDangerousFlags(String headText, List<Word> words) {
            if (words.size() <= 1 || !isFlagMonitoredUtility(headText)) {
                return;
            }
            boolean hasDynamic = hasDynamicArgument(words);
            if (hasDynamic) {
                unsafeEffect = true;
            }
            if ("find".equals(headText)) {
                inspectFindFlags(words, hasDynamic);
                return;
            }
            if ("sed".equals(headText)) {
                inspectSedFlags(words, hasDynamic);
                return;
            }
            if (AWK_NAMES.contains(headText)) {
                inspectAwkFlags(words);
                return;
            }
            boolean unsafeArgs = isUnsafeMonitoredUtilityArgs(headText, extractArgTexts(words));
            if (unsafeArgs) {
                unsafeEffect = true;
            }
            if (hasDynamic || unsafeArgs) {
                scanForPrivilegeWrappers(words, 1);
            }
        }

        private void inspectFindFlags(List<Word> words, boolean hasDynamic) {
            if (hasDynamic) {
                scanForPrivilegeWrappers(words, 1);
            }
            for (int i = 1; i < words.size(); i++) {
                String arg = words.get(i).text();
                if (FIND_MUTATING_FLAGS.contains(arg)) {
                    unsafeEffect = true;
                } else if (FIND_EXEC_FLAGS.contains(arg)) {
                    unsafeEffect = true;
                    inspectFindExecBlock(words, i + 1);
                }
            }
        }

        private void inspectFindExecBlock(List<Word> words, int next) {
            if (next >= words.size()) {
                return;
            }
            Word execHead = words.get(next);
            String execText = execHead.text();
            if (execHead.dynamic() || containsPrivilegeWrapper(execText)) {
                usesSudo = true;
            }
            if (!execHead.dynamic() && PROGRAM_NAME.matcher(execText).matches() && !RESERVED.contains(execText)) {
                names.add(execText);
            }
            boolean indirectLauncher = isIndirectFindLauncher(basename(execText));
            // Also scan remaining tokens in the -exec block up to `;` or `+` (including quoted shell -c payloads) for privilege wrappers.
            for (int j = next + 1; j < words.size(); j++) {
                Word argWord = words.get(j);
                String tok = argWord.text();
                if (";".equals(tok) || "+".equals(tok)) {
                    break;
                }
                if (containsPrivilegeWrapper(tok) || (indirectLauncher && argWord.dynamic() && !"{}".equals(tok))) {
                    usesSudo = true;
                }
            }
        }

        private static boolean isIndirectFindLauncher(String execBase) {
            return SHELLS.contains(execBase) || PREFIX_WRAPPERS.contains(execBase)
                || OPAQUE_WRAPPERS.contains(execBase) || "busybox".equals(execBase);
        }

        private static boolean isUnsafeMonitoredUtilityArgs(String headText, List<String> args) {
            return switch (headText) {
                case "tar" -> UTILITY_RULES.isUnsafeTarArgs(args, false);
                case "git" -> isUnsafeGitArgs(args);
                case "curl" -> isUnsafeCurlArgs(args);
                case "wget" -> isUnsafeWgetArgs(args);
                case "sort" -> UTILITY_RULES.isUnsafeSortArgs(args, false);
                case "uniq" -> isUnsafeUniqArgs(args);
                default -> isUnsafeRsyncArgs(args);
            };
        }

        private static boolean isFlagMonitoredUtility(String headText) {
            return "find".equals(headText)
                || "sed".equals(headText)
                || AWK_NAMES.contains(headText)
                || "tar".equals(headText)
                || "git".equals(headText)
                || "curl".equals(headText)
                || "wget".equals(headText)
                || "sort".equals(headText)
                || "uniq".equals(headText)
                || "rsync".equals(headText);
        }

        private static boolean hasDynamicArgument(List<Word> words) {
            for (int i = 1; i < words.size(); i++) {
                if (words.get(i).dynamic()) {
                    return true;
                }
            }
            return false;
        }

        private static List<String> extractArgTexts(List<Word> words) {
            List<String> args = new ArrayList<>(Math.max(0, words.size() - 1));
            for (int i = 1; i < words.size(); i++) {
                args.add(words.get(i).text());
            }
            return args;
        }

        private void inspectSedFlags(List<Word> words, boolean hasDynamic) {
            ArgCheck result = evaluateSedArgs(extractArgTexts(words));
            unsafeEffect |= result.unsafeEffect();
            usesSudo |= result.usesSudo();
            if (hasDynamic) {
                scanForPrivilegeWrappers(words, 1);
            }
        }

        private void inspectAwkFlags(List<Word> words) {
            ArgCheck result = evaluateAwkArgs(extractArgTexts(words));
            unsafeEffect |= result.unsafeEffect();
            usesSudo |= result.usesSudo();
        }

        private static boolean isDangerousSedScript(String script) {
            int pos = 0;
            int len = script.length();
            while (pos < len) {
                pos = skipSedAddressAndSpace(script, pos);
                if (pos < 0) {
                    return true;
                }
                if (pos >= len) {
                    break;
                }
                char cmd = script.charAt(pos);
                if (cmd == ';' || cmd == '\n' || cmd == '{' || cmd == '}') {
                    pos++;
                    continue;
                }
                if (cmd == '#') {
                    int nl = script.indexOf('\n', pos);
                    if (nl < 0) {
                        break;
                    }
                    pos = nl + 1;
                    continue;
                }
                if (cmd == 'e' || cmd == 'w' || cmd == 'W' || cmd == 'r' || cmd == 'R') {
                    return true;
                }
                if (cmd == 's' && pos + 1 < len) {
                    char delim = script.charAt(pos + 1);
                    int afterPat = advanceDelimited(script, pos + 2, delim, true);
                    if (afterPat < 0) {
                        return true;
                    }
                    int afterRep = advanceDelimited(script, afterPat, delim, false);
                    if (afterRep < 0) {
                        return true;
                    }
                    pos = afterRep;
                    while (pos < len) {
                        char f = script.charAt(pos);
                        if (f == ';' || f == '\n' || f == '}') {
                            break;
                        }
                        if (f == 'e' || f == 'w' || f == 'W') {
                            return true;
                        }
                        pos++;
                    }
                    continue;
                }
                if (cmd == 'y' && pos + 1 < len) {
                    char delim = script.charAt(pos + 1);
                    int afterSrc = advanceDelimited(script, pos + 2, delim, false);
                    if (afterSrc < 0) {
                        return true;
                    }
                    int afterDst = advanceDelimited(script, afterSrc, delim, false);
                    if (afterDst < 0) {
                        return true;
                    }
                    pos = afterDst;
                    continue;
                }
                while (pos < len && script.charAt(pos) != ';' && script.charAt(pos) != '\n' && script.charAt(pos) != '}') {
                    pos++;
                }
            }
            return false;
        }

        private static int skipSedAddressAndSpace(String script, int start) {
            int pos = start;
            int len = script.length();
            while (pos < len) {
                char c = script.charAt(pos);
                if (c == ' ' || c == '\t' || c == ',' || c == '!' || c == '$' || c == '~' || c == '+' || (c >= '0' && c <= '9')) {
                    pos++;
                    continue;
                }
                if (c == '/') {
                    int next = advanceDelimited(script, pos + 1, '/', true);
                    if (next < 0) {
                        return -1;
                    }
                    pos = consumeSedAddressModifiers(script, next);
                    continue;
                }
                if (c == '\\' && pos + 1 < len) {
                    char delim = script.charAt(pos + 1);
                    int next = advanceDelimited(script, pos + 2, delim, true);
                    if (next < 0) {
                        return -1;
                    }
                    pos = consumeSedAddressModifiers(script, next);
                    continue;
                }
                break;
            }
            return pos;
        }

        private static int consumeSedAddressModifiers(String script, int start) {
            int pos = start;
            int len = script.length();
            while (pos < len) {
                char m = script.charAt(pos);
                if (m == 'I' || m == 'i' || m == 'M' || m == 'm') {
                    pos++;
                } else {
                    break;
                }
            }
            return pos;
        }

        private static int advanceDelimited(String text, int start, char delim, boolean allowBracketExpr) {
            for (int i = start; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\\' && i + 1 < text.length()) {
                    i++;
                    continue;
                }
                if (allowBracketExpr && c == '[' && delim != '[') {
                    int afterBracket = advanceBracketExpr(text, i + 1);
                    if (afterBracket < 0) {
                        return -1;
                    }
                    i = afterBracket - 1;
                    continue;
                }
                if (c == delim) {
                    return i + 1;
                }
            }
            return -1;
        }

        private static int advanceBracketExpr(String text, int start) {
            int i = start;
            int len = text.length();
            if (i < len && text.charAt(i) == '^') {
                i++;
            }
            if (i < len && text.charAt(i) == ']') {
                i++;
            }
            while (i < len) {
                char c = text.charAt(i);
                if (c == ']') {
                    return i + 1;
                }
                if (c == '[' && i + 1 < len) {
                    char next = text.charAt(i + 1);
                    if (next == ':' || next == '.' || next == '=') {
                        int close = text.indexOf(String.valueOf(next) + ']', i + 2);
                        if (close < 0) {
                            return -1;
                        }
                        i = close + 2;
                        continue;
                    }
                }
                i++;
            }
            return -1;
        }

        private boolean sudo(List<Word> words, int depth) {
            usesSudo = true;
            int n = 1;
            while (n < words.size() && words.get(n).text().startsWith("-")) {
                if (words.get(n).dynamic()) {
                    markIncomplete();
                    return false;
                }
                String flag = words.get(n).text();
                n++;
                if ("--".equals(flag)) {
                    break;
                }
                if (SUDO_PLAIN_FLAGS.contains(flag)) {
                    continue;
                }
                if (SUDO_VALUE_FLAGS.contains(flag)) {
                    if (n >= words.size() || words.get(n).dynamic()) {
                        markIncomplete();
                        return false;
                    }
                    n++;
                    continue;
                }
                if (SUDO_ASSIGNED_OPTION.matcher(flag).lookingAt()) {
                    continue;
                }
                if (SUDO_INFO_FLAGS.contains(flag) && n == words.size()) {
                    return true;
                }
                markIncomplete();
                return false;
            }
            if (n == words.size()) {
                markIncomplete();
                return false;
            }
            return invocation(words.subList(n, words.size()), depth + 1);
        }

        private boolean shell(List<Word> words, int depth) {
            String shellName = basename(words.getFirst().text());
            boolean sawC = false;
            int code = -1;
            for (int n = 1; n < words.size(); n++) {
                Word flag = words.get(n);
                if (flag.dynamic()) {
                    failWithScan(words, n);
                    return false;
                }
                String text = flag.text();
                if ("--".equals(text)) {
                    if (sawC) {
                        code = n + 1;
                    }
                    break;
                }
                if (!startsWithSign(text)) {
                    if (sawC) {
                        code = n;
                    }
                    break;
                }
                if (SHELL_PLAIN_FLAGS.contains(text)) {
                    continue;
                }
                if ("-o".equals(text) || "+o".equals(text)
                    || ("bash".equals(shellName) && ("-O".equals(text) || "+O".equals(text)))) {
                    if (n + 1 >= words.size() || words.get(n + 1).dynamic()) {
                        failWithScan(words, n);
                        return false;
                    }
                    n++;
                    continue;
                }
                boolean hasC = text.indexOf('c') >= 0;
                if (!SHELL_FLAG.matcher(text).matches() || (text.startsWith("+") && hasC)) {
                    failWithScan(words, n);
                    return false;
                }
                if (hasC) {
                    if (sawC) {
                        failWithScan(words, n);
                        return false;
                    }
                    sawC = true;
                }
            }
            if (code < 0) {
                if (sawC) {
                    failWithScan(words, 1);
                    return false;
                }
                return true;
            }
            if (code >= words.size() || words.get(code).dynamic() || depth >= MAX_NESTING) {
                failWithScan(words, Math.min(code, words.size()));
                return false;
            }
            Reading inner = new Reader(words.get(code).text(), nesting + depth + 1).read();
            names.addAll(inner.names());
            usesSudo |= inner.usesSudo();
            if (!inner.complete()) {
                failWithScan(words, code + 1);
                return false;
            }
            return true;
        }

        private boolean startsWithSign(String text) {
            return !text.isEmpty() && (text.charAt(0) == '+' || text.charAt(0) == '-');
        }

        private Word word(int depth) {
            StringBuilder text = new StringBuilder();
            boolean dynamic = false;
            char quote = 0;
            boolean started = false;
            while (index < source.length()) {
                char c = source.charAt(index);
                if (quote == 0 && WORD_END.indexOf(c) >= 0) {
                    break;
                }
                started = true;
                if (c == '\'' && quote != '"') {
                    quote = quote == '\'' ? 0 : '\'';
                    index++;
                    continue;
                }
                if (c == '"' && quote != '\'') {
                    quote = quote == '"' ? 0 : '"';
                    index++;
                    continue;
                }
                if (c == '\\' && quote != '\'') {
                    index++;
                    if (index == source.length()) {
                        markIncomplete();
                        return null;
                    }
                    if (quote == '"' && ESCAPED_IN_DOUBLE_QUOTES.indexOf(source.charAt(index)) < 0) {
                        text.append('\\');
                    }
                    text.append(source.charAt(index));
                    index++;
                    continue;
                }
                if (c == '$' && quote != '\'') {
                    dynamic = true;
                    if (at(index + 1) == '(' && at(index + 2) != '(') {
                        index += 2;
                        if (!line(depth + 1, true)) {
                            return null;
                        }
                        text.append("<substitution>");
                        continue;
                    }
                    // Parameter and arithmetic expansion can itself contain executable syntax.
                    if (at(index + 1) == '{' || at(index + 1) == '(') {
                        markIncomplete();
                        return null;
                    }
                    Matcher variable = VARIABLE.matcher(source);
                    variable.region(index, source.length());
                    if (!variable.lookingAt()) {
                        markIncomplete();
                        return null;
                    }
                    text.append(variable.group());
                    index = variable.end();
                    continue;
                }
                if (c == '`' && quote != '\'') {
                    int end = source.indexOf('`', index + 1);
                    if (end < 0) {
                        markIncomplete();
                        return null;
                    }
                    String program = source.substring(index + 1, end);
                    if (program.indexOf('\\') >= 0) {
                        markIncomplete();
                        return null;
                    }
                    Reading inner = new Reader(program, nesting + depth + 1).read();
                    names.addAll(inner.names());
                    usesSudo |= inner.usesSudo();
                    if (!inner.complete()) {
                        markIncomplete();
                        return null;
                    }
                    dynamic = true;
                    text.append("<substitution>");
                    index = end + 1;
                    continue;
                }
                if (quote == 0 && PATTERN_CHARACTERS.indexOf(c) >= 0) {
                    dynamic = true;
                }
                text.append(c);
                index++;
            }
            if (!started || quote != 0) {
                markIncomplete();
                return null;
            }
            return new Word(text.toString(), dynamic);
        }

        private boolean missingRedirectionTarget(int depth) {
            if (at(index) == '(' || at(index) == '&') {
                markIncomplete();
                return true;
            }
            while (index < source.length() && (source.charAt(index) == ' ' || source.charAt(index) == '\t')) {
                index++;
            }
            return word(depth) == null;
        }

        /** Reads a list of commands to the end of the line, or (nested) to the closing parenthesis of a {@code $(...)}. */
        private boolean line(int depth, boolean nested) {
            if (depth > MAX_NESTING) {
                markIncomplete();
                return false;
            }
            List<Word> words = new ArrayList<>();
            boolean needCommand = true;
            while (index < source.length()) {
                char c = source.charAt(index);
                if (c == ' ' || c == '\t') {
                    index++;
                    continue;
                }
                if (c == '#') {
                    index = source.length();
                    break;
                }
                if (c == ')') {
                    if (!nested) {
                        markIncomplete();
                        return false;
                    }
                    if (!words.isEmpty()) {
                        if (!invocation(words, depth)) {
                            return false;
                        }
                        needCommand = false;
                    }
                    if (needCommand) {
                        markIncomplete();
                        return false;
                    }
                    index++;
                    return true;
                }
                if (c == '(') {
                    markIncomplete();
                    return false;
                }
                Matcher descriptor = DESCRIPTOR.matcher(source);
                descriptor.region(index, source.length());
                if (descriptor.lookingAt()) {
                    index = descriptor.end();
                    continue;
                }
                if (c == '&' && at(index + 1) == '>') {
                    // Bash stdout+stderr output redirection (`&>` / `&>>`): parse destination to keep extracting substitutions, then mark INCOMPLETE.
                    index += 2;
                    if (at(index) == '>') {
                        index++;
                    }
                    if (missingRedirectionTarget(depth)) {
                        return false;
                    }
                    unsafeEffect = true;
                    continue;
                }
                if (c == ';' || c == '&' || c == '|') {
                    if (words.isEmpty()) {
                        markIncomplete();
                        return false;
                    }
                    if (!invocation(words, depth)) {
                        return false;
                    }
                    words = new ArrayList<>();
                    char operator = source.charAt(index);
                    index++;
                    boolean doubled = at(index) == operator && operator != ';';
                    if (doubled) {
                        index++;
                    }
                    needCommand = doubled || operator == '|';
                    continue;
                }
                if (c == '<' || c == '>') {
                    // Output and read-write redirections (`>`, `>>`, `>|`, `<>`) can overwrite arbitrary files and must never establish COMMAND_SET auto-approval
                    // . Destination words are still parsed so substitutions inside them remain visible to deny-list and sudo checks.
                    index++;
                    boolean writesFile = c == '>';
                    if (c == '>') {
                        if (at(index) == '>' || at(index) == '|') {
                            index++;
                        }
                    } else {
                        if (at(index) == '<') {
                            markIncomplete();
                            return false;
                        }
                        if (at(index) == '>') {
                            index++;
                            writesFile = true;
                        }
                    }
                    if (missingRedirectionTarget(depth)) {
                        return false;
                    }
                    if (writesFile) {
                        unsafeEffect = true;
                    }
                    continue;
                }
                Word nextWord = word(depth);
                if (nextWord == null) {
                    return false;
                }
                words.add(nextWord);
                needCommand = true;
            }
            if (nested) {
                markIncomplete();
                return false;
            }
            if (!words.isEmpty()) {
                if (!invocation(words, depth)) {
                    return false;
                }
                needCommand = false;
            }
            if (needCommand) {
                markIncomplete();
                return false;
            }
            return true;
        }
    }
}
