package io.github.jaeseongs95.opermand.domain.command;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Text that is judged for secrets before it is shown to anyone else (a model evaluator, a log) or auto-approved as read-only: it may hold credential material,
 * or it may name a place where secrets live.
 *
 * <ul>
 *   <li>Credential material: a private key header, a bearer token, or a {@code password}, {@code secret}, {@code token} or {@code api key} assignment. The
 *       normalised reference {@code secret://provider/name} is a public identifier, not a secret, and does not count (a reference followed by a literal
 *       credential does).</li>
 *   <li>A sensitive place: system shadow/sudoers/proc-environ paths, SSH/cloud/container/package credential files, private keys, {@code .env} files, a
 *       {@code secrets} folder, and shell-quoted, backslash-escaped, non-canonical, or glob-wildcard variants of those paths. A caller may <em>mention</em>
 *       such a place in a description; a command that reads it still goes to the owner.</li>
 * </ul>
 */
public record SensitiveText(String value) {

    private static final String SPACE = "[\\s\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]";
    private static final Pattern CREDENTIAL_MATERIAL = Pattern.compile("-----BEGIN|\\bBearer" + SPACE + "|(?:api[_-]?key|password|secret|token)" + SPACE + "*[=:]",
        Pattern.CASE_INSENSITIVE);
    /** The normalised secret reference, ending at the end of the text or at a character that cannot be part of the name (execution-context.mjs:13). */
    private static final Pattern SECRET_REFERENCE = Pattern.compile("secret://[a-z][a-z0-9-]{0,31}/[A-Za-z0-9][A-Za-z0-9_.-]{0,63}(?=$|[\\s\"'`,;)\\]}])");
    private static final Pattern NAME_CHARACTER = Pattern.compile("[A-Za-z0-9_./:-]");

    private static final String TOKEN_DELIMITERS = ";&|()<>,`";
    private static final String DOUBLE_QUOTE_ESCAPABLES = "$`\"\\";
    private static final Set<String> ETC_SENSITIVE_ENTRIES = Set.of(
        "shadow", "shadow-", "gshadow", "gshadow-", "sudoers", "sudoers.d", "opermand", "opermand.env");
    private static final List<String> PROC_TOP_LEVEL_SENSITIVE = List.of("kcore", "keys", "key-users", "kallsyms");
    private static final Set<String> SENSITIVE_EXACT_NAMES = Set.of(
        ".netrc", ".npmrc", ".pypirc", ".git-credentials", "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa", "authorized_keys");

    public SensitiveText {
        Objects.requireNonNull(value, "value");
    }

    /** True when the text holds credential material. A well-formed secret reference alone is not credential material. */
    public boolean containsCredential() {
        Matcher match = CREDENTIAL_MATERIAL.matcher(value);
        while (match.find()) {
            if (isReferencePrefix(match)) {
                continue;
            }
            return true;
        }
        return false;
    }

    /** True when the text holds credential material or names a place where secrets live. */
    public boolean isSensitive() {
        return containsCredential() || containsSensitivePlace();
    }

    /** A match of exactly {@code secret:} that starts a name-free position and continues as a well-formed reference is the reference scheme, not an assignment. */
    private boolean isReferencePrefix(Matcher match) {
        if (!"secret:".equals(match.group())) {
            return false;
        }
        int start = match.start();
        if (start > 0 && NAME_CHARACTER.matcher(value.substring(start - 1, start)).matches()) {
            return false;
        }
        return SECRET_REFERENCE.matcher(value).region(start, value.length()).lookingAt();
    }

    private boolean containsSensitivePlace() {
        int len = value.length();
        int i = 0;
        while (i < len) {
            i = skipSeparators(value, i);
            int start = i;
            i = scanTokenEnd(value, i);
            if (i > start && isSensitiveRawToken(value.substring(start, i))) {
                return true;
            }
        }
        return false;
    }

    private static int skipSeparators(String text, int start) {
        int i = start;
        while (i < text.length() && isTokenSeparator(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private static int scanTokenEnd(String text, int start) {
        int i = start;
        while (i < text.length() && !isTokenSeparator(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private static boolean isTokenSeparator(char c) {
        return Character.isWhitespace(c) || c == '\u00a0' || c == '\ufeff' || TOKEN_DELIMITERS.indexOf(c) >= 0;
    }

    private static boolean isSensitiveRawToken(String raw) {
        if (hasUnquotedGlobWildcard(raw)) {
            return true;
        }
        if (isSensitiveCandidate(stripQuotesAndNormalizeSeparators(raw))) {
            return true;
        }
        return raw.indexOf('\\') >= 0 && isSensitiveCandidate(unescapePosixWord(raw));
    }

    private static boolean hasUnquotedGlobWildcard(String raw) {
        char quote = 0;
        boolean sawGlobInQuote = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            char toggled = nextQuoteState(quote, c);
            if (toggled != quote) {
                quote = toggled;
                if (quote == 0) {
                    sawGlobInQuote = false;
                }
                continue;
            }
            if (c == '\\' && quote != '\'' && i + 1 < raw.length()) {
                char next = raw.charAt(++i);
                if (quote == '"' && DOUBLE_QUOTE_ESCAPABLES.indexOf(next) < 0 && isGlobMeta(next)) {
                    sawGlobInQuote = true;
                }
                continue;
            }
            if (isGlobMeta(c)) {
                if (quote == 0) {
                    return true;
                }
                sawGlobInQuote = true;
            }
        }
        return quote != 0 && sawGlobInQuote;
    }

    private static boolean isGlobMeta(char c) {
        return c == '*' || c == '?' || c == '[' || c == ']';
    }

    private static boolean isSensitiveCandidate(String token) {
        if (token.isEmpty()) {
            return false;
        }
        if (isSensitiveNormalizedPath(collapsePosixPath(token))) {
            return true;
        }
        int eq = token.indexOf('=');
        return eq >= 0 && eq + 1 < token.length() && isSensitiveNormalizedPath(collapsePosixPath(token.substring(eq + 1)));
    }

    /** Strips single and double quotes while turning backslashes into forward slashes so Windows paths stay segmented. */
    private static String stripQuotesAndNormalizeSeparators(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c != '\'' && c != '"') {
                out.append(c == '\\' ? '/' : c);
            }
        }
        return out.toString();
    }

    /** Resolves POSIX shell quoting and backslash-escaped literal characters (e.g. {@code \s\h\a\d\o\w}, {@code .\e\n\v}). */
    private static String unescapePosixWord(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        char quote = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            char toggled = nextQuoteState(quote, c);
            if (toggled != quote) {
                quote = toggled;
                continue;
            }
            if (c == '\\' && quote != '\'' && i + 1 < raw.length()) {
                appendEscapedChar(out, quote, raw.charAt(++i));
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }

    private static char nextQuoteState(char quote, char c) {
        if (c == '\'' && quote != '"') {
            return quote == '\'' ? 0 : '\'';
        }
        if (c == '"' && quote != '\'') {
            return quote == '"' ? 0 : '"';
        }
        return quote;
    }

    private static void appendEscapedChar(StringBuilder out, char quote, char next) {
        if (quote == '"' && DOUBLE_QUOTE_ESCAPABLES.indexOf(next) < 0) {
            out.append('\\');
        }
        out.append(next);
    }

    /** Collapses repeated {@code /}, {@code /./}, and simple {@code dir/../} segments in linear time. */
    private static String collapsePosixPath(String path) {
        if (path.indexOf('/') < 0) {
            return path;
        }
        boolean absolute = path.startsWith("/");
        List<String> segments = new ArrayList<>();
        int i = 0;
        while (i < path.length()) {
            int slash = path.indexOf('/', i);
            String seg = slash < 0 ? path.substring(i) : path.substring(i, slash);
            applySegment(segments, seg, absolute);
            if (slash < 0) {
                break;
            }
            i = slash + 1;
        }
        if (segments.isEmpty()) {
            return absolute ? "/" : ".";
        }
        String joined = String.join("/", segments);
        return absolute ? "/" + joined : joined;
    }

    private static void applySegment(List<String> segments, String seg, boolean absolute) {
        if (seg.isEmpty() || ".".equals(seg)) {
            return;
        }
        if (!"..".equals(seg)) {
            segments.add(seg);
            return;
        }
        if (!segments.isEmpty() && canPopSegment(segments.get(segments.size() - 1))) {
            segments.remove(segments.size() - 1);
        } else if (!absolute) {
            segments.add("..");
        }
    }

    private static boolean canPopSegment(String segment) {
        if ("..".equals(segment) || "~".equals(segment)) {
            return false;
        }
        return !(segment.length() == 2 && Character.isLetter(segment.charAt(0)) && segment.charAt(1) == ':');
    }

    private static boolean isSensitiveNormalizedPath(String normalized) {
        String lower = normalized.toLowerCase(Locale.ROOT);
        boolean absolute = lower.startsWith("/");
        List<String> segments = splitSegments(lower);
        if (segments.isEmpty()) {
            return false;
        }
        if (segments.contains("..")) {
            return true;
        }
        // Fail closed on glob metacharacters in path-like or dotfile tokens so wildcard paths cannot evade static path checks.
        if (hasGlobWildcard(lower) && (absolute || lower.indexOf('/') >= 0 || lower.startsWith("~") || lower.startsWith("."))) {
            return true;
        }
        String base = segments.get(segments.size() - 1);
        return isSensitiveSystemPath(segments)
            || isSensitiveDirectoryPath(segments)
            || isSensitiveFileName(base);
    }

    private static List<String> splitSegments(String path) {
        List<String> segments = new ArrayList<>();
        int i = 0;
        while (i < path.length()) {
            int slash = path.indexOf('/', i);
            int end = slash < 0 ? path.length() : slash;
            if (end > i) {
                segments.add(path.substring(i, end));
            }
            i = slash < 0 ? path.length() : slash + 1;
        }
        return segments;
    }

    private static boolean isSensitiveSystemPath(List<String> segments) {
        if (segments.size() < 2) {
            return false;
        }
        String first = segments.get(0);
        String second = segments.get(1);
        if ("etc".equals(first) && ETC_SENSITIVE_ENTRIES.contains(second)) {
            return true;
        }
        return "proc".equals(first) && isSensitiveProcPath(segments);
    }

    private static boolean isSensitiveProcPath(List<String> segments) {
        String second = segments.get(1);
        if (PROC_TOP_LEVEL_SENSITIVE.contains(second)) {
            return true;
        }
        if (segments.size() >= 3) {
            return "self".equals(second)
                || "thread-self".equals(second)
                || isAllAsciiDigits(second);
        }
        return false;
    }

    private static boolean isAllAsciiDigits(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean isSensitiveDirectoryPath(List<String> segments) {
        for (int i = 0; i < segments.size(); i++) {
            String seg = segments.get(i);
            if ("secrets".equals(seg) || ".env".equals(seg)) {
                return true;
            }
            if (i + 1 < segments.size() && isSensitiveChildOfDirectory(seg, segments.get(i + 1))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSensitiveChildOfDirectory(String dir, String child) {
        return switch (dir) {
            case ".ssh" -> child.startsWith("id_") || "authorized_keys".equals(child) || "authorized_keys2".equals(child);
            case ".aws" -> "credentials".equals(child);
            case ".docker" -> "config.json".equals(child);
            case ".kube" -> "config".equals(child);
            default -> false;
        };
    }

    private static boolean isSensitiveFileName(String base) {
        if (base.startsWith(".env") || base.endsWith(".env") || base.contains(".env.")) {
            return true;
        }
        if (SENSITIVE_EXACT_NAMES.contains(base) || base.endsWith(".pem") || base.endsWith(".key") || base.contains("credentials")) {
            return true;
        }
        if (!hasGlobWildcard(base)) {
            return false;
        }
        return base.contains(".env")
            || base.contains(".pem")
            || base.contains(".key")
            || base.contains("shadow")
            || base.startsWith(".");
    }

    private static boolean hasGlobWildcard(String text) {
        return text.indexOf('*') >= 0 || text.indexOf('?') >= 0 || text.indexOf('[') >= 0;
    }
}
