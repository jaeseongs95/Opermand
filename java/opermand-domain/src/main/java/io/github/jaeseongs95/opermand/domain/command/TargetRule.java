package io.github.jaeseongs95.opermand.domain.command;

import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetConnection;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What the owner allowed for one target: which command names run without asking, which are never run, and the switches for sudo, file transfer, source code and the
 * test server (command-policy.mjs:43-71). A rule belongs to one target, its connection identity ({@link TargetConnection}), write profile and operating system (
 * ); a rule written for another machine, account, authentication method, write profile or operating system does not apply.
 *
 * <p>A switch that 2.x left out of a stored rule is {@link Toggle#OFF}; the rule never has an "unknown" switch.
 */
public record TargetRule(TargetId targetId, TargetConnection targetConnection, ProfileAlias profile, TargetOs os, CommandNames commands, CommandNames deniedCommands,
                         Toggle automaticUploads, Toggle automaticDownloads, Toggle automaticSudo, Toggle testServer, SourceContract sourceExecutionContract) {

    private static final String SUDO = "sudo";
    private static final List<String> WINDOWS_EXECUTABLE_EXTENSIONS = List.of(".exe", ".com", ".cmd", ".bat", ".ps1");
    /** What splits a command line into the words a denied name is looked for in (command-policy.mjs:98): everything that cannot be part of a program name. */
    private static final Pattern NOT_A_NAME_CHARACTER = Pattern.compile("[^A-Za-z0-9_.+-]+");
    private static final Pattern NOT_A_GLOB_NAME_CHARACTER = Pattern.compile("[^A-Za-z0-9_.+*-]+");
    private static final Pattern POSIX_OBFUSCATION = Pattern.compile("['\"\\\\]+");
    private static final Pattern POSIX_LINE_CONT = Pattern.compile("\\\\\\r?\\n");
    private static final Pattern WINDOWS_LINE_CONT = Pattern.compile("\\^\\r?\\n");
    private static final Pattern WINDOWS_ESCAPE = Pattern.compile("[`^]+");
    private static final Pattern WINDOWS_CONCAT = Pattern.compile("['\"\\u2018-\\u201e]\\s*+(?:\\)\\s*+)*+\\+\\s*+(?:\\(\\s*+)*+['\"\\u2018-\\u201e]");
    private static final Pattern WINDOWS_QUOTES = Pattern.compile("['\"\\u2018-\\u201e]+");
    private static final Pattern PATH_SEPARATOR = Pattern.compile("[\\\\/]");

    public TargetRule {
        Objects.requireNonNull(targetId, "targetId");
        Objects.requireNonNull(targetConnection, "targetConnection");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(os, "os");
        Objects.requireNonNull(commands, "commands");
        Objects.requireNonNull(deniedCommands, "deniedCommands");
        Objects.requireNonNull(automaticUploads, "automaticUploads");
        Objects.requireNonNull(automaticDownloads, "automaticDownloads");
        Objects.requireNonNull(automaticSudo, "automaticSudo");
        Objects.requireNonNull(testServer, "testServer");
        Objects.requireNonNull(sourceExecutionContract, "sourceExecutionContract");
        requireNamesOfPlatform(commands, os);
        requireNamesOfPlatform(deniedCommands, os);
    }

    private static void requireNamesOfPlatform(CommandNames names, TargetOs os) {
        for (PolicyName name : names.names()) {
            boolean windowsName = name instanceof WindowsPolicyName;
            if (windowsName != (os == TargetOs.WINDOWS)) {
                throw new IllegalArgumentException("A rule for a " + os.wire() + " target lists " + os.wire() + " command names only: " + name.text());
            }
        }
    }

    /**
     * True when a denied name is among the names the grammar found in the command, or is one of the words of the command text. The second part is a
     * conservative scan that catches what a grammar does not know (a name inside an argument, a path, a quoted string): {@code sudo /bin/rm /tmp/x} is denied by a
     * rule that denies {@code rm} (command-policy.mjs:98).
     */
    public boolean denies(CommandLineAnalysis analysis, CommandText command) {
        return deniesWords(analysis, command.value());
    }

    /**
     * The same judgment for text that is not a command line but is run with one, such as the source and the arguments of a submitted program
     * (command-automation.mjs:25 {@code sourceDenied}).
     */
    public boolean deniesWords(CommandLineAnalysis analysis, String text) {
        if (deniedCommands.isEmpty()) {
            return false;
        }
        if (os == TargetOs.WINDOWS) {
            return deniesWindowsWords(analysis, text);
        }
        Set<String> words = new HashSet<>(List.of(NOT_A_NAME_CHARACTER.split(text)));
        String continued = POSIX_LINE_CONT.matcher(text).replaceAll("");
        if (!continued.equals(text)) {
            words.addAll(List.of(NOT_A_NAME_CHARACTER.split(continued)));
        }
        String stripped = POSIX_OBFUSCATION.matcher(continued).replaceAll("");
        words.addAll(List.of(NOT_A_NAME_CHARACTER.split(stripped)));
        if (continued.indexOf('$') >= 0 || continued.indexOf('\\') >= 0) {
            addPosixUnescapedLineWords(continued, words);
        }
        if (continued.indexOf('{') >= 0 && continued.indexOf('}') >= 0) {
            addBraceExpandedWords(continued, words);
        }
        words.addAll(analysis.names());
        return deniedCommands.keys().stream().anyMatch(words::contains);
    }

    private void addPosixUnescapedLineWords(String text, Set<String> words) {
        String uncommented = stripPosixCommentsMultiline(text);
        if (uncommented.isEmpty()) {
            return;
        }
        String unescaped = SensitiveText.unescapePosixWord(uncommented);
        words.addAll(List.of(NOT_A_NAME_CHARACTER.split(unescaped)));
        words.addAll(List.of(NOT_A_NAME_CHARACTER.split(POSIX_OBFUSCATION.matcher(unescaped).replaceAll(""))));
        if (unescaped.indexOf('{') >= 0 && unescaped.indexOf('}') >= 0) {
            addBraceExpandedWords(unescaped, words);
        }
    }

    private static String stripPosixCommentsMultiline(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean inSingle = false;
        boolean inAnsiC = false;
        boolean inDouble = false;
        boolean escaped = false;
        boolean lineStartOrSpace = true;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (escaped) {
                out.append(c);
                escaped = false;
                continue;
            }
            if (inAnsiC) {
                out.append(c);
                if (c == '\\') {
                    escaped = true;
                } else if (c == '\'') {
                    inAnsiC = false;
                }
                continue;
            }
            if (inSingle) {
                out.append(c);
                if (c == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                out.append(c);
                if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (c == '\\') {
                out.append(c);
                escaped = true;
                lineStartOrSpace = false;
                continue;
            }
            if (c == '$' && i + 1 < len && text.charAt(i + 1) == '\'') {
                out.append("$'");
                inAnsiC = true;
                i++;
                lineStartOrSpace = false;
                continue;
            }
            if (c == '\'') {
                out.append(c);
                inSingle = true;
                lineStartOrSpace = false;
                continue;
            }
            if (c == '"') {
                out.append(c);
                inDouble = true;
                lineStartOrSpace = false;
                continue;
            }
            if (c == '#' && lineStartOrSpace) {
                while (i < len && text.charAt(i) != '\n') {
                    i++;
                }
                if (i < len) {
                    out.append('\n');
                }
                continue;
            }
            out.append(c);
            lineStartOrSpace = Character.isWhitespace(c);
        }
        return out.toString();
    }

    private void addBraceExpandedWords(String text, Set<String> words) {
        int len = text.length();
        int i = 0;
        while (i < len) {
            while (i < len && isBraceTokenBreak(text.charAt(i))) {
                i++;
            }
            int start = i;
            boolean inSingle = false;
            boolean inAnsiC = false;
            boolean inDouble = false;
            boolean escaped = false;
            while (i < len) {
                char c = text.charAt(i);
                if (escaped) {
                    escaped = false;
                    i++;
                    continue;
                }
                if (inAnsiC) {
                    if (c == '\\') {
                        escaped = true;
                    } else if (c == '\'') {
                        inAnsiC = false;
                    }
                    i++;
                    continue;
                }
                if (inSingle) {
                    if (c == '\'') {
                        inSingle = false;
                    }
                    i++;
                    continue;
                }
                if (inDouble) {
                    if (c == '\\') {
                        escaped = true;
                    } else if (c == '"') {
                        inDouble = false;
                    }
                    i++;
                    continue;
                }
                if (c == '\\') {
                    escaped = true;
                    i++;
                    continue;
                }
                if (c == '$' && i + 1 < len && text.charAt(i + 1) == '\'') {
                    inAnsiC = true;
                    i += 2;
                    continue;
                }
                if (c == '\'') {
                    inSingle = true;
                    i++;
                    continue;
                }
                if (c == '"') {
                    inDouble = true;
                    i++;
                    continue;
                }
                if (isBraceTokenBreak(c)) {
                    break;
                }
                i++;
            }
            if (i > start) {
                String token = text.substring(start, i);
                if (token.indexOf('{') >= 0 && token.indexOf('}') >= 0) {
                    SensitiveText.BraceExpansionResult expanded = SensitiveText.expandBracesBounded(token);
                    for (String form : expanded.forms()) {
                        words.addAll(List.of(NOT_A_NAME_CHARACTER.split(form)));
                        words.addAll(List.of(NOT_A_NAME_CHARACTER.split(POSIX_OBFUSCATION.matcher(form).replaceAll(""))));
                    }
                    if (expanded.truncated()) {
                        String glob = POSIX_OBFUSCATION.matcher(SensitiveText.replaceBraceGroupsWithWildcard(token)).replaceAll("");
                        for (String segment : NOT_A_GLOB_NAME_CHARACTER.split(glob)) {
                            if (segment.isEmpty()) {
                                continue;
                            }
                            for (String deniedKey : deniedCommands.keys()) {
                                if (SensitiveText.matchesSimpleGlob(segment, deniedKey)) {
                                    words.add(deniedKey);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private static boolean isBraceTokenBreak(char c) {
        return Character.isWhitespace(c) || c == ';' || c == '|' || c == '&';
    }

    private boolean deniesWindowsWords(CommandLineAnalysis analysis, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        String lineJoined = WINDOWS_LINE_CONT.matcher(lower).replaceAll("");
        String noEscapes = WINDOWS_ESCAPE.matcher(lineJoined).replaceAll("");
        String concatJoined = WINDOWS_CONCAT.matcher(noEscapes).replaceAll("");
        String deobfuscated = WINDOWS_QUOTES.matcher(concatJoined).replaceAll("");
        Set<String> words = new HashSet<>();
        words.addAll(List.of(NOT_A_NAME_CHARACTER.split(lower)));
        words.addAll(List.of(NOT_A_NAME_CHARACTER.split(deobfuscated)));
        for (String analyzed : analysis.names()) {
            words.add(analyzed.toLowerCase(Locale.ROOT));
        }
        String lowerNormalized = collapsePathSeparators(lower);
        String deobfuscatedNormalized = collapsePathSeparators(deobfuscated);
        for (String key : deniedCommands.keys()) {
            String lowerKey = key.toLowerCase(Locale.ROOT);
            if (matchesWindowsDeniedKey(lowerKey, words, lowerNormalized, deobfuscatedNormalized)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesWindowsDeniedKey(String lowerKey, Set<String> words, String lowerNormalized, String deobfuscatedNormalized) {
        String keyStem = stripWindowsExecutableExtension(lowerKey);
        if (matchesWindowsCandidate(lowerKey, words, lowerNormalized, deobfuscatedNormalized)
            || (!keyStem.equals(lowerKey) && matchesWindowsCandidate(keyStem, words, lowerNormalized, deobfuscatedNormalized))) {
            return true;
        }
        String[] segments = PATH_SEPARATOR.split(lowerKey);
        String basename = segments[segments.length - 1];
        if (basename.equals(lowerKey)) {
            return false;
        }
        String baseStem = stripWindowsExecutableExtension(basename);
        return matchesWindowsCandidate(basename, words, lowerNormalized, deobfuscatedNormalized)
            || (!baseStem.equals(basename) && matchesWindowsCandidate(baseStem, words, lowerNormalized, deobfuscatedNormalized));
    }

    private static boolean matchesWindowsCandidate(String candidate, Set<String> words, String lowerNormalized, String deobfuscatedNormalized) {
        if (words.contains(candidate)) {
            return true;
        }
        if (candidate.indexOf(' ') >= 0 || candidate.indexOf('\\') >= 0) {
            return containsAtWordBoundary(lowerNormalized, candidate) || containsAtWordBoundary(deobfuscatedNormalized, candidate);
        }
        return false;
    }

    private static String stripWindowsExecutableExtension(String lower) {
        for (String ext : WINDOWS_EXECUTABLE_EXTENSIONS) {
            if (lower.endsWith(ext) && lower.length() > ext.length()) {
                return lower.substring(0, lower.length() - ext.length());
            }
        }
        return lower;
    }

    private static String collapsePathSeparators(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean prevSep = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '/' || c == '\\') {
                if (!prevSep) {
                    out.append('\\');
                    prevSep = true;
                }
            } else {
                out.append(c);
                prevSep = false;
            }
        }
        return out.toString();
    }

    private static boolean containsAtWordBoundary(String haystack, String needle) {
        int from = 0;
        int needleLen = needle.length();
        int hayLen = haystack.length();
        while (from <= hayLen - needleLen) {
            int pos = haystack.indexOf(needle, from);
            if (pos < 0) {
                return false;
            }
            boolean leftOk = pos == 0 || isNotLowerNameCharacter(haystack.charAt(pos - 1));
            boolean rightOk = pos + needleLen == hayLen || isNotLowerNameCharacter(haystack.charAt(pos + needleLen));
            if (leftOk && rightOk) {
                return true;
            }
            from = pos + 1;
        }
        return false;
    }

    private static boolean isNotLowerNameCharacter(char c) {
        return !((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '+' || c == '-');
    }

    /**
     * True when every name of the command is approved by the owner: the grammar is certain of all names, and each is listed (for {@code sudo}: the
     * {@code automaticSudo} switch is on). The command line may still need the full evaluation; this only answers the name match (command-automation.mjs:141).
     */
    public boolean approves(CommandLineAnalysis analysis) {
        if (!analysis.isComplete()) {
            return false;
        }
        for (String name : analysis.names()) {
            boolean approved = os == TargetOs.LINUX && SUDO.equals(name) ? automaticSudo.isOn() : commands.containsKey(name);
            if (!approved) {
                return false;
            }
        }
        return true;
    }

    /**
     * The names that count as pre-approved for the evaluator and for the statement of explicit approval: on a POSIX target the listed names without
     * {@code sudo}, plus {@code sudo} only when its switch is on; on Windows all listed names (command-automation.mjs:35).
     */
    public List<PolicyName> preapprovedNames() {
        List<PolicyName> approved = new ArrayList<>();
        for (PolicyName name : commands.names()) {
            if (os == TargetOs.LINUX && SUDO.equals(name.key())) {
                continue;
            }
            approved.add(name);
        }
        if (os == TargetOs.LINUX && automaticSudo.isOn()) {
            approved.add(new LinuxPolicyName(SUDO));
        }
        return List.copyOf(approved);
    }

    /** True when this rule matches the given target, connection identity, write profile and operating system. */
    public boolean appliesTo(TargetId target, TargetConnection connection, ProfileAlias writeProfile, TargetOs targetOs) {
        return targetId.equals(target) && targetConnection.equals(connection) && profile.equals(writeProfile) && os == targetOs;
    }
}
