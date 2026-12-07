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
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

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
@Component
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
    private static final Set<String> TAR_UNSAFE_FLAGS = Set.of(
        "--to-command", "--checkpoint-action", "--use-compress-program", "--rsh-command",
        "--new-volume-script", "--info-script", "--files-from",
        "--extract", "--get", "--create", "--append", "--update", "--catenate", "--concatenate", "--delete",
        "-I", "-F", "-T", "-x", "-c", "-r", "-u", "-A", "-W"
    );
    private static final Set<String> GIT_UNSAFE_FLAGS = Set.of("-c", "-C", "-u", "--config", "--config-env", "--exec-path", "--upload-pack", "--receive-pack", "--output", "-o", "--ext-diff");
    private static final Set<String> GIT_SAFE_GLOBAL_INFO_FLAGS = Set.of("--version", "-v", "--help", "-h");
    private static final Set<String> GIT_SAFE_GLOBAL_FLAGS = Set.of("--no-pager", "--paginate", "--version", "-v", "--help", "-h");
    private static final Set<String> GIT_READ_ONLY_SUBCOMMANDS = Set.of(
        "status", "log", "diff", "show", "rev-parse", "describe", "ls-files", "ls-tree",
        "cat-file", "blame", "shortlog", "rev-list", "merge-base", "for-each-ref", "name-rev",
        "version", "help"
    );
    private static final Set<String> GIT_HELP_SAFE_FLAGS = Set.of("--all", "-a", "--guides", "-g");
    private static final Set<String> SORT_UNSAFE_FLAGS = Set.of("-o", "--output", "--compress-program");
    private static final Set<String> SED_SAFE_LONG_FLAGS = Set.of(
        "--quiet", "--silent", "--regexp-extended", "--posix", "--separate", "--unbuffered", "--null-data", "--zero-terminated", "--debug", "--version", "--help"
    );
    private static final Set<String> AWK_SAFE_LONG_FLAGS = Set.of(
        "--field-separator", "--assign", "--posix", "--traditional", "--non-decimal-data", "--bignum", "--version", "--help"
    );
    private static final Set<String> AWK_SAFE_LONG_VALUE_PREFIXES = Set.of("--field-separator=", "--assign=");
    private static final Set<String> TAR_SAFE_LONG_FLAGS = Set.of(
        "--list", "--verbose", "--gzip", "--bzip2", "--xz", "--zstd", "--file", "--directory", "--numeric-owner", "--utc", "--full-time", "--version", "--help"
    );
    private static final Set<String> TAR_SAFE_LONG_VALUE_PREFIXES = Set.of("--file=", "--directory=");
    private static final Set<String> SORT_SAFE_LONG_FLAGS = Set.of(
        "--reverse", "--numeric-sort", "--general-numeric-sort", "--human-numeric-sort", "--month-sort", "--version-sort", "--unique",
        "--ignore-case", "--ignore-leading-blanks", "--dictionary-order", "--stable", "--check", "--merge", "--key", "--field-separator",
        "--zero-terminated", "--version", "--help"
    );
    private static final Set<String> SORT_SAFE_LONG_VALUE_PREFIXES = Set.of("--key=", "--field-separator=", "--check=");
    private static final Set<String> GIT_SAFE_LONG_FLAGS = Set.of(
        "--version", "--help", "--no-pager", "--paginate", "--oneline", "--stat", "--short", "--porcelain", "--branch", "--all", "--graph",
        "--decorate", "--name-only", "--name-status", "--cached", "--staged", "--format", "--pretty", "--max-count", "--since", "--until",
        "--author", "--grep", "--abbrev-commit", "--no-merges", "--show-toplevel", "--is-inside-work-tree", "--shortstat", "--numstat",
        "--summary", "--word-diff", "--color", "--no-color", "--patch", "--unified", "--abbrev-ref", "--tags", "--count"
    );
    private static final Set<String> GIT_SAFE_LONG_VALUE_PREFIXES = Set.of(
        "--format=", "--pretty=", "--max-count=", "--since=", "--until=", "--author=", "--grep=", "--word-diff=", "--color=", "--unified=", "--decorate="
    );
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
    private static final Set<String> RSYNC_SAFE_LONG_FLAGS = Set.of("--dry-run", "--list-only", "--verbose", "--stats", "--human-readable", "--version", "--help");
    private static final Set<Character> RSYNC_PURE_BOOLEAN_SHORT_FLAGS = Set.of(
        'a', 'c', 'd', 'g', 'h', 'i', 'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'x', 'y', 'z',
        'A', 'C', 'D', 'E', 'H', 'I', 'J', 'K', 'L', 'N', 'O', 'P', 'R', 'S', 'U', 'W', 'X',
        '0', '4', '6', '8'
    );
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
    private static final Pattern SED_IN_PLACE_SHORT = Pattern.compile("-[A-Za-hj-zA-Z]*i[A-Za-z]*");
    /** The option letters of a shell, with at most one {@code c} (2.x command-line.mjs). */
    private static final Pattern SHELL_FLAG = Pattern.compile("[+-][abefhkmnprtuvxBCEHPTilrs]*(?:c[abefhkmnprtuvxBCEHPTilrs]*)?");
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
        if (arg.indexOf('e') >= 0) {
            state.hasExplicitExpression = true;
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
                return (k + 1 == arg.length() && index + 1 < args.size()) ? index + 1 : index;
            }
        }
        return index;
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
        for (String arg : args) {
            if (!endOfFlags && "--".equals(arg)) {
                endOfFlags = true;
                continue;
            }
            if (!endOfFlags && arg.startsWith("--")) {
                if (!Reader.isAllowedLongFlag(arg, AWK_SAFE_LONG_FLAGS, AWK_SAFE_LONG_VALUE_PREFIXES)) {
                    unsafe = true;
                }
            } else if (!endOfFlags && arg.startsWith("-") && arg.length() > 1 && hasUnsafeAwkShortFlag(arg)) {
                unsafe = true;
            }
            if (arg.contains("@load") || arg.contains("@include") || arg.contains("system")
                || arg.contains("getline") || arg.contains(">") || arg.contains("|")) {
                unsafe = true;
            }
            if (Reader.containsPrivilegeWrapper(arg)) {
                sudo = true;
            }
        }
        return new ArgCheck(unsafe, sudo);
    }

    private static boolean hasUnsafeAwkShortFlag(String arg) {
        for (int k = 1; k < arg.length(); k++) {
            char flag = arg.charAt(k);
            if (flag == 'v' || flag == 'F') {
                return false;
            }
            if (flag == 'f' || flag == 'i' || flag == 'E' || flag == 'l' || flag == 'o' || flag == 'p'
                || flag == 'W' || flag == 'd' || flag == 'D') {
                return true;
            }
        }
        return false;
    }

    static boolean isExplicitHttpUrl(String value) {
        if (value.isEmpty()) {
            return false;
        }
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        int hostStart;
        if (lower.startsWith("http://")) {
            hostStart = "http://".length();
        } else if (lower.startsWith("https://")) {
            hostStart = "https://".length();
        } else {
            return false;
        }
        if (hostStart >= value.length()) {
            return false;
        }
        char firstHostChar = value.charAt(hostStart);
        return firstHostChar != '/' && firstHostChar != '?' && firstHostChar != '#' && !Character.isWhitespace(firstHostChar);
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
            if (!isExplicitHttpUrl(arg)) {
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
        boolean explicitReadOnly = false;
        for (String arg : args) {
            if ("--".equals(arg)) {
                break;
            }
            if (arg.startsWith("--")) {
                if (!RSYNC_SAFE_LONG_FLAGS.contains(arg)) {
                    return true;
                }
                if ("--dry-run".equals(arg) || "--list-only".equals(arg)
                    || "--version".equals(arg) || "--help".equals(arg)) {
                    explicitReadOnly = true;
                }
                continue;
            }
            if (arg.startsWith("-") && arg.length() > 1) {
                Boolean containsDryRun = inspectSafeRsyncShortBundle(arg);
                if (containsDryRun == null) {
                    return true;
                }
                if (containsDryRun) {
                    explicitReadOnly = true;
                }
            }
        }
        return !explicitReadOnly;
    }

    private static Boolean inspectSafeRsyncShortBundle(String arg) {
        boolean sawDryRun = false;
        for (int k = 1; k < arg.length(); k++) {
            char flag = arg.charAt(k);
            if (!RSYNC_PURE_BOOLEAN_SHORT_FLAGS.contains(flag)) {
                return null;
            }
            if (flag == 'n') {
                sawDryRun = true;
            }
        }
        return sawDryRun;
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
        boolean sawInfoFlag = false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.startsWith("-")) {
                if (!GIT_SAFE_GLOBAL_FLAGS.contains(arg)) {
                    return true;
                }
                if (GIT_SAFE_GLOBAL_INFO_FLAGS.contains(arg)) {
                    sawInfoFlag = true;
                }
                continue;
            }
            if (sawInfoFlag || !GIT_READ_ONLY_SUBCOMMANDS.contains(arg)) {
                return true;
            }
            return hasUnsafeGitSubcommandArgs(arg, args, i + 1);
        }
        return !sawInfoFlag;
    }

    private static boolean hasUnsafeGitSubcommandArgs(String subcommand, List<String> args, int start) {
        if ("help".equals(subcommand)) {
            for (int i = start; i < args.size(); i++) {
                if (!GIT_HELP_SAFE_FLAGS.contains(args.get(i))) {
                    return true;
                }
            }
            return false;
        }
        for (int i = start; i < args.size(); i++) {
            String arg = args.get(i);
            if ("--".equals(arg)) {
                return false;
            }
            if (matchesFlagToken(arg, GIT_UNSAFE_FLAGS)
                || !isAllowedLongFlagToken(arg, GIT_SAFE_LONG_FLAGS, GIT_SAFE_LONG_VALUE_PREFIXES)) {
                return true;
            }
        }
        return false;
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
            if (!isExplicitHttpUrl(arg)) {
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
        return isAllowedLongFlagToken(arg, CURL_SAFE_LONG_FLAGS, CURL_SAFE_LONG_VALUE_PREFIXES) ? index : -1;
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

    private static boolean isAllowedLongFlagToken(String arg, Set<String> safeExact, Set<String> safePrefixes) {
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

    private static boolean matchesFlagToken(String arg, Set<String> flags) {
        if (flags.contains(arg)) {
            return true;
        }
        int eq = arg.indexOf('=');
        if (eq > 0 && flags.contains(arg.substring(0, eq))) {
            return true;
        }
        if (arg.length() > 2 && arg.charAt(0) == '-' && arg.charAt(1) != '-') {
            for (int k = 1; k < arg.length(); k++) {
                if (flags.contains("-" + arg.charAt(k))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** What one reader found: the names in the order they were found, whether it is sure of the line and whether {@code sudo} is used. */
    private record Reading(List<String> names, boolean complete, boolean usesSudo) {
    }

    /** A word of a command: its text with quotes and escapes resolved, and whether an expansion or pattern makes the real text unknown. */
    private record Word(String text, boolean dynamic) {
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

        Reader(String source, int nesting) {
            this.source = source;
            this.nesting = nesting;
        }

        Reading read() {
            boolean complete = true;
            try {
                if (!withinLimit() || source.isEmpty() || nesting > MAX_NESTING || hasLineBreakOrNul()) {
                    throw new Unknown();
                }
                line(0, false);
            } catch (Unknown refused) {
                // The line is not one the grammar knows: the names found so far are kept and the answer is incomplete.
                complete = false;
            }
            return new Reading(List.copyOf(names), complete && !unsafeEffect, usesSudo);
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
        private void invocation(List<Word> words, int depth) {
            if (words.isEmpty() || nesting + depth > MAX_NESTING) {
                throw new Unknown();
            }
            Word head = words.get(0);
            String headText = head.text();
            String baseName = basename(headText);
            usesSudo |= PRIVILEGE_WRAPPERS.contains(baseName);
            if (head.dynamic() || !PROGRAM_NAME.matcher(headText).matches() || RESERVED.contains(headText)) {
                scanForPrivilegeWrappers(words, 1);
                throw new Unknown();
            }
            names.add(headText);
            if (PRIVILEGE_WRAPPERS.contains(headText)) {
                privilegeWrapper(headText, words, depth);
            } else if ("busybox".equals(headText)) {
                busybox(words, depth);
            } else if (SHELLS.contains(headText)) {
                shell(words, depth);
            } else if (PREFIX_WRAPPERS.contains(headText)) {
                prefixWrapper(headText, words, depth);
            } else if (OPAQUE_WRAPPERS.contains(headText)) {
                scanForPrivilegeWrappers(words, 1);
                unsafeEffect = true;
            } else {
                checkDangerousFlags(headText, words);
            }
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
            return Character.isWhitespace(c) || c == ';' || c == '&' || c == '|' || c == '(' || c == ')' || c == '<' || c == '>' || c == '\'' || c == '"' || c == '`';
        }

        private void privilegeWrapper(String wrapper, List<Word> words, int depth) {
            usesSudo = true;
            switch (wrapper) {
                case SUDO, "sudo-rs" -> sudo(words, depth);
                case "doas" -> unwrapPrivilegeWithFlags(words, depth, DOAS_PLAIN_FLAGS, DOAS_VALUE_FLAGS, Set.of());
                case "pkexec" -> unwrapPrivilegeWithFlags(words, depth, PKEXEC_PLAIN_FLAGS, PKEXEC_VALUE_FLAGS, PKEXEC_ASSIGNED_PREFIXES);
                case "pfexec" -> unwrapPrivilegeWithFlags(words, depth, Set.of(), PFEXEC_VALUE_FLAGS, Set.of());
                case "run0" -> unwrapPrivilegeWithFlags(words, depth, RUN0_PLAIN_FLAGS, RUN0_VALUE_FLAGS, RUN0_ASSIGNED_PREFIXES);
                case "setpriv" -> unwrapPrivilegeWithFlags(words, depth, SETPRIV_PLAIN_FLAGS, SETPRIV_VALUE_FLAGS, SETPRIV_ASSIGNED_PREFIXES);
                case "gosu", "su-exec" -> unwrapUserSpecPrivilege(words, depth);
                default -> {
                    scanForPrivilegeWrappers(words, 1);
                    throw new Unknown();
                }
            }
        }

        private void unwrapUserSpecPrivilege(List<Word> words, int depth) {
            if (words.size() < 3 || words.get(1).dynamic() || words.get(1).text().startsWith("-")) {
                scanForPrivilegeWrappers(words, 1);
                throw new Unknown();
            }
            invocation(words.subList(2, words.size()), depth + 1);
        }

        private void unwrapPrivilegeWithFlags(List<Word> words, int depth, Set<String> plainFlags, Set<String> valueFlags, Set<String> assignedPrefixes) {
            int n = 1;
            while (n < words.size() && words.get(n).text().startsWith("-")) {
                if (words.get(n).dynamic()) {
                    scanForPrivilegeWrappers(words, n);
                    throw new Unknown();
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
                    continue;
                }
                scanForPrivilegeWrappers(words, n);
                throw new Unknown();
            }
            if (n == words.size()) {
                throw new Unknown();
            }
            invocation(words.subList(n, words.size()), depth + 1);
        }

        private int consumeFlagValue(List<Word> words, int index) {
            if (index >= words.size() || words.get(index).dynamic()) {
                scanForPrivilegeWrappers(words, index);
                throw new Unknown();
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

        private void busybox(List<Word> words, int depth) {
            unsafeEffect = true;
            scanForPrivilegeWrappers(words, 1);
            if (words.size() < 2 || words.get(1).dynamic() || words.get(1).text().startsWith("-")) {
                throw new Unknown();
            }
            invocation(words.subList(1, words.size()), depth + 1);
        }

        private void prefixWrapper(String wrapper, List<Word> words, int depth) {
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
                                scanForPrivilegeWrappers(words, n);
                                throw new Unknown();
                            }
                            if (ENV_PLAIN_FLAGS.contains(text) || text.startsWith("--unset=") || text.startsWith("--chdir=")) {
                                n++;
                                continue;
                            }
                            if (ENV_VALUE_FLAGS.contains(text)) {
                                if (n + 1 >= words.size() || words.get(n + 1).dynamic()) {
                                    scanForPrivilegeWrappers(words, n);
                                    throw new Unknown();
                                }
                                n += 2;
                                continue;
                            }
                            // Flags such as -S/--split-string or -P alter parsing/lookup and must fail closed.
                            scanForPrivilegeWrappers(words, n);
                            throw new Unknown();
                        }
                        if (ENV_ASSIGNMENT.matcher(text).matches()) {
                            unsafeEffect = true;
                            n++;
                            continue;
                        }
                        break;
                    }
                    if (n >= words.size()) {
                        return; // plain `env` printing environment variables
                    }
                }
                case "timeout" -> {
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            scanForPrivilegeWrappers(words, n);
                            throw new Unknown();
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
                                scanForPrivilegeWrappers(words, n);
                                throw new Unknown();
                            }
                            n++;
                            continue;
                        }
                        scanForPrivilegeWrappers(words, n);
                        throw new Unknown();
                    }
                    // Consume the duration positional operand before the wrapped command.
                    if (n >= words.size() || words.get(n).dynamic()) {
                        scanForPrivilegeWrappers(words, n);
                        throw new Unknown();
                    }
                    n++;
                    if (n >= words.size()) {
                        throw new Unknown();
                    }
                }
                case "nice" -> {
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            scanForPrivilegeWrappers(words, n);
                            throw new Unknown();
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
                                scanForPrivilegeWrappers(words, n);
                                throw new Unknown();
                            }
                            n++;
                            continue;
                        }
                        scanForPrivilegeWrappers(words, n);
                        throw new Unknown();
                    }
                    if (n >= words.size()) {
                        return; // plain `nice` prints current niceness
                    }
                }
                case "ionice" -> {
                    boolean targetsExistingProcess = false;
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            scanForPrivilegeWrappers(words, n);
                            throw new Unknown();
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
                                scanForPrivilegeWrappers(words, n);
                                throw new Unknown();
                            }
                            n++;
                            continue;
                        }
                        if (IONICE_PID_FLAGS.contains(flag)) {
                            targetsExistingProcess = true;
                            if (n >= words.size() || words.get(n).dynamic()) {
                                scanForPrivilegeWrappers(words, n);
                                throw new Unknown();
                            }
                            n++;
                            continue;
                        }
                        scanForPrivilegeWrappers(words, n);
                        throw new Unknown();
                    }
                    if (targetsExistingProcess || n >= words.size()) {
                        return;
                    }
                }
                case "stdbuf" -> {
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            scanForPrivilegeWrappers(words, n);
                            throw new Unknown();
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
                                scanForPrivilegeWrappers(words, n);
                                throw new Unknown();
                            }
                            n++;
                            continue;
                        }
                        scanForPrivilegeWrappers(words, n);
                        throw new Unknown();
                    }
                    if (n >= words.size()) {
                        throw new Unknown();
                    }
                }
                case "nohup" -> {
                    if (n < words.size() && "--".equals(words.get(n).text())) {
                        n++;
                    }
                    if (n >= words.size()) {
                        throw new Unknown();
                    }
                }
                case "setsid" -> {
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            scanForPrivilegeWrappers(words, n);
                            throw new Unknown();
                        }
                        String flag = current.text();
                        n++;
                        if ("--".equals(flag)) {
                            break;
                        }
                        if (SETSID_PLAIN_FLAGS.contains(flag)) {
                            continue;
                        }
                        scanForPrivilegeWrappers(words, n);
                        throw new Unknown();
                    }
                    if (n >= words.size()) {
                        throw new Unknown();
                    }
                }
                case "command" -> {
                    boolean queryOnly = false;
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            scanForPrivilegeWrappers(words, n);
                            throw new Unknown();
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
                        scanForPrivilegeWrappers(words, n);
                        throw new Unknown();
                    }
                    if (queryOnly) {
                        return;
                    }
                    if (n >= words.size()) {
                        throw new Unknown();
                    }
                }
                case "builtin" -> {
                    if (n < words.size() && "--".equals(words.get(n).text())) {
                        n++;
                    }
                    if (n >= words.size()) {
                        throw new Unknown();
                    }
                }
                case "exec" -> {
                    while (n < words.size() && words.get(n).text().startsWith("-")) {
                        Word current = words.get(n);
                        if (current.dynamic()) {
                            scanForPrivilegeWrappers(words, n);
                            throw new Unknown();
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
                                scanForPrivilegeWrappers(words, n);
                                throw new Unknown();
                            }
                            n++;
                            continue;
                        }
                        scanForPrivilegeWrappers(words, n);
                        throw new Unknown();
                    }
                    if (n >= words.size()) {
                        throw new Unknown();
                    }
                }
                default -> {
                    scanForPrivilegeWrappers(words, 1);
                    throw new Unknown();
                }
            }
            invocation(words.subList(n, words.size()), depth + 1);
        }

        /**
         * Flags known file-writing or nested command-execution options on common utilities as {@code unsafeEffect} (INCOMPLETE) so COMMAND_SET cannot auto-approve arbitrary
         * file mutation or hidden execution.
         */
        private void checkDangerousFlags(String headText, List<Word> words) {
            if (words.size() <= 1) {
                return;
            }
            if ("find".equals(headText)) {
                for (int i = 1; i < words.size(); i++) {
                    String arg = words.get(i).text();
                    if (FIND_MUTATING_FLAGS.contains(arg)) {
                        unsafeEffect = true;
                    } else if (FIND_EXEC_FLAGS.contains(arg)) {
                        unsafeEffect = true;
                        int next = i + 1;
                        if (next < words.size()) {
                            Word execHead = words.get(next);
                            String execText = execHead.text();
                            if (containsPrivilegeWrapper(execText)) {
                                usesSudo = true;
                            }
                            if (!execHead.dynamic() && PROGRAM_NAME.matcher(execText).matches() && !RESERVED.contains(execText)) {
                                names.add(execText);
                            }
                            // Also scan remaining tokens in the -exec block up to `;` or `+` (including quoted shell -c payloads) for privilege wrappers.
                            for (int j = next + 1; j < words.size(); j++) {
                                String tok = words.get(j).text();
                                if (";".equals(tok) || "+".equals(tok)) {
                                    break;
                                }
                                if (containsPrivilegeWrapper(tok)) {
                                    usesSudo = true;
                                }
                            }
                        }
                    }
                }
                return;
            }
            if ("sed".equals(headText)) {
                inspectSedFlags(words);
                return;
            }
            if (AWK_NAMES.contains(headText)) {
                inspectAwkFlags(words);
                return;
            }
            if ("tar".equals(headText)) {
                checkUtilityFlags(words, TAR_UNSAFE_FLAGS, TAR_SAFE_LONG_FLAGS, TAR_SAFE_LONG_VALUE_PREFIXES);
                if (words.size() > 1 && !words.get(1).text().startsWith("-")) {
                    String cluster = words.get(1).text();
                    if (cluster.chars().anyMatch(ch -> ch == 'I' || ch == 'F' || ch == 'T' || ch == 'x' || ch == 'c' || ch == 'r' || ch == 'u' || ch == 'A' || ch == 'W')) {
                        unsafeEffect = true;
                    }
                }
                return;
            }
            if ("git".equals(headText)) {
                if (isUnsafeGitArgs(extractArgTexts(words))) {
                    unsafeEffect = true;
                }
                return;
            }
            if ("curl".equals(headText)) {
                if (isUnsafeCurlArgs(extractArgTexts(words))) {
                    unsafeEffect = true;
                }
                return;
            }
            if ("wget".equals(headText)) {
                inspectWgetFlags(words);
                return;
            }
            if ("sort".equals(headText)) {
                checkUtilityFlags(words, SORT_UNSAFE_FLAGS, SORT_SAFE_LONG_FLAGS, SORT_SAFE_LONG_VALUE_PREFIXES);
                return;
            }
            if ("uniq".equals(headText)) {
                if (isUnsafeUniqArgs(extractArgTexts(words))) {
                    unsafeEffect = true;
                }
                return;
            }
            if ("rsync".equals(headText)) {
                if (isUnsafeRsyncArgs(extractArgTexts(words))) {
                    unsafeEffect = true;
                }
            }
        }

        private static List<String> extractArgTexts(List<Word> words) {
            List<String> args = new ArrayList<>(Math.max(0, words.size() - 1));
            for (int i = 1; i < words.size(); i++) {
                args.add(words.get(i).text());
            }
            return args;
        }

        private void inspectSedFlags(List<Word> words) {
            ArgCheck result = evaluateSedArgs(extractArgTexts(words));
            unsafeEffect |= result.unsafeEffect();
            usesSudo |= result.usesSudo();
        }

        private void inspectAwkFlags(List<Word> words) {
            ArgCheck result = evaluateAwkArgs(extractArgTexts(words));
            unsafeEffect |= result.unsafeEffect();
            usesSudo |= result.usesSudo();
        }

        private void checkUtilityFlags(List<Word> words, Set<String> unsafeFlags, Set<String> safeLongFlags, Set<String> safeLongPrefixes) {
            if (hasAnyFlag(words, unsafeFlags) || hasUnknownLongFlag(words, safeLongFlags, safeLongPrefixes)) {
                unsafeEffect = true;
            }
        }

        private void inspectWgetFlags(List<Word> words) {
            if (isUnsafeWgetArgs(extractArgTexts(words))) {
                unsafeEffect = true;
            }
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
                if (cmd == 'e' || cmd == 'w' || cmd == 'W') {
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

        private static boolean hasUnknownLongFlag(List<Word> words, Set<String> safeExact, Set<String> safePrefixes) {
            for (int i = 1; i < words.size(); i++) {
                String arg = words.get(i).text();
                if ("--".equals(arg)) {
                    break;
                }
                if (!isAllowedLongFlag(arg, safeExact, safePrefixes)) {
                    return true;
                }
            }
            return false;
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

        private static boolean hasAnyFlag(List<Word> words, Set<String> flags) {
            for (int i = 1; i < words.size(); i++) {
                String arg = words.get(i).text();
                if ("--".equals(arg)) {
                    break;
                }
                if (flags.contains(arg)) {
                    return true;
                }
                int eq = arg.indexOf('=');
                if (eq > 0 && flags.contains(arg.substring(0, eq))) {
                    return true;
                }
                // Short attached form or combined short flag cluster like `-o/tmp/file` or `-sLo`.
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
            }
            return false;
        }

        private void sudo(List<Word> words, int depth) {
            usesSudo = true;
            int n = 1;
            while (n < words.size() && words.get(n).text().startsWith("-")) {
                if (words.get(n).dynamic()) {
                    throw new Unknown();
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
                        throw new Unknown();
                    }
                    n++;
                    continue;
                }
                if (SUDO_ASSIGNED_OPTION.matcher(flag).lookingAt()) {
                    continue;
                }
                if (SUDO_INFO_FLAGS.contains(flag) && n == words.size()) {
                    return;
                }
                throw new Unknown();
            }
            if (n == words.size()) {
                throw new Unknown();
            }
            invocation(words.subList(n, words.size()), depth + 1);
        }

        private void shell(List<Word> words, int depth) {
            int code = -1;
            for (int n = 1; n < words.size() && startsWithSign(words.get(n).text()); n++) {
                Word flag = words.get(n);
                if (flag.dynamic()) {
                    throw new Unknown();
                }
                String text = flag.text();
                if ("--".equals(text)) {
                    break;
                }
                if (SHELL_PLAIN_FLAGS.contains(text)) {
                    continue;
                }
                boolean hasC = text.indexOf('c') >= 0;
                if (!SHELL_FLAG.matcher(text).matches() || (text.startsWith("+") && hasC)) {
                    throw new Unknown();
                }
                if (hasC) {
                    code = n + 1;
                    break;
                }
            }
            if (code < 0) {
                return;
            }
            if (code >= words.size() || words.get(code).dynamic() || depth >= MAX_NESTING) {
                throw new Unknown();
            }
            Reading inner = new Reader(words.get(code).text(), nesting + depth + 1).read();
            names.addAll(inner.names());
            usesSudo |= inner.usesSudo();
            if (!inner.complete()) {
                throw new Unknown();
            }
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
                        throw new Unknown();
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
                        line(depth + 1, true);
                        text.append("<substitution>");
                        continue;
                    }
                    // Parameter and arithmetic expansion can itself contain executable syntax.
                    if (at(index + 1) == '{' || at(index + 1) == '(') {
                        throw new Unknown();
                    }
                    Matcher variable = VARIABLE.matcher(source);
                    variable.region(index, source.length());
                    if (!variable.lookingAt()) {
                        throw new Unknown();
                    }
                    text.append(variable.group());
                    index = variable.end();
                    continue;
                }
                if (c == '`' && quote != '\'') {
                    int end = source.indexOf('`', index + 1);
                    if (end < 0) {
                        throw new Unknown();
                    }
                    String program = source.substring(index + 1, end);
                    if (program.indexOf('\\') >= 0) {
                        throw new Unknown();
                    }
                    Reading inner = new Reader(program, nesting + depth + 1).read();
                    names.addAll(inner.names());
                    usesSudo |= inner.usesSudo();
                    if (!inner.complete()) {
                        throw new Unknown();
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
                throw new Unknown();
            }
            return new Word(text.toString(), dynamic);
        }

        /** Reads a list of commands to the end of the line, or (nested) to the closing parenthesis of a {@code $(...)}. */
        private void line(int depth, boolean nested) {
            if (depth > MAX_NESTING) {
                throw new Unknown();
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
                        throw new Unknown();
                    }
                    if (!words.isEmpty()) {
                        invocation(words, depth);
                        needCommand = false;
                    }
                    if (needCommand) {
                        throw new Unknown();
                    }
                    index++;
                    return;
                }
                if (c == '(') {
                    throw new Unknown();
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
                    if (at(index) == '(' || at(index) == '&') {
                        throw new Unknown();
                    }
                    while (index < source.length() && (source.charAt(index) == ' ' || source.charAt(index) == '\t')) {
                        index++;
                    }
                    word(depth);
                    unsafeEffect = true;
                    continue;
                }
                if (c == ';' || c == '&' || c == '|') {
                    if (words.isEmpty()) {
                        throw new Unknown();
                    }
                    invocation(words, depth);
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
                    char operator = c;
                    index++;
                    boolean writesFile = operator == '>';
                    if (operator == '>') {
                        if (at(index) == '>' || at(index) == '|') {
                            index++;
                        }
                    } else {
                        if (at(index) == '<') {
                            throw new Unknown();
                        }
                        if (at(index) == '>') {
                            index++;
                            writesFile = true;
                        }
                    }
                    if (at(index) == '(' || at(index) == '&') {
                        throw new Unknown();
                    }
                    while (index < source.length() && (source.charAt(index) == ' ' || source.charAt(index) == '\t')) {
                        index++;
                    }
                    word(depth);
                    if (writesFile) {
                        unsafeEffect = true;
                    }
                    continue;
                }
                words.add(word(depth));
                needCommand = true;
            }
            if (nested) {
                throw new Unknown();
            }
            if (!words.isEmpty()) {
                invocation(words, depth);
                needCommand = false;
            }
            if (needCommand) {
                throw new Unknown();
            }
        }
    }
}
