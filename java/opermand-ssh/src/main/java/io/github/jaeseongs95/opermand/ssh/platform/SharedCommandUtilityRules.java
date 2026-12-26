package io.github.jaeseongs95.opermand.ssh.platform;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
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

    private static final Set<String> TAR_SAFE_LONG_FLAGS = Set.of(
        "--list", "--verbose", "--gzip", "--bzip2", "--xz", "--zstd", "--file", "--directory",
        "--numeric-owner", "--utc", "--full-time", "--force-local", "--version", "--help"
    );
    private static final Set<String> TAR_SAFE_LONG_VALUE_PREFIXES = Set.of("--file=", "--directory=");
    private static final Set<Character> TAR_SAFE_BOOLEAN_SHORT_FLAGS = Set.of('v', 'z', 'j', 'J');

    private enum TarArgKind {
        ARCHIVE,
        VALUE
    }

    private static final class TarScanState {
        boolean explicitReadOnly;
        boolean forceLocal;
        boolean sawRemoteColonSpec;
        boolean optionsEnded;
        boolean sawOldCluster;
        boolean sawArchiveFlag;
        final Deque<TarArgKind> pendingArgs = new ArrayDeque<>();
    }

    private static final Set<String> SORT_SAFE_LONG_BOOLEAN_FLAGS = Set.of(
        "--reverse", "--numeric-sort", "--general-numeric-sort", "--human-numeric-sort", "--month-sort", "--version-sort", "--unique",
        "--ignore-case", "--ignore-leading-blanks", "--dictionary-order", "--ignore-nonprinting", "--stable", "--check", "--merge",
        "--zero-terminated", "--version", "--help"
    );
    private static final Set<String> SORT_SAFE_LONG_VALUE_FLAGS = Set.of(
        "--key", "--field-separator", "--buffer-size", "--parallel", "--sort", "--batch-size"
    );
    private static final Set<String> SORT_SAFE_LONG_VALUE_PREFIXES = Set.of(
        "--key=", "--field-separator=", "--check=", "--buffer-size=", "--parallel=", "--sort=", "--batch-size="
    );
    private static final Set<Character> SORT_SAFE_SHORT_BOOLEAN_FLAGS = Set.of(
        'b', 'c', 'C', 'd', 'f', 'g', 'h', 'i', 'm', 'M', 'n', 'r', 'R', 's', 'u', 'V', 'z'
    );
    private static final Set<Character> SORT_SAFE_SHORT_VALUE_FLAGS = Set.of('k', 't', 'S');

    private static final Set<String> GIT_SAFE_GLOBAL_INFO_FLAGS = Set.of("--version", "-v", "--help", "-h");
    private static final Set<String> GIT_SAFE_GLOBAL_FLAGS = Set.of("--no-pager", "--version", "-v", "--help", "-h");
    private static final Set<String> GIT_READ_ONLY_SUBCOMMANDS = Set.of(
        "status", "log", "diff", "show", "rev-parse", "describe", "ls-files", "ls-tree",
        "cat-file", "blame", "shortlog", "rev-list", "merge-base", "for-each-ref", "name-rev",
        "version", "help"
    );
    private static final Set<String> GIT_HELP_SAFE_FLAGS = Set.of("--all", "-a", "--guides", "-g");
    private static final Set<String> GIT_SAFE_LONG_BOOLEAN_FLAGS = Set.of(
        "--version", "--no-pager", "--oneline", "--stat", "--short", "--porcelain", "--branch", "--all", "--graph",
        "--decorate", "--name-only", "--name-status", "--cached", "--staged", "--pretty", "--abbrev-commit", "--no-merges",
        "--show-toplevel", "--is-inside-work-tree", "--shortstat", "--numstat", "--summary", "--word-diff",
        "--color", "--no-color", "--patch", "--unified", "--abbrev-ref", "--tags"
    );
    private static final Set<String> GIT_SAFE_LONG_VALUE_FLAGS = Set.of(
        "--format", "--max-count", "--since", "--until", "--author", "--grep"
    );
    private static final Set<String> GIT_SAFE_LONG_VALUE_PREFIXES = Set.of(
        "--format=", "--pretty=", "--max-count=", "--since=", "--until=", "--author=", "--grep=", "--word-diff=",
        "--color=", "--unified=", "--decorate=", "--count="
    );
    private static final Set<Character> GIT_SAFE_SHORT_FLAGS = Set.of(
        's', 'n', 'p', 'q', 'v', 'a', 'b', 'r', 'd', 't', 'l', 'z',
        '0', '1', '2', '3', '4', '5', '6', '7', '8', '9'
    );
    private static final Set<String> GIT_BOOLEAN_DASH_N_SUBCOMMANDS = Set.of("shortlog", "blame");

    private static final Set<String> RSYNC_SAFE_LONG_FLAGS = Set.of(
        "--dry-run", "--list-only", "--verbose", "--stats", "--human-readable", "--version", "--help"
    );
    private static final Set<Character> RSYNC_PURE_BOOLEAN_SHORT_FLAGS = Set.of(
        'a', 'c', 'd', 'g', 'h', 'i', 'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'x', 'y', 'z',
        'A', 'C', 'D', 'E', 'H', 'I', 'J', 'K', 'L', 'N', 'O', 'P', 'R', 'S', 'U', 'W', 'X',
        '0', '4', '6', '8'
    );

    boolean isExplicitHttpUrl(String value) {
        if (value == null || value.isEmpty() || Utf8Text.hasInvalidOrHiddenCharacters(value)) {
            return false;
        }
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                return false;
            }
            i += Character.charCount(cp);
        }
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            String host = uri.getHost();
            return host != null && !host.isEmpty();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    boolean isUnsafeTarArgs(List<String> args, boolean allowWindowsDrive) {
        if (args.isEmpty()) {
            return false;
        }
        TarScanState state = new TarScanState();
        for (int i = 0; i < args.size(); i++) {
            if (isUnsafeTarToken(i, args.get(i), allowWindowsDrive, state)) {
                return true;
            }
        }
        return !state.explicitReadOnly || !state.pendingArgs.isEmpty() || (state.sawRemoteColonSpec && !state.forceLocal);
    }

    private boolean isUnsafeTarToken(int index, String arg, boolean allowWindowsDrive, TarScanState state) {
        if (!state.pendingArgs.isEmpty()) {
            consumeTarPendingArg(arg, allowWindowsDrive, state);
            return false;
        }
        if (!state.optionsEnded && "--".equals(arg)) {
            state.optionsEnded = true;
            return false;
        }
        if (!state.optionsEnded && arg.startsWith("-") && arg.length() > 1) {
            return arg.startsWith("--")
                ? isUnsafeTarLongFlag(arg, allowWindowsDrive, state)
                : isUnsafeTarShortCluster(arg, allowWindowsDrive, state);
        }
        if (index == 0 && !arg.startsWith("-")) {
            state.sawOldCluster = true;
            return isUnsafeTarOldCluster(arg, state);
        }
        if ((!state.sawOldCluster || !state.sawArchiveFlag) && hasRemoteColonSpec(arg, allowWindowsDrive)) {
            state.sawRemoteColonSpec = true;
        }
        return false;
    }

    private static void consumeTarPendingArg(String arg, boolean allowWindowsDrive, TarScanState state) {
        TarArgKind expected = state.pendingArgs.pollFirst();
        if (expected == TarArgKind.ARCHIVE && hasRemoteColonSpec(arg, allowWindowsDrive)) {
            state.sawRemoteColonSpec = true;
        }
    }

    private boolean isUnsafeTarLongFlag(String arg, boolean allowWindowsDrive, TarScanState state) {
        if (!isAllowedLongFlag(arg, TAR_SAFE_LONG_FLAGS, TAR_SAFE_LONG_VALUE_PREFIXES)) {
            return true;
        }
        if ("--list".equals(arg) || "--version".equals(arg) || "--help".equals(arg)) {
            state.explicitReadOnly = true;
        } else if ("--force-local".equals(arg)) {
            state.forceLocal = true;
        } else if ("--file".equals(arg)) {
            state.sawArchiveFlag = true;
            state.pendingArgs.addLast(TarArgKind.ARCHIVE);
        } else if ("--directory".equals(arg)) {
            state.pendingArgs.addLast(TarArgKind.VALUE);
        } else if (arg.startsWith("--file=")) {
            state.sawArchiveFlag = true;
            if (hasRemoteColonSpec(arg.substring("--file=".length()), allowWindowsDrive)) {
                state.sawRemoteColonSpec = true;
            }
        }
        return false;
    }

    private static boolean isUnsafeTarShortCluster(String arg, boolean allowWindowsDrive, TarScanState state) {
        for (int k = 1; k < arg.length(); k++) {
            char ch = arg.charAt(k);
            if (ch == 't') {
                state.explicitReadOnly = true;
                continue;
            }
            if (TAR_SAFE_BOOLEAN_SHORT_FLAGS.contains(ch)) {
                continue;
            }
            if (ch == 'f') {
                state.sawArchiveFlag = true;
                if (k + 1 < arg.length()) {
                    state.sawRemoteColonSpec |= hasRemoteColonSpec(arg.substring(k + 1), allowWindowsDrive);
                } else {
                    state.pendingArgs.addLast(TarArgKind.ARCHIVE);
                }
                return false;
            }
            if (ch == 'C') {
                if (k + 1 == arg.length()) {
                    state.pendingArgs.addLast(TarArgKind.VALUE);
                }
                return false;
            }
            return true;
        }
        return false;
    }

    private static boolean isUnsafeTarOldCluster(String cluster, TarScanState state) {
        for (int k = 0; k < cluster.length(); k++) {
            char ch = cluster.charAt(k);
            if (ch == 't') {
                state.explicitReadOnly = true;
            } else if (ch == 'f') {
                state.sawArchiveFlag = true;
                state.pendingArgs.addLast(TarArgKind.ARCHIVE);
            } else if (ch == 'C') {
                state.pendingArgs.addLast(TarArgKind.VALUE);
            } else if (!TAR_SAFE_BOOLEAN_SHORT_FLAGS.contains(ch)) {
                return true;
            }
        }
        return false;
    }

    boolean isUnsafeSortArgs(List<String> args, boolean rejectSlashO) {
        if (rejectSlashO) {
            for (String arg : args) {
                if (arg.toLowerCase(Locale.ROOT).startsWith("/o")) {
                    return true;
                }
            }
        }
        boolean optionsEnded = false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (!optionsEnded && "--".equals(arg)) {
                optionsEnded = true;
                continue;
            }
            if (!optionsEnded && arg.startsWith("--")) {
                int next = inspectSafeSortLongOption(args, i, arg);
                if (next < 0) {
                    return true;
                }
                i = next;
            } else if (!optionsEnded && arg.startsWith("-") && arg.length() > 1) {
                int next = inspectSafeSortShortBundle(args, i, arg);
                if (next < 0) {
                    return true;
                }
                i = next;
            }
        }
        return false;
    }

    private int inspectSafeSortLongOption(List<String> args, int index, String arg) {
        if (SORT_SAFE_LONG_VALUE_FLAGS.contains(arg)) {
            return index + 1 < args.size() ? index + 1 : -1;
        }
        return isAllowedLongFlag(arg, SORT_SAFE_LONG_BOOLEAN_FLAGS, SORT_SAFE_LONG_VALUE_PREFIXES) ? index : -1;
    }

    private static int inspectSafeSortShortBundle(List<String> args, int index, String arg) {
        for (int k = 1; k < arg.length(); k++) {
            char flag = arg.charAt(k);
            if (SORT_SAFE_SHORT_BOOLEAN_FLAGS.contains(flag)) {
                continue;
            }
            if (SORT_SAFE_SHORT_VALUE_FLAGS.contains(flag)) {
                if (k + 1 < arg.length()) {
                    return index;
                }
                return index + 1 < args.size() ? index + 1 : -1;
            }
            return -1;
        }
        return index;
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
            if (!optionsEnded && arg.startsWith("--")) {
                int next = inspectSafeGitLongOption(subcommand, isDiff, args, i, arg);
                if (next < 0) {
                    return true;
                }
                i = next;
                continue;
            }
            if (!optionsEnded && arg.startsWith("-") && arg.length() > 1) {
                int next = inspectSafeGitShortBundle(subcommand, isDiff, args, i, arg);
                if (next < 0) {
                    return true;
                }
                i = next;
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

    private int inspectSafeGitLongOption(String subcommand, boolean isDiff, List<String> args, int index, String arg) {
        if ("--count".equals(arg)) {
            if ("rev-list".equals(subcommand)) {
                return index;
            }
            return !isDiff && index + 1 < args.size() ? index + 1 : -1;
        }
        if (GIT_SAFE_LONG_VALUE_FLAGS.contains(arg)) {
            return !isDiff && index + 1 < args.size() ? index + 1 : -1;
        }
        return isAllowedLongFlag(arg, GIT_SAFE_LONG_BOOLEAN_FLAGS, GIT_SAFE_LONG_VALUE_PREFIXES) ? index : -1;
    }

    private static int inspectSafeGitShortBundle(String subcommand, boolean isDiff, List<String> args, int index, String arg) {
        for (int k = 1; k < arg.length(); k++) {
            char flag = arg.charAt(k);
            if (!GIT_SAFE_SHORT_FLAGS.contains(flag)) {
                return -1;
            }
            if (flag == 'n' && !GIT_BOOLEAN_DASH_N_SUBCOMMANDS.contains(subcommand)) {
                if (isDiff) {
                    return -1;
                }
                if (k + 1 < arg.length()) {
                    return index;
                }
                return index + 1 < args.size() ? index + 1 : -1;
            }
        }
        return index;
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
