package io.github.jaeseongs95.opermand.ssh.platform;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Shared fail-closed argument and URL validation rules for cross-platform POSIX and Windows CLI utilities.
 * Instance-based collaborator so {@link PosixCommandLineGrammar} and {@link WindowsCommandLineGrammar} share one
 * source of truth for tar, sort, git, rsync, and HTTP(S) URL checks without duplicating flag tables.
 */
final class SharedCommandUtilityRules {

    private static final Set<String> TAR_UNSAFE_FLAGS = Set.of(
        "--to-command", "--checkpoint-action", "--use-compress-program", "--rsh-command",
        "--new-volume-script", "--info-script", "--files-from",
        "--extract", "--get", "--create", "--append", "--update", "--catenate", "--concatenate", "--delete",
        "-I", "-F", "-T", "-x", "-c", "-r", "-u", "-A", "-W"
    );
    private static final Set<String> TAR_SAFE_LONG_FLAGS = Set.of(
        "--list", "--verbose", "--gzip", "--bzip2", "--xz", "--zstd", "--file", "--directory",
        "--numeric-owner", "--utc", "--full-time", "--force-local", "--version", "--help"
    );
    private static final Set<String> TAR_SAFE_LONG_VALUE_PREFIXES = Set.of("--file=", "--directory=");
    private static final Set<Character> TAR_VALUE_SHORT_FLAGS = Set.of('C', 'b', 'g', 'H', 'K', 'L', 'N', 'V', 'X');

    private enum TarArgKind {
        ARCHIVE,
        VALUE
    }

    private static final Set<String> SORT_UNSAFE_FLAGS = Set.of("-o", "--output", "/o", "--compress-program");
    private static final Set<String> SORT_SAFE_LONG_FLAGS = Set.of(
        "--reverse", "--numeric-sort", "--general-numeric-sort", "--human-numeric-sort", "--month-sort", "--version-sort", "--unique",
        "--ignore-case", "--ignore-leading-blanks", "--dictionary-order", "--stable", "--check", "--merge", "--key", "--field-separator",
        "--zero-terminated", "--version", "--help"
    );
    private static final Set<String> SORT_SAFE_LONG_VALUE_PREFIXES = Set.of("--key=", "--field-separator=", "--check=");

    private static final Set<String> GIT_UNSAFE_FLAGS = Set.of(
        "-c", "-C", "-u", "--config", "--config-env", "--exec-path", "--upload-pack", "--receive-pack", "--output", "-o", "--ext-diff", "--paginate", "--no-index"
    );
    private static final Set<String> GIT_SAFE_GLOBAL_INFO_FLAGS = Set.of("--version", "-v", "--help", "-h");
    private static final Set<String> GIT_SAFE_GLOBAL_FLAGS = Set.of("--no-pager", "--version", "-v", "--help", "-h");
    private static final Set<String> GIT_READ_ONLY_SUBCOMMANDS = Set.of(
        "status", "log", "diff", "show", "rev-parse", "describe", "ls-files", "ls-tree",
        "cat-file", "blame", "shortlog", "rev-list", "merge-base", "for-each-ref", "name-rev",
        "version", "help"
    );
    private static final Set<String> GIT_HELP_SAFE_FLAGS = Set.of("--all", "-a", "--guides", "-g");
    private static final Set<String> GIT_SAFE_LONG_FLAGS = Set.of(
        "--version", "--no-pager", "--oneline", "--stat", "--short", "--porcelain", "--branch", "--all", "--graph",
        "--decorate", "--name-only", "--name-status", "--cached", "--staged", "--format", "--pretty", "--max-count", "--since", "--until",
        "--author", "--grep", "--abbrev-commit", "--no-merges", "--show-toplevel", "--is-inside-work-tree", "--shortstat", "--numstat",
        "--summary", "--word-diff", "--color", "--no-color", "--patch", "--unified", "--abbrev-ref", "--tags", "--count"
    );
    private static final Set<String> GIT_SAFE_LONG_VALUE_PREFIXES = Set.of(
        "--format=", "--pretty=", "--max-count=", "--since=", "--until=", "--author=", "--grep=", "--word-diff=", "--color=", "--unified=", "--decorate="
    );
    private static final Set<Character> GIT_SAFE_SHORT_FLAGS = Set.of(
        's', 'n', 'p', 'q', 'v', 'a', 'b', 'r', 'd', 't', 'l', 'z',
        '0', '1', '2', '3', '4', '5', '6', '7', '8', '9'
    );

    private static final Set<String> RSYNC_SAFE_LONG_FLAGS = Set.of(
        "--dry-run", "--list-only", "--verbose", "--stats", "--human-readable", "--version", "--help"
    );
    private static final Set<Character> RSYNC_PURE_BOOLEAN_SHORT_FLAGS = Set.of(
        'a', 'c', 'd', 'g', 'h', 'i', 'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'x', 'y', 'z',
        'A', 'C', 'D', 'E', 'H', 'I', 'J', 'K', 'L', 'N', 'O', 'P', 'R', 'S', 'U', 'W', 'X',
        '0', '4', '6', '8'
    );

    boolean isExplicitHttpUrl(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp) || cp == '\ufeff') {
                return false;
            }
            i += Character.charCount(cp);
        }
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return false;
            }
            String host = uri.getHost();
            return host != null && !host.isEmpty();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    boolean isUnsafeTarArgs(List<String> args, boolean allowWindowsDrive) {
        boolean forceLocal = false;
        boolean sawRemoteColonSpec = false;
        boolean optionsEnded = false;
        boolean sawOldCluster = false;
        Deque<TarArgKind> pendingArgs = new ArrayDeque<>();

        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (!pendingArgs.isEmpty()) {
                TarArgKind expected = pendingArgs.pollFirst();
                if (expected == TarArgKind.ARCHIVE && hasRemoteColonSpec(arg, allowWindowsDrive)) {
                    sawRemoteColonSpec = true;
                }
                continue;
            }
            if (!optionsEnded && "--".equals(arg)) {
                optionsEnded = true;
                continue;
            }
            if (!optionsEnded && arg.startsWith("-") && arg.length() > 1) {
                if (arg.startsWith("--")) {
                    if (matchesPosixFlag(arg, TAR_UNSAFE_FLAGS) || !isAllowedLongFlag(arg, TAR_SAFE_LONG_FLAGS, TAR_SAFE_LONG_VALUE_PREFIXES)) {
                        return true;
                    }
                    if ("--force-local".equals(arg)) {
                        forceLocal = true;
                    } else if ("--file".equals(arg)) {
                        pendingArgs.addLast(TarArgKind.ARCHIVE);
                    } else if ("--directory".equals(arg)) {
                        pendingArgs.addLast(TarArgKind.VALUE);
                    } else if (arg.startsWith("--file=") && hasRemoteColonSpec(arg.substring("--file=".length()), allowWindowsDrive)) {
                        sawRemoteColonSpec = true;
                    }
                    continue;
                }
                TarShortClusterResult cluster = inspectTarShortCluster(arg, allowWindowsDrive, pendingArgs);
                if (cluster == TarShortClusterResult.UNSAFE) {
                    return true;
                }
                if (cluster == TarShortClusterResult.REMOTE_SPEC) {
                    sawRemoteColonSpec = true;
                }
                continue;
            }
            if (i == 0 && !arg.startsWith("-")) {
                sawOldCluster = true;
                if (isUnsafeTarOldCluster(arg, pendingArgs)) {
                    return true;
                }
                continue;
            }
            if (!sawOldCluster && hasRemoteColonSpec(arg, allowWindowsDrive)) {
                sawRemoteColonSpec = true;
            }
        }
        return sawRemoteColonSpec && !forceLocal;
    }

    private enum TarShortClusterResult {
        SAFE,
        REMOTE_SPEC,
        UNSAFE
    }

    private static TarShortClusterResult inspectTarShortCluster(String arg, boolean allowWindowsDrive, Deque<TarArgKind> pendingArgs) {
        for (int k = 1; k < arg.length(); k++) {
            char ch = arg.charAt(k);
            if (isUnsafeTarShortFlag(ch)) {
                return TarShortClusterResult.UNSAFE;
            }
            if (ch == 'f') {
                if (k + 1 < arg.length()) {
                    return hasRemoteColonSpec(arg.substring(k + 1), allowWindowsDrive)
                        ? TarShortClusterResult.REMOTE_SPEC
                        : TarShortClusterResult.SAFE;
                }
                pendingArgs.addLast(TarArgKind.ARCHIVE);
                return TarShortClusterResult.SAFE;
            }
            if (TAR_VALUE_SHORT_FLAGS.contains(ch)) {
                if (k + 1 == arg.length()) {
                    pendingArgs.addLast(TarArgKind.VALUE);
                }
                return TarShortClusterResult.SAFE;
            }
        }
        return TarShortClusterResult.SAFE;
    }

    private static boolean isUnsafeTarShortFlag(char ch) {
        return ch == 'I' || ch == 'F' || ch == 'T' || ch == 'x' || ch == 'c' || ch == 'r' || ch == 'u' || ch == 'A' || ch == 'W';
    }

    private static boolean isUnsafeTarOldCluster(String cluster, Deque<TarArgKind> pendingArgs) {
        for (int k = 0; k < cluster.length(); k++) {
            char ch = cluster.charAt(k);
            if (isUnsafeTarShortFlag(ch)) {
                return true;
            }
            if (ch == 'f') {
                pendingArgs.addLast(TarArgKind.ARCHIVE);
            } else if (TAR_VALUE_SHORT_FLAGS.contains(ch)) {
                pendingArgs.addLast(TarArgKind.VALUE);
            }
        }
        return false;
    }

    boolean isUnsafeSortArgs(List<String> args, boolean rejectSlashO) {
        boolean optionsEnded = false;
        for (String arg : args) {
            if (rejectSlashO && arg.toLowerCase(Locale.ROOT).startsWith("/o")) {
                return true;
            }
            if (!optionsEnded && "--".equals(arg)) {
                optionsEnded = true;
                continue;
            }
            if (!optionsEnded && (matchesPosixFlag(arg, SORT_UNSAFE_FLAGS) || !isAllowedLongFlag(arg, SORT_SAFE_LONG_FLAGS, SORT_SAFE_LONG_VALUE_PREFIXES))) {
                return true;
            }
        }
        return false;
    }

    boolean isUnsafeGitArgs(List<String> args) {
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

    private boolean hasUnsafeGitSubcommandArgs(String subcommand, List<String> args, int start) {
        if ("help".equals(subcommand)) {
            for (int i = start; i < args.size(); i++) {
                if (!GIT_HELP_SAFE_FLAGS.contains(args.get(i))) {
                    return true;
                }
            }
            return false;
        }
        boolean isDiff = "diff".equals(subcommand);
        boolean optionsEnded = false;
        int diffOperands = 0;
        for (int i = start; i < args.size(); i++) {
            String arg = args.get(i);
            if (!optionsEnded && "--".equals(arg)) {
                optionsEnded = true;
                continue;
            }
            if (!optionsEnded && arg.startsWith("-") && arg.length() > 1) {
                if (matchesPosixFlag(arg, GIT_UNSAFE_FLAGS) || !isAllowedLongFlag(arg, GIT_SAFE_LONG_FLAGS, GIT_SAFE_LONG_VALUE_PREFIXES)) {
                    return true;
                }
                if (!arg.startsWith("--") && hasUnsafeGitShortFlag(arg)) {
                    return true;
                }
                continue;
            }
            if (isDiff) {
                diffOperands++;
                if (diffOperands >= 2 || isSuspiciousNonRepoDiffOperand(arg)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasUnsafeGitShortFlag(String arg) {
        for (int k = 1; k < arg.length(); k++) {
            if (!GIT_SAFE_SHORT_FLAGS.contains(arg.charAt(k))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSuspiciousNonRepoDiffOperand(String arg) {
        if (arg.startsWith("/") || arg.startsWith("~") || arg.startsWith("\\")
            || "..".equals(arg) || arg.startsWith("../") || arg.startsWith("..\\")
            || arg.startsWith("./") || arg.startsWith(".\\")) {
            return true;
        }
        return hasRemoteColonSpec(arg, false);
    }

    boolean isUnsafeRsyncArgs(List<String> args, boolean allowWindowsDrive) {
        boolean explicitReadOnly = false;
        boolean optionsEnded = false;
        for (String arg : args) {
            if (!optionsEnded && "--".equals(arg)) {
                optionsEnded = true;
                continue;
            }
            if (!optionsEnded && arg.startsWith("--")) {
                if (!RSYNC_SAFE_LONG_FLAGS.contains(arg)) {
                    return true;
                }
                if ("--dry-run".equals(arg) || "--list-only".equals(arg)
                    || "--version".equals(arg) || "--help".equals(arg)) {
                    explicitReadOnly = true;
                }
                continue;
            }
            if (!optionsEnded && arg.startsWith("-") && arg.length() > 1) {
                Boolean containsDryRun = inspectSafeRsyncShortBundle(arg);
                if (containsDryRun == null) {
                    return true;
                }
                if (containsDryRun) {
                    explicitReadOnly = true;
                }
                continue;
            }
            if (isRemoteRsyncSpec(arg, allowWindowsDrive)) {
                return true;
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

    private static boolean isRemoteRsyncSpec(String arg, boolean allowWindowsDrive) {
        if (arg.contains("::") || arg.toLowerCase(Locale.ROOT).startsWith("rsync://")) {
            return true;
        }
        return hasRemoteColonSpec(arg, allowWindowsDrive);
    }

    static boolean hasRemoteColonSpec(String arg, boolean allowWindowsDrive) {
        int colon = arg.indexOf(':');
        if (colon < 0) {
            return false;
        }
        if (allowWindowsDrive && colon == 1 && Character.isLetter(arg.charAt(0))) {
            return arg.indexOf(':', 2) >= 0;
        }
        return true;
    }

    boolean matchesPosixFlag(String arg, Set<String> flags) {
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
                if (flags.contains("-" + arg.charAt(k))) {
                    return true;
                }
            }
        }
        return false;
    }

    boolean isAllowedLongFlag(String arg, Set<String> safeExact, Set<String> safePrefixes) {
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
}
