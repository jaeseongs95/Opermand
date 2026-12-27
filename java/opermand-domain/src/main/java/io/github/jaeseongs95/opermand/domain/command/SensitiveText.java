package io.github.jaeseongs95.opermand.domain.command;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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
 *       normalized reference {@code secret://provider/name} is a public identifier, not a secret, and does not count (a reference followed by a literal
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
    /** The normalized secret reference, ending at the end of the text or at a character that cannot be part of the name (execution-context.mjs:13). */
    private static final Pattern SECRET_REFERENCE = Pattern.compile("secret://[a-z][a-z0-9-]{0,31}/[A-Za-z0-9][A-Za-z0-9_.-]{0,63}(?=$|[\\s\"'`,;)\\]}])");
    private static final Pattern NAME_CHARACTER = Pattern.compile("[A-Za-z0-9_./:-]");

    private static final String TOKEN_DELIMITERS = ";&|()<>,`";
    private static final String DOUBLE_QUOTE_ESCAPABLES = "$`\"\\";
    private static final char ANSI_C_QUOTE = 1;
    private static final int SHORT_OPTION_WINDOW = 32;
    private static final int MAX_PERCENT_DECODE_PASSES = 64;
    private static final int MAX_PERCENT_DECODE_WORK = 1_000_000;
    private static final int MAX_BRACE_EXPANSIONS = 64;
    private static final int MAX_BRACE_DEPTH = 4;
    private static final int MAX_BRACE_TOTAL_CHARS = 65_536;
    private static final Pattern NUMERIC_SEQUENCE = Pattern.compile("(-?[0-9]{1,9})\\.\\.(-?[0-9]{1,9})(?:\\.\\.(-?[0-9]{1,9}))?");
    private static final Pattern ALPHA_SEQUENCE = Pattern.compile("([A-Za-z])\\.\\.([A-Za-z])(?:\\.\\.(-?[0-9]{1,9}))?");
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
        if (containsCredentialWithVariants(value)) {
            return true;
        }
        if (value.indexOf('%') >= 0) {
            String decoded = percentDecodeBounded(value);
            return !decoded.equals(value) && containsCredentialWithVariants(decoded);
        }
        return false;
    }

    /** True when the text holds credential material or names a place where secrets live. */
    public boolean isSensitive() {
        if (containsCredentialWithVariants(value) || containsSensitivePlaceWithVariants(value)) {
            return true;
        }
        if (value.indexOf('%') >= 0) {
            String decoded = percentDecodeBounded(value);
            return !decoded.equals(value)
                && (containsCredentialWithVariants(decoded) || containsSensitivePlaceWithVariants(decoded));
        }
        return false;
    }

    /**
     * True when an already-tokenized command option value (such as the path attached to {@code -f/etc/shadow} or
     * {@code --files-from=/proc/self/environ}) holds credential material or targets a sensitive path or directory.
     */
    public static boolean isSensitiveOptionValue(String rawValue) {
        if (rawValue == null || rawValue.isEmpty()) {
            return false;
        }
        if (containsCredentialWithVariants(rawValue) || isSensitiveOptionFormsWithVariants(rawValue)) {
            return true;
        }
        if (rawValue.indexOf('%') >= 0) {
            String decoded = percentDecodeBounded(rawValue);
            return !decoded.equals(rawValue)
                && (containsCredentialWithVariants(decoded) || isSensitiveOptionFormsWithVariants(decoded));
        }
        return false;
    }

    private static boolean containsCredentialWithVariants(String text) {
        if (containsCredentialWithHidden(text)) {
            return true;
        }
        String joined = stripLineContinuations(text);
        if (!joined.equals(text) && containsCredentialWithHidden(joined)) {
            return true;
        }
        if (!Normalizer.isNormalized(text, Normalizer.Form.NFKC)) {
            String nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC);
            if (!nfkc.equals(text)) {
                if (containsCredentialWithHidden(nfkc)) {
                    return true;
                }
                String nfkcJoined = stripLineContinuations(nfkc);
                if (!nfkcJoined.equals(nfkc) && containsCredentialWithHidden(nfkcJoined)) {
                    return true;
                }
            }
            if (!joined.equals(text)) {
                String joinedNfkc = Normalizer.normalize(joined, Normalizer.Form.NFKC);
                return !joinedNfkc.equals(joined) && containsCredentialWithHidden(joinedNfkc);
            }
        }
        return false;
    }

    private static boolean containsSensitivePlaceWithVariants(String text) {
        if (containsSensitivePlaceWithHidden(text)) {
            return true;
        }
        String joined = stripLineContinuations(text);
        if (!joined.equals(text) && containsSensitivePlaceWithHidden(joined)) {
            return true;
        }
        if (!Normalizer.isNormalized(text, Normalizer.Form.NFKC)) {
            String nfkc = nfkcWithoutSyntheticGlobs(text);
            if (!nfkc.equals(text)) {
                if (containsSensitivePlaceWithHidden(nfkc)) {
                    return true;
                }
                String nfkcJoined = stripLineContinuations(nfkc);
                if (!nfkcJoined.equals(nfkc) && containsSensitivePlaceWithHidden(nfkcJoined)) {
                    return true;
                }
            }
            if (!joined.equals(text)) {
                String joinedNfkc = nfkcWithoutSyntheticGlobs(joined);
                return !joinedNfkc.equals(joined) && containsSensitivePlaceWithHidden(joinedNfkc);
            }
        }
        return false;
    }

    private static boolean isSensitiveOptionFormsWithVariants(String text) {
        if (isSensitiveOptionFormsWithHidden(text)) {
            return true;
        }
        String joined = stripLineContinuations(text);
        if (!joined.equals(text) && isSensitiveOptionFormsWithHidden(joined)) {
            return true;
        }
        if (!Normalizer.isNormalized(text, Normalizer.Form.NFKC)) {
            String nfkc = nfkcWithoutSyntheticGlobs(text);
            if (!nfkc.equals(text)) {
                if (isSensitiveOptionFormsWithHidden(nfkc)) {
                    return true;
                }
                String nfkcJoined = stripLineContinuations(nfkc);
                if (!nfkcJoined.equals(nfkc) && isSensitiveOptionFormsWithHidden(nfkcJoined)) {
                    return true;
                }
            }
            if (!joined.equals(text)) {
                String joinedNfkc = nfkcWithoutSyntheticGlobs(joined);
                return !joinedNfkc.equals(joined) && isSensitiveOptionFormsWithHidden(joinedNfkc);
            }
        }
        return false;
    }

    private static String nfkcWithoutSyntheticGlobs(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int len = text.length();
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp < 0x80) {
                out.append((char) cp);
                continue;
            }
            String folded = Normalizer.normalize(new String(Character.toChars(cp)), Normalizer.Form.NFKC);
            if (hasGlobWildcard(folded)) {
                out.appendCodePoint(cp);
            } else {
                out.append(folded);
            }
        }
        return out.toString();
    }

    private static String stripLineContinuations(String text) {
        if (text.indexOf('\\') < 0 || text.indexOf('\n') < 0) {
            return text;
        }
        StringBuilder out = null;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            if (text.charAt(i) == '\\' && i + 1 < len) {
                if (text.charAt(i + 1) == '\n') {
                    if (out == null) {
                        out = new StringBuilder(len);
                        out.append(text, 0, i);
                    }
                    i++;
                    continue;
                }
                if (text.charAt(i + 1) == '\r' && i + 2 < len && text.charAt(i + 2) == '\n') {
                    if (out == null) {
                        out = new StringBuilder(len);
                        out.append(text, 0, i);
                    }
                    i += 2;
                    continue;
                }
            }
            if (out != null) {
                out.append(text.charAt(i));
            }
        }
        return out == null ? text : out.toString();
    }

    private static boolean containsCredentialWithHidden(String text) {
        if (containsCredentialRaw(text)) {
            return true;
        }
        if (hasNonLayoutHidden(text)) {
            return containsCredentialRaw(removeNonLayoutHidden(text))
                || containsCredentialRaw(replaceNonLayoutHiddenWithSpace(text));
        }
        return false;
    }

    private static boolean containsSensitivePlaceWithHidden(String text) {
        if (containsSensitivePlaceRaw(text)) {
            return true;
        }
        if (hasNonLayoutHidden(text)) {
            return containsSensitivePlaceRaw(removeNonLayoutHidden(text))
                || containsSensitivePlaceRaw(replaceNonLayoutHiddenWithSpace(text));
        }
        return false;
    }

    private static boolean isSensitiveOptionFormsWithHidden(String text) {
        if (containsSensitiveOptionTokenRaw(text)) {
            return true;
        }
        if (hasNonLayoutHidden(text)) {
            return containsSensitiveOptionTokenRaw(removeNonLayoutHidden(text))
                || containsSensitiveOptionTokenRaw(replaceNonLayoutHiddenWithSpace(text));
        }
        return false;
    }

    private static boolean containsSensitiveOptionTokenRaw(String text) {
        if (isSensitiveTokenFormsWithBraces(text)) {
            return true;
        }
        int len = text.length();
        int i = 0;
        while (i < len) {
            i = skipSeparators(text, i);
            int start = i;
            i = scanTokenEnd(text, i);
            if (i > start && (start > 0 || i < len) && isSensitiveTokenFormsWithBraces(text.substring(start, i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsCredentialRaw(String text) {
        Matcher match = CREDENTIAL_MATERIAL.matcher(text);
        while (match.find()) {
            if (isReferencePrefix(match, text)) {
                continue;
            }
            return true;
        }
        return false;
    }

    /** A match of exactly {@code secret:} that starts a name-free position and continues as a well-formed reference is the reference scheme, not an assignment. */
    private static boolean isReferencePrefix(Matcher match, String text) {
        if (!"secret:".equals(match.group())) {
            return false;
        }
        int start = match.start();
        if (start > 0 && NAME_CHARACTER.matcher(text.substring(start - 1, start)).matches()) {
            return false;
        }
        return SECRET_REFERENCE.matcher(text).region(start, text.length()).lookingAt();
    }

    private static boolean containsSensitivePlaceRaw(String text) {
        int len = text.length();
        int i = 0;
        while (i < len) {
            i = skipSeparators(text, i);
            int start = i;
            i = scanTokenEnd(text, i);
            if (i > start && isSensitiveRawToken(text.substring(start, i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNonLayoutHidden(String text) {
        int len = text.length();
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            if (isNonLayoutHidden(text, i, cp)) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    private static String removeNonLayoutHidden(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int len = text.length();
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            if (!isNonLayoutHidden(text, i, cp)) {
                out.appendCodePoint(cp);
            }
            i += Character.charCount(cp);
        }
        return out.toString();
    }

    private static String replaceNonLayoutHiddenWithSpace(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int len = text.length();
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            if (isNonLayoutHidden(text, i, cp)) {
                out.append(' ');
            } else {
                out.appendCodePoint(cp);
            }
            i += Character.charCount(cp);
        }
        return out.toString();
    }

    private static boolean isNonLayoutHidden(String text, int index, int cp) {
        if (cp == '\t' || cp == '\n') {
            return false;
        }
        if (cp == '\r' && index + 1 < text.length() && text.charAt(index + 1) == '\n') {
            return false;
        }
        return Utf8Text.isHiddenCodePoint(cp);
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
        int braceDepth = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length() && text.charAt(i + 1) != '\n' && text.charAt(i + 1) != '\r') {
                i += 2;
                continue;
            }
            if (c == '{') {
                braceDepth++;
                i++;
                continue;
            }
            if (c == '}' && braceDepth > 0) {
                braceDepth--;
                i++;
                continue;
            }
            if (c == ',' && braceDepth > 0) {
                i++;
                continue;
            }
            if (isTokenSeparator(c)) {
                break;
            }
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
        return isSensitiveTokenFormsWithBraces(raw);
    }

    record BraceExpansionResult(List<String> forms, boolean truncated) {
    }

    private static boolean isSensitiveTokenFormsWithBraces(String raw) {
        if (isSensitiveTokenForms(raw)) {
            return true;
        }
        if (raw.indexOf('{') < 0 || raw.indexOf('}') < 0) {
            return false;
        }
        BraceExpansionResult expanded = expandBracesBounded(raw);
        for (String form : expanded.forms()) {
            if (!form.equals(raw) && isSensitiveTokenForms(form)) {
                return true;
            }
        }
        if (expanded.truncated()) {
            String globbed = replaceBraceGroupsWithWildcard(raw);
            if (!globbed.equals(raw) && isSensitiveTokenForms(globbed)) {
                return true;
            }
            return isSensitiveTruncatedBraceGlob(globbed);
        }
        return false;
    }

    private static boolean isSensitiveTruncatedBraceGlob(String globbed) {
        if (globbed.indexOf('*') < 0) {
            return false;
        }
        String normalized = stripQuotesAndNormalizeSeparators(globbed).toLowerCase(Locale.ROOT);
        if (matchesAnySensitiveGlobCandidate(normalized)) {
            return true;
        }
        int start = 0;
        for (int i = 0; i <= normalized.length(); i++) {
            if (i == normalized.length() || normalized.charAt(i) == ':' || normalized.charAt(i) == '=' || normalized.charAt(i) == '@' || normalized.charAt(i) == '/') {
                if (i > start && matchesAnySensitiveGlobCandidate(normalized.substring(start, i))) {
                    return true;
                }
                start = i + 1;
            }
        }
        return false;
    }

    private static boolean matchesAnySensitiveGlobCandidate(String candidate) {
        if (candidate.isEmpty() || candidate.indexOf('*') < 0) {
            return false;
        }
        String compact = collapseConsecutiveStars(candidate);
        int fixedChars = countNonWildcardChars(compact);
        return matchesAnyGlobTarget(compact, fixedChars, SENSITIVE_EXACT_NAMES)
            || matchesAnyGlobTarget(compact, fixedChars, SENSITIVE_DIR_ALWAYS)
            || matchesAnyGlobTarget(compact, fixedChars, ETC_SENSITIVE_ENTRIES)
            || matchesAnyGlobTarget(compact, fixedChars, SENSITIVE_GLOB_SAMPLES);
    }

    private static boolean matchesAnyGlobTarget(String compact, int fixedChars, java.util.Collection<String> targets) {
        for (String target : targets) {
            if (fixedChars <= target.length() && matchesSimpleGlob(compact, target)) {
                return true;
            }
        }
        return false;
    }

    private static final List<String> SENSITIVE_GLOB_SAMPLES = List.of(
        ".env", "app.env", ".env.local", "a.pem", "a.key", "a.keys", "a.tok", "a.ppk",
        "a.p12", "a.pfx", "a.jks", "a.keystore", "a.kdbx", "a.kdb", "a.enc", "a.mv.db",
        "a.trace.db", "ssh_host_rsa_key", "credentials"
    );

    private static String collapseConsecutiveStars(String pattern) {
        StringBuilder out = new StringBuilder(pattern.length());
        boolean prevStar = false;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                if (!prevStar) {
                    out.append('*');
                    prevStar = true;
                }
            } else {
                out.append(c);
                prevStar = false;
            }
        }
        return out.toString();
    }

    private static int countNonWildcardChars(String pattern) {
        int count = 0;
        for (int i = 0; i < pattern.length(); i++) {
            if (pattern.charAt(i) != '*') {
                count++;
            }
        }
        return count;
    }

    static boolean matchesSimpleGlob(String pattern, String target) {
        int p = 0;
        int t = 0;
        int star = -1;
        int match = 0;
        while (t < target.length()) {
            if (p < pattern.length() && (pattern.charAt(p) == target.charAt(t) || pattern.charAt(p) == '?')) {
                p++;
                t++;
            } else if (p < pattern.length() && pattern.charAt(p) == '*') {
                star = p++;
                match = t;
            } else if (star != -1) {
                p = star + 1;
                t = ++match;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') {
            p++;
        }
        return p == pattern.length();
    }

    static BraceExpansionResult expandBracesBounded(String input) {
        List<String> results = new ArrayList<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(input);
        int totalChars = input.length();
        int depth = 0;
        boolean truncated = false;
        while (!queue.isEmpty()) {
            if (depth > MAX_BRACE_DEPTH) {
                truncated = true;
                break;
            }
            int levelSize = queue.size();
            for (int l = 0; l < levelSize; l++) {
                String current = queue.pollFirst();
                if (current == null) {
                    break;
                }
                int[] group = findTopLevelExpandableBrace(current);
                if (group == null) {
                    if (results.size() >= MAX_BRACE_EXPANSIONS) {
                        truncated = true;
                        break;
                    }
                    results.add(current);
                    continue;
                }
                String prefix = current.substring(0, group[0]);
                String body = current.substring(group[0] + 1, group[1]);
                String suffix = current.substring(group[1] + 1);
                List<String> alternatives = expandBraceAlternatives(body, MAX_BRACE_EXPANSIONS - (results.size() + queue.size()));
                if (alternatives == null) {
                    truncated = true;
                    break;
                }
                for (String alt : alternatives) {
                    if (results.size() + queue.size() >= MAX_BRACE_EXPANSIONS) {
                        truncated = true;
                        break;
                    }
                    int nextLen = prefix.length() + alt.length() + suffix.length();
                    if (totalChars + nextLen > MAX_BRACE_TOTAL_CHARS) {
                        truncated = true;
                        break;
                    }
                    totalChars += nextLen;
                    queue.addLast(prefix + alt + suffix);
                }
                if (truncated) {
                    break;
                }
            }
            if (truncated) {
                break;
            }
            depth++;
        }
        return new BraceExpansionResult(results, truncated);
    }

    static String replaceBraceGroupsWithWildcard(String raw) {
        List<int[]> matched = findMatchedExpandableRanges(raw);
        if (matched.isEmpty()) {
            return raw;
        }
        StringBuilder out = new StringBuilder(raw.length());
        int cursor = 0;
        for (int[] range : matched) {
            if (range[0] < cursor) {
                continue;
            }
            out.append(raw, cursor, range[0]);
            out.append('*');
            cursor = range[1] + 1;
        }
        if (cursor < raw.length()) {
            out.append(raw, cursor, raw.length());
        }
        return out.toString();
    }

    private static List<int[]> findMatchedExpandableRanges(String text) {
        List<int[]> candidates = collectExpandableBraceRanges(text);
        if (candidates.isEmpty()) {
            return List.of();
        }
        candidates.sort((a, b) -> {
            int cmp = Integer.compare(a[0], b[0]);
            return cmp != 0 ? cmp : Integer.compare(b[1], a[1]);
        });
        List<int[]> outermost = new ArrayList<>();
        int coveredEnd = -1;
        for (int[] range : candidates) {
            if (range[0] > coveredEnd) {
                outermost.add(range);
                coveredEnd = range[1];
            }
        }
        return outermost;
    }

    private static List<int[]> collectExpandableBraceRanges(String text) {
        List<int[]> found = new ArrayList<>();
        int[] openPos = new int[32];
        boolean[] openHasComma = new boolean[32];
        int top = 0;
        for (int i = 0; i < text.length(); i++) {
            int quotedEnd = skipBalancedQuoteEnd(text, i);
            if (quotedEnd > i) {
                i = quotedEnd;
                continue;
            }
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                i++;
                continue;
            }
            if (c == '{') {
                if (top == openPos.length) {
                    openPos = java.util.Arrays.copyOf(openPos, openPos.length * 2);
                    openHasComma = java.util.Arrays.copyOf(openHasComma, openHasComma.length * 2);
                }
                openPos[top] = i;
                openHasComma[top] = false;
                top++;
            } else if (c == ',' && top > 0) {
                openHasComma[top - 1] = true;
            } else if (c == '}' && top > 0) {
                top--;
                int start = openPos[top];
                boolean hasComma = openHasComma[top];
                if (hasComma || isSequenceBraceBody(text.substring(start + 1, i))) {
                    found.add(new int[]{start, i});
                }
            }
        }
        return found;
    }

    private static int skipBalancedQuoteEnd(String raw, int i) {
        char c = raw.charAt(i);
        if (c == '\'') {
            int close = raw.indexOf('\'', i + 1);
            return close >= 0 ? close : i;
        }
        if (c == '"') {
            for (int k = i + 1; k < raw.length(); k++) {
                char ch = raw.charAt(k);
                if (ch == '\\' && k + 1 < raw.length()) {
                    k++;
                } else if (ch == '"') {
                    return k;
                }
            }
            return i;
        }
        char dollarQuote = startDollarQuote(raw, i);
        if (dollarQuote == ANSI_C_QUOTE) {
            for (int k = i + 2; k < raw.length(); k++) {
                char ch = raw.charAt(k);
                if (ch == '\\' && k + 1 < raw.length()) {
                    k++;
                } else if (ch == '\'') {
                    return k;
                }
            }
            return i;
        }
        if (dollarQuote == '"') {
            for (int k = i + 2; k < raw.length(); k++) {
                char ch = raw.charAt(k);
                if (ch == '\\' && k + 1 < raw.length()) {
                    k++;
                } else if (ch == '"') {
                    return k;
                }
            }
        }
        return i;
    }

    private static List<String> expandBraceAlternatives(String body, int remainingBudget) {
        if (remainingBudget <= 0) {
            return null;
        }
        List<String> sequence = expandSequenceBrace(body, remainingBudget);
        if (sequence != null) {
            return sequence.isEmpty() ? null : sequence;
        }
        List<String> parts = new ArrayList<>();
        int start = 0;
        int depth = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\\' && i + 1 < body.length()) {
                i++;
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}' && depth > 0) {
                depth--;
            } else if (c == ',' && depth == 0) {
                if (parts.size() + 1 > remainingBudget) {
                    return null;
                }
                parts.add(body.substring(start, i));
                start = i + 1;
            }
        }
        if (parts.size() + 1 > remainingBudget) {
            return null;
        }
        parts.add(body.substring(start));
        return parts;
    }

    private static List<String> expandSequenceBrace(String body, int remainingBudget) {
        if (!body.contains("..") || body.indexOf(',') >= 0 || body.indexOf('{') >= 0) {
            return null;
        }
        Matcher num = NUMERIC_SEQUENCE.matcher(body);
        if (num.matches()) {
            long from = Long.parseLong(num.group(1));
            long to = Long.parseLong(num.group(2));
            long step = num.group(3) == null ? 1L : Math.abs(Long.parseLong(num.group(3)));
            if (step == 0L) {
                step = 1L;
            }
            long dir = from <= to ? step : -step;
            List<String> out = new ArrayList<>();
            long count = 0;
            for (long v = from; dir > 0 ? v <= to : v >= to; v += dir) {
                if (++count > remainingBudget) {
                    return List.of();
                }
                out.add(Long.toString(v));
            }
            return out;
        }
        Matcher alpha = ALPHA_SEQUENCE.matcher(body);
        if (alpha.matches()) {
            char from = alpha.group(1).charAt(0);
            char to = alpha.group(2).charAt(0);
            long step = alpha.group(3) == null ? 1L : Math.abs(Long.parseLong(alpha.group(3)));
            if (step == 0L) {
                step = 1L;
            }
            int dir = from <= to ? (int) Math.min(step, 256) : (int) -Math.min(step, 256);
            List<String> out = new ArrayList<>();
            long count = 0;
            for (int ch = from; dir > 0 ? ch <= to : ch >= to; ch += dir) {
                if (++count > remainingBudget) {
                    return List.of();
                }
                out.add(Character.toString(ch));
            }
            return out;
        }
        return null;
    }

    private static int[] findTopLevelExpandableBrace(String text) {
        List<int[]> ranges = findMatchedExpandableRanges(text);
        return ranges.isEmpty() ? null : ranges.getFirst();
    }

    private static boolean isSequenceBraceBody(String body) {
        if (!body.contains("..") || body.indexOf(',') >= 0 || body.indexOf('{') >= 0) {
            return false;
        }
        return NUMERIC_SEQUENCE.matcher(body).matches() || ALPHA_SEQUENCE.matcher(body).matches();
    }

    private static boolean isSensitiveTokenForms(String raw) {
        if (isSensitiveCandidate(stripQuotesAndNormalizeSeparators(raw))) {
            return true;
        }
        if (raw.indexOf('\\') < 0 && !hasDollarQuote(raw)) {
            return false;
        }
        return isSensitiveUnescaped(unescapePosixWord(raw));
    }

    private static boolean hasDollarQuote(String raw) {
        int idx = raw.indexOf('$');
        while (idx >= 0 && idx + 1 < raw.length()) {
            char next = raw.charAt(idx + 1);
            if (next == '\'' || next == '"') {
                return true;
            }
            idx = raw.indexOf('$', idx + 1);
        }
        return false;
    }

    private static boolean isSensitiveUnescaped(String unescaped) {
        if (isSensitiveCandidate(unescaped)) {
            return true;
        }
        if (unescaped.indexOf('\\') >= 0 && isSensitiveCandidate(unescaped.replace('\\', '/'))) {
            return true;
        }
        return containsSensitiveSubToken(unescaped);
    }

    private static boolean containsSensitiveSubToken(String text) {
        int len = text.length();
        int i = 0;
        boolean sawSeparator = false;
        while (i < len) {
            int sepStart = i;
            i = skipSeparators(text, i);
            if (i > sepStart) {
                sawSeparator = true;
            }
            int start = i;
            i = scanTokenEnd(text, i);
            if (i > start && (sawSeparator || i < len) && isSensitiveSubTokenPart(text.substring(start, i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSensitiveSubTokenPart(String part) {
        return isSensitiveCandidate(part)
            || (part.indexOf('\\') >= 0 && isSensitiveCandidate(part.replace('\\', '/')));
    }

    private static boolean hasUnquotedGlobWildcard(String raw) {
        for (int i = 0; i < raw.length(); i++) {
            int quotedEnd = scanQuotedSegmentEnd(raw, i);
            if (quotedEnd < 0) {
                return true;
            }
            if (quotedEnd > i) {
                i = quotedEnd;
                continue;
            }
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                i++;
            } else if (isGlobMeta(c)) {
                return true;
            }
        }
        return false;
    }

    private static int scanQuotedSegmentEnd(String raw, int i) {
        char c = raw.charAt(i);
        if (c == '\'') {
            return scanSingleQuoteEnd(raw, i + 1);
        }
        if (c == '"') {
            return scanDoubleQuoteEnd(raw, i + 1);
        }
        char dollarQuote = startDollarQuote(raw, i);
        if (dollarQuote == ANSI_C_QUOTE) {
            return scanAnsiCQuoteEnd(raw, i + 2);
        }
        if (dollarQuote == '"') {
            return scanDoubleQuoteEnd(raw, i + 2);
        }
        return i;
    }

    private static int scanSingleQuoteEnd(String raw, int startIndex) {
        boolean sawGlob = false;
        for (int i = startIndex; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\'') {
                return i;
            }
            sawGlob |= isGlobMeta(c);
        }
        return sawGlob ? -1 : raw.length();
    }

    private static int scanDoubleQuoteEnd(String raw, int startIndex) {
        boolean sawGlob = false;
        for (int i = startIndex; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '"') {
                return i;
            }
            if (c == '\\' && i + 1 < raw.length()) {
                char next = raw.charAt(++i);
                sawGlob |= DOUBLE_QUOTE_ESCAPABLES.indexOf(next) < 0 && isGlobMeta(next);
            } else {
                sawGlob |= isGlobMeta(c);
            }
        }
        return sawGlob ? -1 : raw.length();
    }

    private static int scanAnsiCQuoteEnd(String raw, int startIndex) {
        boolean sawGlob = false;
        for (int i = startIndex; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\'') {
                return i;
            }
            if (c == '\\' && i + 1 < raw.length()) {
                sawGlob |= isGlobMeta(raw.charAt(++i));
            } else {
                sawGlob |= isGlobMeta(c);
            }
        }
        return sawGlob ? -1 : raw.length();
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
        if (hasSensitiveSpanningUri(token)) {
            return true;
        }
        return isSensitiveAttachedShortOption(token);
    }

    private static boolean hasSensitiveEqualsValue(String token) {
        int eq = token.indexOf('=');
        if (eq < 0) {
            return false;
        }
        while (eq >= 0) {
            int valueStart = eq + 1;
            int nextEq = token.indexOf('=', valueStart);
            if (valueStart < token.length()) {
                String segment = nextEq < 0 ? token.substring(valueStart) : token.substring(valueStart, nextEq);
                if (isSensitivePathOrAtFile(segment)) {
                    return true;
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
        if (candidate.startsWith("<") && candidate.length() > 1 && isSensitivePathOrList(candidate.substring(1))) {
            return true;
        }
        return hasSensitiveAtValue(candidate);
    }

    private static boolean hasSensitiveAtValue(String candidate) {
        int at = candidate.indexOf('@');
        if (at < 0) {
            return false;
        }
        while (at >= 0) {
            int valueStart = at + 1;
            if (valueStart >= candidate.length()) {
                break;
            }
            int nextAt = candidate.indexOf('@', valueStart);
            String segment = nextAt < 0 ? candidate.substring(valueStart) : candidate.substring(valueStart, nextAt);
            if (isSensitivePathOrList(segment)) {
                return true;
            }
            at = nextAt;
        }
        return false;
    }

    /**
     * Scans URIs ({@code scheme://...} and case-insensitive {@code file:/...}) monotonically in {@code O(N)} time so
     * arbitrary numbers of preceding {@code =} or {@code @} delimiters cannot evade detection of a URI containing {@code =} or {@code @}.
     */
    private static boolean hasSensitiveSpanningUri(String token) {
        if (token.indexOf('=') < 0 && token.indexOf('@') < 0) {
            return false;
        }
        if (token.indexOf(':') >= 0 && hasSensitiveSpanningUriRaw(token)) {
            return true;
        }
        if (token.indexOf('%') >= 0) {
            String decoded = percentDecodeBounded(token).replace('\\', '/');
            return !decoded.equals(token) && decoded.indexOf(':') >= 0 && hasSensitiveSpanningUriRaw(decoded);
        }
        return false;
    }

    private static boolean hasSensitiveSpanningUriRaw(String text) {
        int sep = findNextUriSchemeSep(text, 0, 0);
        while (sep >= 0) {
            int nextSep = findNextUriSchemeSep(text, sep + 1, sep + 1);
            int sliceEnd = nextSep < 0 ? text.length() : findUriSliceEnd(text, sep + 1, nextSep);
            int restStart = text.startsWith("://", sep) ? sep + 3 : sep + 1;
            if (restStart < sliceEnd) {
                String rest = text.substring(restStart, sliceEnd);
                if (rest.startsWith("/")) {
                    if (isSensitiveUriExtractedPath(rest)) {
                        return true;
                    }
                } else {
                    int pathSlash = rest.indexOf('/');
                    if (pathSlash >= 0 && isSensitiveUriExtractedPath(rest.substring(pathSlash))) {
                        return true;
                    }
                }
            }
            sep = nextSep;
        }
        return false;
    }

    private static int findNextUriSchemeSep(String text, int from, int floor) {
        int colon = text.indexOf(':', from);
        while (colon >= 0) {
            if (text.startsWith("://", colon) && hasValidSchemeBefore(text, floor, colon)) {
                return colon;
            }
            if (colon - floor >= 4
                && text.regionMatches(true, colon - 4, "file", 0, 4)
                && colon + 1 < text.length()
                && text.charAt(colon + 1) == '/') {
                return colon;
            }
            colon = text.indexOf(':', colon + 1);
        }
        return -1;
    }

    private static boolean hasValidSchemeBefore(String text, int floor, int colon) {
        int pos = colon;
        while (pos > floor && isUriSchemeChar(text.charAt(pos - 1))) {
            pos--;
        }
        if (pos == colon) {
            return false;
        }
        while (pos < colon && !Character.isLetter(text.charAt(pos))) {
            pos++;
        }
        return pos < colon;
    }

    private static int findUriSliceEnd(String text, int floor, int nextSep) {
        int pos = nextSep;
        while (pos > floor && isUriSchemeChar(text.charAt(pos - 1))) {
            pos--;
        }
        if (pos > floor && (text.charAt(pos - 1) == '=' || text.charAt(pos - 1) == '@')) {
            return pos - 1;
        }
        return pos;
    }

    private static boolean isUriSchemeChar(char c) {
        return Character.isLetterOrDigit(c) || c == '+' || c == '.' || c == '-';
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
        int nul = candidate.indexOf('\0');
        if (nul > 0) {
            String beforeNul = candidate.substring(0, nul);
            if (isSensitivePathOrList(beforeNul)
                || (hasNonLayoutHidden(beforeNul) && isSensitivePathOrList(removeNonLayoutHidden(beforeNul)))) {
                return true;
            }
        }
        if (isSensitiveSingleOrUri(candidate)) {
            return true;
        }
        if (candidate.indexOf('%') >= 0) {
            String decoded = percentDecodeBounded(candidate).replace('\\', '/');
            if (!decoded.equals(candidate) && isSensitivePathOrColonListWithHidden(decoded)) {
                return true;
            }
        }
        return isSensitiveColonList(candidate);
    }

    private static boolean isSensitivePathOrColonListWithHidden(String candidate) {
        int nul = candidate.indexOf('\0');
        if (nul > 0) {
            String beforeNul = candidate.substring(0, nul);
            if (isSensitivePathOrColonList(beforeNul)) {
                return true;
            }
            if (hasNonLayoutHidden(beforeNul) && isSensitivePathOrColonList(removeNonLayoutHidden(beforeNul))) {
                return true;
            }
        }
        if (isSensitivePathOrColonList(candidate)) {
            return true;
        }
        if (hasNonLayoutHidden(candidate)) {
            String removed = removeNonLayoutHidden(candidate);
            if (isSensitivePathOrColonList(removed)) {
                return true;
            }
            return isSensitivePathOrColonList(replaceNonLayoutHiddenWithSpace(candidate));
        }
        return false;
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
        if (isSensitiveNormalizedPathWithNul(rawPath)) {
            return true;
        }
        int hash = rawPath.indexOf('#');
        String stripped = hash >= 0 ? rawPath.substring(0, hash) : rawPath;
        if (hash >= 0 && isSensitiveNormalizedPathWithNul(stripped)) {
            return true;
        }
        if (stripped.indexOf('%') >= 0) {
            String decoded = percentDecodeBounded(stripped).replace('\\', '/');
            if (isSensitiveNormalizedPathWithNul(decoded)) {
                return true;
            }
            if (hasNonLayoutHidden(decoded) && isSensitiveNormalizedPathWithNul(removeNonLayoutHidden(decoded))) {
                return true;
            }
            int decodedHash = decoded.indexOf('#');
            if (decodedHash >= 0) {
                String beforeHash = decoded.substring(0, decodedHash);
                return isSensitiveNormalizedPathWithNul(beforeHash)
                    || (hasNonLayoutHidden(beforeHash) && isSensitiveNormalizedPathWithNul(removeNonLayoutHidden(beforeHash)));
            }
        }
        return false;
    }

    private static boolean isSensitiveNormalizedPathWithNul(String rawPath) {
        if (isSensitiveNormalizedPath(collapsePosixPath(rawPath), true)) {
            return true;
        }
        int nul = rawPath.indexOf('\0');
        if (nul > 0) {
            String beforeNul = rawPath.substring(0, nul);
            return isSensitiveNormalizedPath(collapsePosixPath(beforeNul), true)
                || (hasNonLayoutHidden(beforeNul) && isSensitiveNormalizedPath(collapsePosixPath(removeNonLayoutHidden(beforeNul)), true));
        }
        return false;
    }

    private static String percentDecodeBounded(String input) {
        String current = input;
        int work = 0;
        for (int pass = 0; pass < MAX_PERCENT_DECODE_PASSES; pass++) {
            if (current.indexOf('%') < 0) {
                return current;
            }
            work += current.length();
            if (work > MAX_PERCENT_DECODE_WORK && pass > 0) {
                return current;
            }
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
                if (input.charAt(i + 1) == '2' && input.charAt(i + 2) == '5') {
                    int next = i + 3;
                    while (next + 1 < len && input.charAt(next) == '2' && input.charAt(next + 1) == '5') {
                        next += 2;
                    }
                    out.write('%');
                    i = next;
                    continue;
                }
                int hi = asciiHexDigit(input.charAt(i + 1));
                int lo = asciiHexDigit(input.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 3;
                    continue;
                }
            }
            int cp = input.codePointAt(i);
            appendUtf8CodePoint(out, cp);
            i += Character.charCount(cp);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static int asciiHexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return 10 + (c - 'a');
        }
        if (c >= 'A' && c <= 'F') {
            return 10 + (c - 'A');
        }
        return -1;
    }

    /** Strips single, double, and shell {@code $'...'} / {@code $"..."} quotes while turning backslashes into forward slashes so Windows paths stay segmented. */
    private static String stripQuotesAndNormalizeSeparators(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        ByteArrayOutputStream ansiSegment = null;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            char dollarQuote = startDollarQuote(raw, i);
            if (dollarQuote == ANSI_C_QUOTE) {
                if (ansiSegment == null) {
                    ansiSegment = new ByteArrayOutputStream(Math.min(64, raw.length() - i));
                } else {
                    ansiSegment.reset();
                }
                i = consumeAnsiCQuote(raw, i + 2, ansiSegment);
                if (ansiSegment.size() > 0) {
                    out.append(ansiSegment.toString(StandardCharsets.UTF_8).replace('\\', '/'));
                }
                continue;
            }
            if (dollarQuote != 0) {
                i++;
                continue;
            }
            if (c != '\'' && c != '"') {
                out.append(c == '\\' ? '/' : c);
            }
        }
        return out.toString();
    }

    /** Resolves POSIX and Bash/Zsh ANSI-C shell quoting and backslash escapes (e.g. {@code \s\h\a\d\o\w}, {@code $'\x2fetc\x2fshadow'}). */
    static String unescapePosixWord(String raw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            int consumedEnd = consumeQuotedSegment(raw, i, out);
            if (consumedEnd > i) {
                i = consumedEnd;
                continue;
            }
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                i = appendUtf8CodePointAt(raw, i + 1, out);
                continue;
            }
            i = appendUtf8CodePointAt(raw, i, out);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static int consumeQuotedSegment(String raw, int i, ByteArrayOutputStream out) {
        char c = raw.charAt(i);
        if (c == '\'') {
            return consumeSingleQuote(raw, i + 1, out);
        }
        if (c == '"') {
            return consumeDoubleQuote(raw, i + 1, out);
        }
        char dollarQuote = startDollarQuote(raw, i);
        if (dollarQuote == ANSI_C_QUOTE) {
            return consumeAnsiCQuote(raw, i + 2, out);
        }
        if (dollarQuote == '"') {
            return consumeDoubleQuote(raw, i + 2, out);
        }
        return i;
    }

    private static int consumeSingleQuote(String raw, int startIndex, ByteArrayOutputStream out) {
        for (int i = startIndex; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\'') {
                return i;
            }
            i = appendUtf8CodePointAt(raw, i, out);
        }
        return raw.length();
    }

    private static int consumeDoubleQuote(String raw, int startIndex, ByteArrayOutputStream out) {
        for (int i = startIndex; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '"') {
                return i;
            }
            if (c == '\\' && i + 1 < raw.length()) {
                char next = raw.charAt(i + 1);
                if (DOUBLE_QUOTE_ESCAPABLES.indexOf(next) < 0) {
                    out.write('\\');
                }
                i = appendUtf8CodePointAt(raw, i + 1, out);
            } else {
                i = appendUtf8CodePointAt(raw, i, out);
            }
        }
        return raw.length();
    }

    private static int consumeAnsiCQuote(String raw, int startIndex, ByteArrayOutputStream out) {
        for (int i = startIndex; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\'') {
                return i;
            }
            if (c == '\\' && i + 1 < raw.length()) {
                i = decodeAnsiCEscape(raw, i + 1, out);
            } else {
                i = appendUtf8CodePointAt(raw, i, out);
            }
        }
        return raw.length();
    }

    private static char startDollarQuote(String raw, int index) {
        if (raw.charAt(index) != '$' || index + 1 >= raw.length()) {
            return 0;
        }
        char next = raw.charAt(index + 1);
        if (next == '\'') {
            return ANSI_C_QUOTE;
        }
        return next == '"' ? '"' : 0;
    }

    private static int decodeAnsiCEscape(String raw, int escPos, ByteArrayOutputStream out) {
        char esc = raw.charAt(escPos);
        return switch (esc) {
            case 'a' -> writeSingleByte(out, 0x07, escPos);
            case 'b' -> writeSingleByte(out, '\b', escPos);
            case 'e', 'E' -> writeSingleByte(out, 0x1B, escPos);
            case 'f' -> writeSingleByte(out, '\f', escPos);
            case 'n' -> writeSingleByte(out, '\n', escPos);
            case 'r' -> writeSingleByte(out, '\r', escPos);
            case 't' -> writeSingleByte(out, '\t', escPos);
            case 'v' -> writeSingleByte(out, 0x0B, escPos);
            case '\\', '\'', '"', '?', '/' -> writeSingleByte(out, esc, escPos);
            case 'x' -> decodeHexByteEscape(raw, escPos, out);
            case 'u' -> decodeUnicodeEscape(raw, escPos, 4, out);
            case 'U' -> decodeUnicodeEscape(raw, escPos, 8, out);
            case 'c' -> decodeControlEscape(raw, escPos, out);
            default -> decodeOctalOrLiteralEscape(raw, escPos, esc, out);
        };
    }

    private static int writeSingleByte(ByteArrayOutputStream out, int value, int pos) {
        out.write(value);
        return pos;
    }

    private static int decodeHexByteEscape(String raw, int escPos, ByteArrayOutputStream out) {
        int val = 0;
        int digits = 0;
        int i = escPos + 1;
        while (i < raw.length() && digits < 2) {
            int digit = asciiHexDigit(raw.charAt(i));
            if (digit < 0) {
                break;
            }
            val = (val << 4) | digit;
            digits++;
            i++;
        }
        if (digits == 0) {
            out.write('\\');
            out.write('x');
            return escPos;
        }
        out.write(val);
        return i - 1;
    }

    private static int decodeUnicodeEscape(String raw, int escPos, int maxDigits, ByteArrayOutputStream out) {
        int val = 0;
        int digits = 0;
        int i = escPos + 1;
        while (i < raw.length() && digits < maxDigits) {
            int digit = asciiHexDigit(raw.charAt(i));
            if (digit < 0) {
                break;
            }
            val = (val << 4) | digit;
            digits++;
            i++;
        }
        if (digits == 0 || !Character.isValidCodePoint(val)) {
            out.write('\\');
            out.write(raw.charAt(escPos));
            return escPos;
        }
        appendUtf8CodePoint(out, val);
        return i - 1;
    }

    private static int decodeControlEscape(String raw, int escPos, ByteArrayOutputStream out) {
        if (escPos + 1 < raw.length()) {
            char ctrl = raw.charAt(escPos + 1);
            out.write(ctrl == '?' ? 0x7F : (ctrl & 0x1F));
            return escPos + 1;
        }
        out.write('\\');
        out.write('c');
        return escPos;
    }

    private static int decodeOctalOrLiteralEscape(String raw, int escPos, char esc, ByteArrayOutputStream out) {
        if (esc < '0' || esc > '7') {
            out.write('\\');
            return appendUtf8CodePointAt(raw, escPos, out);
        }
        int val = esc - '0';
        int i = escPos + 1;
        int limit = Math.min(raw.length(), escPos + 3);
        while (i < limit) {
            char c = raw.charAt(i);
            if (c < '0' || c > '7') {
                break;
            }
            val = (val << 3) | (c - '0');
            i++;
        }
        out.write(val & 0xFF);
        return i - 1;
    }

    private static int appendUtf8CodePointAt(String raw, int index, ByteArrayOutputStream out) {
        int cp = raw.codePointAt(index);
        appendUtf8CodePoint(out, cp);
        return index + Character.charCount(cp) - 1;
    }

    private static void appendUtf8CodePoint(ByteArrayOutputStream out, int codePoint) {
        if (codePoint < 0 || codePoint > Character.MAX_CODE_POINT || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            out.write(0xEF);
            out.write(0xBF);
            out.write(0xBD);
        } else if (codePoint < 0x80) {
            out.write(codePoint);
        } else if (codePoint < 0x800) {
            out.write(0xC0 | (codePoint >> 6));
            out.write(0x80 | (codePoint & 0x3F));
        } else if (codePoint < 0x10000) {
            out.write(0xE0 | (codePoint >> 12));
            out.write(0x80 | ((codePoint >> 6) & 0x3F));
            out.write(0x80 | (codePoint & 0x3F));
        } else {
            out.write(0xF0 | (codePoint >> 18));
            out.write(0x80 | ((codePoint >> 12) & 0x3F));
            out.write(0x80 | ((codePoint >> 6) & 0x3F));
            out.write(0x80 | (codePoint & 0x3F));
        }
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
            applySegment(segments, seg);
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

    private static void applySegment(List<String> segments, String seg) {
        if (seg.isEmpty() || ".".equals(seg)) {
            return;
        }
        if (!"..".equals(seg)) {
            segments.add(seg);
            return;
        }
        if (!segments.isEmpty() && canPopSegment(segments.getLast())) {
            segments.removeLast();
        } else {
            segments.add("..");
        }
    }

    private static boolean canPopSegment(String segment) {
        if ("..".equals(segment) || segment.startsWith("~") || hasDynamicSegmentSyntax(segment)) {
            return false;
        }
        return !(segment.length() == 2 && Character.isLetter(segment.charAt(0)) && segment.charAt(1) == ':');
    }

    private static boolean hasDynamicSegmentSyntax(String segment) {
        if (segment.indexOf('$') >= 0
            || segment.indexOf('`') >= 0
            || segment.indexOf('{') >= 0
            || segment.indexOf('}') >= 0
            || hasGlobWildcard(segment)) {
            return true;
        }
        return hasWrappedToken(segment, '%') || hasWrappedToken(segment, '!');
    }

    private static boolean hasWrappedToken(String segment, char delimiter) {
        int first = segment.indexOf(delimiter);
        return first >= 0 && segment.indexOf(delimiter, first + 1) > first + 1;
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
        return !text.isEmpty() && text.chars().allMatch(c -> c >= '0' && c <= '9');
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
            || base.contains(".ppk")
            || base.contains(".p1")
            || base.contains(".pfx")
            || base.contains(".jks")
            || base.contains("keystore")
            || base.contains(".kdb")
            || base.contains(".tok")
            || base.contains(".enc")
            || base.contains(".mv.db")
            || base.contains("portal.mv")
            || base.contains("keyring")
            || base.contains("shadow")
            || base.contains("sudoers")
            || base.contains("ssh_host_")
            || base.startsWith("id_rs")
            || base.startsWith("id_ed2551")
            || base.startsWith("id_ecds")
            || base.startsWith("id_ds")
            || base.contains("authorized_key")
            || base.contains("kubeconfig")
            || base.contains("secret")
            || base.contains("token")
            || base.contains("credential")
            || base.startsWith(".");
    }

    private static boolean isSshHostPrivateKey(String base) {
        return base.startsWith("ssh_host_") && base.contains("_key") && !base.endsWith(".pub");
    }

    private static boolean hasGlobWildcard(String text) {
        return text.indexOf('*') >= 0 || text.indexOf('?') >= 0 || text.indexOf('[') >= 0;
    }
}
