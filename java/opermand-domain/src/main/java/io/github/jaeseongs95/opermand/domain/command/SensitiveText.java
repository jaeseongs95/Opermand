package io.github.jaeseongs95.opermand.domain.command;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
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
    private static final int SHORT_OPTION_WINDOW = 32;
    private static final int MAX_EQUALS_SUFFIX_CHECKS = 8;
    private static final Set<String> ETC_SENSITIVE_ENTRIES = Set.of(
        "shadow", "shadow-", "gshadow", "gshadow-", "sudoers", "sudoers.d", "opermand", "opermand.env",
        "master.passwd", "crypttab", "krb5.keytab");
    private static final List<String> PROC_TOP_LEVEL_SENSITIVE = List.of("kcore", "keys", "key-users", "kallsyms");
    private static final Set<String> SENSITIVE_DIR_ALWAYS = Set.of(
        "secrets", "target-secrets", "keyring", ".opermand", "opermand-client",
        ".env", ".gnupg", ".ssh", ".aws", ".docker", ".kube", ".azure", ".password-store");
    private static final Set<String> CONFIG_SENSITIVE_SUBDIRS = Set.of(
        "gcloud", "gh", "sops", "helm", "doctl", "rclone", "op");
    private static final Set<String> SENSITIVE_EXACT_NAMES = Set.of(
        ".netrc", ".npmrc", ".pypirc", ".git-credentials", ".pgpass", ".my.cnf", ".htpasswd", ".s3cfg", ".dockercfg",
        ".vault-token", ".kubeconfig", "kubeconfig",
        "attachment.keys", "daemon.endpoint", "completion-watch.json", "portal.mv.db",
        "credentials.json", "tokens.json", "secrets.yml", "secrets.yaml", "secrets.json", "master.key", "vault.key",
        "shadow", "shadow-", "gshadow", "gshadow-", "sudoers", "sudoers.d",
        "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa", "id_ed25519_sk", "id_ecdsa_sk",
        "authorized_keys", "authorized_keys2");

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

    /**
     * True when an already-tokenized command option value (such as the path attached to {@code -f/etc/shadow} or
     * {@code --files-from=/proc/self/environ}) holds credential material or targets a sensitive path or directory.
     */
    public static boolean isSensitiveOptionValue(String rawValue) {
        if (rawValue == null || rawValue.isEmpty()) {
            return false;
        }
        if (new SensitiveText(rawValue).containsCredential()) {
            return true;
        }
        if (isSensitiveCandidate(stripQuotesAndNormalizeSeparators(rawValue))) {
            return true;
        }
        return rawValue.indexOf('\\') >= 0 && isSensitiveCandidate(unescapePosixWord(rawValue));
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
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\ufeff' || TOKEN_DELIMITERS.indexOf(c) >= 0;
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
        if (isSensitivePathOrAtFile(token)) {
            return true;
        }
        if (hasSensitiveEqualsValue(token)) {
            return true;
        }
        return isSensitiveAttachedShortOption(token);
    }

    private static boolean hasSensitiveEqualsValue(String token) {
        int eq = token.indexOf('=');
        if (eq < 0) {
            return false;
        }
        int checkedSuffixes = 0;
        while (eq >= 0) {
            int valueStart = eq + 1;
            int nextEq = token.indexOf('=', valueStart);
            if (valueStart < token.length()) {
                String segment = nextEq < 0 ? token.substring(valueStart) : token.substring(valueStart, nextEq);
                if (isSensitivePathOrAtFile(segment)) {
                    return true;
                }
                if (nextEq > valueStart && checkedSuffixes < MAX_EQUALS_SUFFIX_CHECKS) {
                    checkedSuffixes++;
                    if (isSensitivePathOrAtFile(token.substring(valueStart))) {
                        return true;
                    }
                }
            }
            eq = nextEq;
        }
        return false;
    }

    private static boolean isSensitivePathOrAtFile(String candidate) {
        if (isSensitivePathOrList(candidate)) {
            return true;
        }
        return (candidate.startsWith("@") || candidate.startsWith("<"))
            && candidate.length() > 1
            && isSensitivePathOrList(candidate.substring(1));
    }

    /**
     * Inspects single-dash short option clusters with attached values (e.g. {@code -f/etc/shadow}, {@code -bfshadow},
     * {@code -4444444444444444fshadow}) in linear time regardless of cluster padding length.
     */
    private static boolean isSensitiveAttachedShortOption(String token) {
        int len = token.length();
        if (len <= 2 || token.charAt(0) != '-' || token.charAt(1) == '-') {
            return false;
        }
        int firstSep = -1;
        for (int i = 1; i < len; i++) {
            if (!isShortOptionChar(token.charAt(i))) {
                firstSep = i;
                break;
            }
        }
        if (firstSep >= 0) {
            if (isSensitivePathOrAtFile(token.substring(firstSep))) {
                return true;
            }
            int winStart = Math.max(1, firstSep - SHORT_OPTION_WINDOW);
            for (int k = winStart; k < firstSep; k++) {
                if (isSensitivePathOrAtFile(token.substring(k))) {
                    return true;
                }
            }
            return false;
        }
        int prefixEnd = Math.min(len - 1, SHORT_OPTION_WINDOW);
        for (int k = 1; k < prefixEnd; k++) {
            if (isSensitivePathOrAtFile(token.substring(k + 1))) {
                return true;
            }
        }
        int tailStart = Math.max(prefixEnd, len - SHORT_OPTION_WINDOW);
        for (int k = tailStart; k < len; k++) {
            if (isSensitivePathOrAtFile(token.substring(k))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isShortOptionChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    private static boolean isSensitivePathOrList(String candidate) {
        if (candidate.isEmpty()) {
            return false;
        }
        if (isSensitiveSingleOrUri(candidate)) {
            return true;
        }
        if (candidate.indexOf('%') >= 0) {
            String decoded = percentDecodeBounded(candidate).replace('\\', '/');
            if (!decoded.equals(candidate) && isSensitivePathOrColonList(decoded)) {
                return true;
            }
        }
        return isSensitiveColonList(candidate);
    }

    private static boolean isSensitivePathOrColonList(String candidate) {
        return isSensitiveSingleOrUri(candidate) || isSensitiveColonList(candidate);
    }

    private static boolean isSensitiveSingleOrUri(String candidate) {
        if (isSensitiveNormalizedPath(collapsePosixPath(candidate), candidate.indexOf('/') >= 0)) {
            return true;
        }
        return hasSensitiveUriPath(candidate);
    }

    private static boolean isSensitiveColonList(String candidate) {
        if (candidate.indexOf(':') < 0) {
            return false;
        }
        return hasSensitiveRawColonPart(candidate) || hasSensitiveUriAwareColonPart(candidate);
    }

    private static boolean hasSensitiveRawColonPart(String candidate) {
        int start = 0;
        while (start < candidate.length()) {
            int colon = candidate.indexOf(':', start);
            int end = colon < 0 ? candidate.length() : colon;
            if (end > start) {
                String part = candidate.substring(start, end);
                if (isSensitiveNormalizedPath(collapsePosixPath(part), part.indexOf('/') >= 0)) {
                    return true;
                }
            }
            if (colon < 0) {
                break;
            }
            start = colon + 1;
        }
        return false;
    }

    private static boolean hasSensitiveUriAwareColonPart(String candidate) {
        if (!candidate.contains("://")) {
            return false;
        }
        int start = 0;
        int len = candidate.length();
        while (start < len) {
            int colon = candidate.indexOf(':', start);
            if (colon > start && candidate.startsWith("://", colon) && isUriScheme(candidate, start, colon)) {
                int pathSlash = candidate.indexOf('/', colon + 3);
                colon = pathSlash >= 0 ? candidate.indexOf(':', pathSlash) : -1;
            }
            int end = colon < 0 ? len : colon;
            if (end > start && hasSensitiveUriPath(candidate.substring(start, end))) {
                return true;
            }
            if (colon < 0) {
                break;
            }
            start = colon + 1;
        }
        return false;
    }

    private static boolean hasSensitiveUriPath(String candidate) {
        int schemeSep = candidate.indexOf("://");
        if (schemeSep > 0 && isUriScheme(candidate, 0, schemeSep)) {
            String rest = candidate.substring(schemeSep + 3);
            if (rest.startsWith("/")) {
                return isSensitiveUriExtractedPath(rest);
            }
            int pathSlash = rest.indexOf('/');
            return pathSlash >= 0 && isSensitiveUriExtractedPath(rest.substring(pathSlash));
        }
        if (candidate.length() > 5 && candidate.regionMatches(true, 0, "file:", 0, 5) && candidate.charAt(5) == '/') {
            return isSensitiveUriExtractedPath(candidate.substring(5));
        }
        return false;
    }

    private static boolean isUriScheme(String text, int schemeStart, int schemeEnd) {
        char first = text.charAt(schemeStart);
        if (!Character.isLetter(first)) {
            return false;
        }
        for (int i = schemeStart + 1; i < schemeEnd; i++) {
            char c = text.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '+' && c != '.' && c != '-') {
                return false;
            }
        }
        return true;
    }

    private static boolean isSensitiveUriExtractedPath(String rawPath) {
        if (isSensitiveNormalizedPath(collapsePosixPath(rawPath), true)) {
            return true;
        }
        int hash = rawPath.indexOf('#');
        String stripped = hash >= 0 ? rawPath.substring(0, hash) : rawPath;
        if (hash >= 0 && isSensitiveNormalizedPath(collapsePosixPath(stripped), true)) {
            return true;
        }
        if (stripped.indexOf('%') >= 0) {
            String decoded = percentDecodeBounded(stripped).replace('\\', '/');
            if (isSensitiveNormalizedPath(collapsePosixPath(decoded), true)) {
                return true;
            }
        }
        return false;
    }

    private static String percentDecodeBounded(String input) {
        String current = input;
        for (int pass = 0; pass < 2; pass++) {
            String next = percentDecodeOnce(current);
            if (next.equals(current)) {
                return current;
            }
            current = next;
        }
        return current;
    }

    private static String percentDecodeOnce(String input) {
        if (input.indexOf('%') < 0) {
            return input;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(input.length());
        int i = 0;
        int len = input.length();
        while (i < len) {
            char c = input.charAt(i);
            if (c == '%' && i + 2 < len) {
                int hi = Character.digit(input.charAt(i + 1), 16);
                int lo = Character.digit(input.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 3;
                    continue;
                }
            }
            if (c < 0x80) {
                out.write(c);
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
            }
            i++;
        }
        return out.toString(StandardCharsets.UTF_8);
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
        if (!segments.isEmpty() && canPopSegment(segments.getLast())) {
            segments.removeLast();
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

    private static boolean isSensitiveNormalizedPath(String normalized, boolean hasSlash) {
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
        String base = segments.getLast();
        return isSensitiveSystemPath(segments, hasSlash)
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

    private static boolean isSensitiveSystemPath(List<String> segments, boolean hasSlash) {
        String first = segments.getFirst();
        if (segments.size() == 1) {
            return hasSlash && ("etc".equals(first) || "proc".equals(first));
        }
        String second = segments.get(1);
        if ("etc".equals(first)) {
            if (ETC_SENSITIVE_ENTRIES.contains(second)) {
                return true;
            }
            if ("ssh".equals(second)) {
                return segments.size() == 2;
            }
            if ("ssl".equals(second) && segments.size() >= 3 && "private".equals(segments.get(2))) {
                return true;
            }
            return "security".equals(second) && segments.size() >= 3 && "opasswd".equals(segments.get(2));
        }
        return "proc".equals(first) && isSensitiveProcPath(segments);
    }

    private static boolean isSensitiveProcPath(List<String> segments) {
        String second = segments.get(1);
        if (PROC_TOP_LEVEL_SENSITIVE.contains(second)) {
            return true;
        }
        return "self".equals(second)
            || "thread-self".equals(second)
            || isAllAsciiDigits(second);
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
            if (SENSITIVE_DIR_ALWAYS.contains(seg)) {
                return true;
            }
            if (".config".equals(seg) && i + 1 < segments.size() && CONFIG_SENSITIVE_SUBDIRS.contains(segments.get(i + 1))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSensitiveFileName(String base) {
        if (base.startsWith(".env") || base.endsWith(".env") || base.contains(".env.")) {
            return true;
        }
        if (SENSITIVE_EXACT_NAMES.contains(base)
            || base.endsWith(".pem")
            || base.endsWith(".key")
            || base.endsWith(".keys")
            || base.endsWith(".tok")
            || base.endsWith(".ppk")
            || base.endsWith(".p12")
            || base.endsWith(".pfx")
            || base.endsWith(".jks")
            || base.endsWith(".keystore")
            || base.endsWith(".kdbx")
            || base.endsWith(".kdb")
            || base.endsWith(".enc")
            || base.endsWith(".mv.db")
            || base.endsWith(".trace.db")
            || isSshHostPrivateKey(base)
            || base.contains("credentials")) {
            return true;
        }
        if (!hasGlobWildcard(base)) {
            return false;
        }
        return base.contains(".env")
            || base.contains(".pem")
            || base.contains(".key")
            || base.contains(".mv.db")
            || base.contains("portal.mv")
            || base.contains("keyring")
            || base.contains("shadow")
            || base.contains("sudoers")
            || base.contains("ssh_host_")
            || base.startsWith(".");
    }

    private static boolean isSshHostPrivateKey(String base) {
        return base.startsWith("ssh_host_") && base.contains("_key") && !base.endsWith(".pub");
    }

    private static boolean hasGlobWildcard(String text) {
        return text.indexOf('*') >= 0 || text.indexOf('?') >= 0 || text.indexOf('[') >= 0;
    }
}
