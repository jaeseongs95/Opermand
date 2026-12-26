package io.github.jaeseongs95.opermand.archchecks;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.NonNull;

/**
 * The rules that read text instead of bytecode: a string literal is not in the class file's reachable model, and a build file has no class at all.
 * A violation names its rule id and the file.
 */
final class SourceRules {

    record Violation(RuleIds rule, Path file, String message) {
        @Override
        public @NonNull String toString() {
            return rule + " " + file + ": " + message;
        }
    }

    private static final Pattern PROJECT_ARG_PATH = Pattern.compile(
        "^(?:path\\s*=\\s*)?[\"']:opermand-([a-z-]+)[\"']$"
    );
    private static final Pattern TYPESAFE_PROJECT_DEPENDENCY = Pattern.compile(
        "\\bprojects\\.opermand([A-Z][A-Za-z0-9]*)\\b"
    );
    private static final Pattern LOMBOK_PATTERN = Pattern.compile("\\blombok\\b");
    private static final Pattern OS_SNIFFING_PATTERN = Pattern.compile(
        "\"os\\.(?:name|arch|version)\""
            + "|\\bSystemUtils\\b"
            + "|\\bIS_OS_[A-Z0-9_]+\\b"
            + "|@(?:EnabledOnOs|DisabledOnOs)\\b"
            + "|\\bOS\\.(?:WINDOWS|LINUX|MAC|SOLARIS|AIX|FREEBSD|OPENBSD|OTHER)\\b"
            + "|\\bStandardSystemProperty\\.OS_(?:NAME|ARCH|VERSION)\\b"
            + "|\\bSystemProperties\\.(?:getOs(?:Name|Arch|Version)|OS_(?:NAME|ARCH|VERSION))\\b"
            + "|\\bOperatingSystem\\.current\\s*\\("
            + "|\\bOperatingSystemMXBean\\b"
            + "|\\bgetOperatingSystemMXBean\\s*\\("
            + "|\\bcom\\.sun\\.jna\\.Platform\\b"
            + "|\\bPlatform\\.(?:is(?:Windows|Linux|Mac|Solaris|AIX|FreeBSD|OpenBSD|NetBSD|GNU|Android|WindowsCE|Intel|ARM|64Bit)|getOSType)\\s*\\("
            + "|\\bPlatform\\.C_LIBRARY_NAME\\b"
            + "|\\bSystem\\.getenv\\s*\\(\\s*\"OS\"\\s*\\)"
            + "|\\b(?:java\\.io\\.)?File\\.(?:separator|pathSeparator)(?:Char)?\\b"
    );
    private static final Pattern DYNAMIC_EXEC_PATTERN = Pattern.compile(
        "\\b(?:ScriptEngineManager|ScriptEngine|GroovyShell|SpelExpressionParser|JexlEngine|Ognl)\\b"
    );
    private static final Pattern BROAD_CATCH_PARAM = Pattern.compile(
        "\\b(?:Exception|RuntimeException|Throwable|Error)\\b"
    );
    private static final Pattern BUILD_PROCESS_PATTERN = Pattern.compile(
        "\\bProcessBuilder\\b|\\bRuntime\\.getRuntime\\s*\\(\\s*\\)\\.exec\\b"
    );
    private static final Pattern MAP_OF_PATH_PREFIX = Pattern.compile(
        "^mapOf\\s*\\(\\s*[\"']path[\"']\\s+to\\s+"
    );
    private static final List<String> TEST_SOURCE_ROOTS = List.of(
        "src/test/java",
        "src/testFixtures/java",
        "src/uiPlaywright/java",
        "src/realOpenSsh/java",
        "src/externalDbmsTest/java"
    );
    private static final int MAX_CATCH_NESTING_DEPTH = 64;
    private static final Pattern PROJECT_CALL = Pattern.compile("\\bproject\\s*\\(");

    private final ModuleTable table;

    /** The module table says which project dependencies a build file may declare. */
    SourceRules(ModuleTable table) {
        this.table = table;
    }

    /** A-OS (Principles 1.1) across main and test Java sources, plus A-LOMBOK (8.2) and A-SWALLOWED-CATCH in {@code src/main/java}. */
    List<Violation> scanSources(Path moduleDirectory) {
        List<Violation> violations = new ArrayList<>();
        Path mainSources = moduleDirectory.resolve("src/main/java");
        if (Files.isDirectory(mainSources)) {
            scanJavaTree(mainSources, true, violations);
        }
        for (String testRoot : TEST_SOURCE_ROOTS) {
            Path testSources = moduleDirectory.resolve(testRoot);
            if (Files.isDirectory(testSources)) {
                scanJavaTree(testSources, false, violations);
            }
        }
        return violations;
    }

    private static void scanJavaTree(Path sources, boolean mainTree, List<Violation> violations) {
        try (Stream<Path> files = Files.walk(sources)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String text = Files.readString(file);
                // The system property key is a string literal (possibly split by concatenation or JLS Unicode escapes).
                // A value named "os" whose enum name() is read (os.name()) is no operating system judgment.
                String commentStripped = stripCommentsTrim(text);
                if (hasOsSniffing(commentStripped)) {
                    violations.add(new Violation(RuleIds.OS, file, "uses OS name/platform sniffing instead of capability detection (Principles 1.1)"));
                }
                if (text.contains("lombok") && LOMBOK_PATTERN.matcher(commentStripped).find()) {
                    violations.add(new Violation(RuleIds.LOMBOK, file, "refers to lombok (Principles 8.2)"));
                }
                if (DYNAMIC_EXEC_PATTERN.matcher(commentStripped).find()) {
                    violations.add(new Violation(RuleIds.DYNAMIC_EXEC, file, "uses dynamic script or expression evaluation (Principles 6)"));
                }
                if (mainTree && hasSwallowedCatch(text)) {
                    violations.add(new Violation(RuleIds.SWALLOWED_CATCH, file, "has an empty or silent catch block (Principles 6)"));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the sources under " + sources, e);
        }
    }

    private static boolean hasSwallowedCatch(String text) {
        String source = translateJavaUnicodeEscapes(text);
        int len = source.length();
        for (int i = 0; i < len; ) {
            char ch = source.charAt(i);
            if (ch == '/' && i + 1 < len && (source.charAt(i + 1) == '/' || source.charAt(i + 1) == '*')) {
                i = skipComment(source, i);
                continue;
            }
            if (ch == '"' || ch == '\'') {
                i = skipJavaLiteral(source, i);
                continue;
            }
            if (Character.isJavaIdentifierStart(ch)) {
                int end = scanJavaIdentifierEnd(source, i);
                if (end - i == 5 && source.startsWith("catch", i)) {
                    int[] catchBounds = findCatchBounds(source, end);
                    if (catchBounds != null) {
                        boolean broadCatch = BROAD_CATCH_PARAM.matcher(source.substring(catchBounds[0], catchBounds[1])).find();
                        int openBrace = catchBounds[2];
                        if (isSilentCatchBody(source, openBrace + 1, broadCatch)) {
                            return true;
                        }
                        i = openBrace + 1;
                        continue;
                    }
                }
                i = end;
                continue;
            }
            i++;
        }
        return false;
    }

    private static int[] findCatchBounds(String source, int afterCatch) {
        int pos = skipCatchTrivia(source, afterCatch);
        if (pos >= source.length() || source.charAt(pos) != '(') {
            return null;
        }
        int afterParams = findMatchingCloseParen(source, pos + 1);
        if (afterParams < 0) {
            return null;
        }
        int openBrace = skipCatchTrivia(source, afterParams);
        return openBrace < source.length() && source.charAt(openBrace) == '{'
            ? new int[] {pos + 1, afterParams - 1, openBrace}
            : null;
    }

    private static boolean isSilentCatchBody(String source, int start, boolean broadCatch) {
        return findSilentBlockEnd(source, start, 0, broadCatch) >= 0;
    }

    private static int findSilentBlockEnd(String source, int start, int depth, boolean broadCatch) {
        if (depth > MAX_CATCH_NESTING_DEPTH) {
            // Fail closed on pathologically nested catch blocks rather than treating them as safe.
            return source.length();
        }
        int pos = skipCatchTrivia(source, start);
        int len = source.length();
        while (pos < len) {
            char ch = source.charAt(pos);
            if (ch == '}') {
                return pos + 1;
            }
            if (ch == ';') {
                pos = skipCatchTrivia(source, pos + 1);
                continue;
            }
            if (ch == '{') {
                int nestedEnd = findSilentBlockEnd(source, pos + 1, depth + 1, broadCatch);
                if (nestedEnd < 0) {
                    return -1;
                }
                if (nestedEnd >= len) {
                    return len;
                }
                pos = skipCatchTrivia(source, nestedEnd);
                continue;
            }
            int afterSilent = matchSilentCatchStatement(source, pos, broadCatch);
            if (afterSilent > pos) {
                pos = skipCatchTrivia(source, afterSilent);
                continue;
            }
            return -1;
        }
        return -1;
    }

    private static int skipCatchTrivia(String text, int start) {
        int pos = start;
        int len = text.length();
        while (pos < len) {
            char ch = text.charAt(pos);
            if (Character.isWhitespace(ch)) {
                pos++;
            } else if (ch == '/' && pos + 1 < len && (text.charAt(pos + 1) == '/' || text.charAt(pos + 1) == '*')) {
                pos = skipComment(text, pos);
            } else {
                break;
            }
        }
        return pos;
    }

    private static int skipComment(String text, int start) {
        int len = text.length();
        if (text.charAt(start + 1) == '/') {
            int pos = start + 2;
            while (pos < len && text.charAt(pos) != '\n' && text.charAt(pos) != '\r') {
                pos++;
            }
            return pos;
        }
        int end = text.indexOf("*/", start + 2);
        return end < 0 ? len : end + 2;
    }

    private static int skipJavaLiteral(String text, int start) {
        int len = text.length();
        char quote = text.charAt(start);
        if (quote == '"' && start + 2 < len && text.charAt(start + 1) == '"' && text.charAt(start + 2) == '"') {
            int i = start + 3;
            while (i < len) {
                char c = text.charAt(i);
                if (c == '\\' && i + 1 < len) {
                    i += 2;
                } else if (c == '"' && i + 2 < len && text.charAt(i + 1) == '"' && text.charAt(i + 2) == '"') {
                    return i + 3;
                } else {
                    i++;
                }
            }
            return len;
        }
        int i = start + 1;
        while (i < len) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i += 2;
            } else if (c == quote) {
                return i + 1;
            } else {
                i++;
            }
        }
        return len;
    }

    private static int scanJavaIdentifierEnd(String text, int start) {
        int i = start + 1;
        int len = text.length();
        while (i < len && Character.isJavaIdentifierPart(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private static int findMatchingCloseParen(String source, int startAfterOpen) {
        int depth = 1;
        int len = source.length();
        for (int i = startAfterOpen; i < len; ) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < len && (source.charAt(i + 1) == '/' || source.charAt(i + 1) == '*')) {
                i = skipComment(source, i);
                continue;
            }
            if (c == '"' || c == '\'') {
                i = skipJavaLiteral(source, i);
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
            i++;
        }
        return -1;
    }

    private static int matchSilentCatchStatement(String text, int start, boolean broadCatch) {
        int len = text.length();
        if (broadCatch && text.startsWith("continue", start)) {
            int after = start + "continue".length();
            if (after >= len || !Character.isJavaIdentifierPart(text.charAt(after))) {
                int semi = skipCatchTrivia(text, after);
                if (semi < len && text.charAt(semi) == ';') {
                    return semi + 1;
                }
            }
        }
        if (!text.startsWith("return", start)) {
            return -1;
        }
        int afterReturn = start + "return".length();
        if (afterReturn < len && Character.isJavaIdentifierPart(text.charAt(afterReturn))) {
            return -1;
        }
        int pos = skipCatchTrivia(text, afterReturn);
        if (pos < len && text.charAt(pos) == ';') {
            return broadCatch ? pos + 1 : -1;
        }
        int parens = 0;
        while (pos < len && text.charAt(pos) == '(') {
            parens++;
            int afterCast = trySkipCast(text, pos + 1);
            if (afterCast > pos + 1) {
                parens--;
                pos = skipCatchTrivia(text, afterCast);
            } else {
                pos = skipCatchTrivia(text, pos + 1);
            }
        }
        if (pos == afterReturn && parens == 0) {
            return -1;
        }
        int afterExpr = matchWord(text, pos, "null");
        if (afterExpr < 0 && broadCatch) {
            for (String literal : new String[] {"false", "0", "\"\"", "Optional.empty()", "java.util.Optional.empty()", "List.of()", "java.util.List.of()"}) {
                afterExpr = matchLiteralToken(text, pos, literal);
                if (afterExpr > pos) {
                    break;
                }
            }
        }
        if (afterExpr < 0) {
            return -1;
        }
        pos = skipCatchTrivia(text, afterExpr);
        for (int p = 0; p < parens; p++) {
            if (pos >= len || text.charAt(pos) != ')') {
                return -1;
            }
            pos = skipCatchTrivia(text, pos + 1);
        }
        return pos < len && text.charAt(pos) == ';' ? pos + 1 : -1;
    }

    private static int trySkipCast(String text, int startAfterParen) {
        int pos = skipCatchTrivia(text, startAfterParen);
        int len = text.length();
        if (pos >= len || !Character.isJavaIdentifierStart(text.charAt(pos))) {
            return -1;
        }
        while (pos < len && (Character.isJavaIdentifierPart(text.charAt(pos)) || text.charAt(pos) == '.')) {
            pos++;
        }
        pos = skipCatchTrivia(text, pos);
        if (pos >= len || text.charAt(pos) != ')') {
            return -1;
        }
        int afterClose = skipCatchTrivia(text, pos + 1);
        if (afterClose < len && (text.charAt(afterClose) == 'n' || text.charAt(afterClose) == '(')) {
            return afterClose;
        }
        return -1;
    }

    private static int matchWord(String text, int start, String word) {
        if (!text.startsWith(word, start)) {
            return -1;
        }
        int after = start + word.length();
        return after < text.length() && Character.isJavaIdentifierPart(text.charAt(after)) ? -1 : after;
    }

    private static int matchLiteralToken(String text, int start, String token) {
        if (token.indexOf('(') >= 0) {
            int paren = token.indexOf('(');
            String prefix = token.substring(0, paren);
            if (!text.startsWith(prefix, start)) {
                return -1;
            }
            int pos = skipCatchTrivia(text, start + prefix.length());
            if (pos >= text.length() || text.charAt(pos) != '(') {
                return -1;
            }
            pos = skipCatchTrivia(text, pos + 1);
            return pos < text.length() && text.charAt(pos) == ')' ? pos + 1 : -1;
        }
        if ("0".equals(token) || "\"\"".equals(token)) {
            if (!text.startsWith(token, start)) {
                return -1;
            }
            int after = start + token.length();
            return "0".equals(token) && after < text.length() && Character.isJavaIdentifierPart(text.charAt(after)) ? -1 : after;
        }
        return matchWord(text, start, token);
    }

    private static boolean hasOsSniffing(String text) {
        if (OS_SNIFFING_PATTERN.matcher(text).find()) {
            return true;
        }
        String decoded = translateJavaUnicodeEscapes(text);
        if (!decoded.equals(text) && OS_SNIFFING_PATTERN.matcher(decoded).find()) {
            return true;
        }
        String folded = foldJavaStringExpressions(decoded);
        return !folded.equals(decoded) && OS_SNIFFING_PATTERN.matcher(folded).find();
    }

    private static String translateJavaUnicodeEscapes(String source) {
        if (!source.contains("\\u")) {
            return source;
        }
        StringBuilder out = new StringBuilder(source.length());
        int len = source.length();
        for (int i = 0; i < len; i++) {
            char c = source.charAt(i);
            if (c == '\\') {
                if (i + 1 < len && source.charAt(i + 1) == '\\') {
                    out.append("\\\\");
                    i++;
                    continue;
                }
                int u = i + 1;
                while (u < len && source.charAt(u) == 'u') {
                    u++;
                }
                if (u > i + 1 && u + 4 <= len) {
                    int value = parseAsciiHex4(source, u);
                    if (value >= 0) {
                        out.append((char) value);
                        i = u + 3;
                        continue;
                    }
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    private static int parseAsciiHex4(String text, int start) {
        int value = 0;
        for (int i = 0; i < 4; i++) {
            char ch = text.charAt(start + i);
            int digit;
            if (ch >= '0' && ch <= '9') {
                digit = ch - '0';
            } else if (ch >= 'a' && ch <= 'f') {
                digit = 10 + (ch - 'a');
            } else if (ch >= 'A' && ch <= 'F') {
                digit = 10 + (ch - 'A');
            } else {
                return -1;
            }
            value = (value << 4) | digit;
        }
        return value;
    }

    /**
     * Folds Java/Kotlin comments, text blocks, unlimited {@code +} string/char concatenations, {@code .concat(...)},
     * {@code String.join(...)}, and {@code new char[]{...}} expressions into quoted literals in a single linear pass.
     */
    private static String foldJavaStringExpressions(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int len = source.length();
        int i = 0;
        while (i < len) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < len && (source.charAt(i + 1) == '/' || source.charAt(i + 1) == '*')) {
                i = skipComment(source, i);
                out.append(' ');
                continue;
            }
            if (c == 'S' && source.startsWith("String", i) && isWordBoundaryBefore(source, i)) {
                StringBuilder joined = new StringBuilder();
                int joinEnd = tryReadStringJoin(source, i, joined);
                if (joinEnd > i) {
                    appendQuoted(out, joined.toString());
                    i = joinEnd;
                    continue;
                }
                StringBuilder formatted = new StringBuilder();
                int fmtEnd = tryReadStringFormat(source, i, formatted);
                if (fmtEnd > i) {
                    appendQuoted(out, formatted.toString());
                    i = fmtEnd;
                    continue;
                }
            }
            if (c == 'n' && source.startsWith("new", i) && isWordBoundaryBefore(source, i)) {
                StringBuilder chars = new StringBuilder();
                int arrayEnd = tryReadCharArrayLiteral(source, i, chars);
                if (arrayEnd > i) {
                    appendQuoted(out, chars.toString());
                    i = arrayEnd;
                    continue;
                }
                StringBuilder built = new StringBuilder();
                int sbEnd = tryReadStringBuilderChain(source, i, built);
                if (sbEnd > i) {
                    appendQuoted(out, built.toString());
                    i = sbEnd;
                    continue;
                }
            }
            if (c == '"' || c == '\'' || c == '(') {
                StringBuilder folded = new StringBuilder();
                int exprEnd = readFoldedStringChain(source, i, folded);
                if (exprEnd > i) {
                    appendQuoted(out, folded.toString());
                    i = exprEnd;
                    continue;
                }
                if (c == '"' || c == '\'') {
                    int litEnd = skipJavaLiteral(source, i);
                    out.append(source, i, litEnd);
                    i = litEnd;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static void appendQuoted(StringBuilder out, String value) {
        out.append('"').append(value).append('"');
    }

    private static boolean isWordBoundaryBefore(String source, int index) {
        return index == 0 || !Character.isJavaIdentifierPart(source.charAt(index - 1));
    }

    private static int readFoldedStringChain(String source, int start, StringBuilder out) {
        int cursor;
        int len = source.length();
        if (start < len && source.charAt(start) == '(') {
            StringBuilder inner = new StringBuilder();
            int innerEnd = readFoldedStringChain(source, skipCatchTrivia(source, start + 1), inner);
            if (innerEnd <= start + 1) {
                return -1;
            }
            int close = skipCatchTrivia(source, innerEnd);
            if (close >= len || source.charAt(close) != ')') {
                return -1;
            }
            out.append(inner);
            cursor = close + 1;
        } else {
            StringBuilder first = new StringBuilder();
            int next = readSingleStringOrCharLiteral(source, start, first);
            if (next <= start) {
                return -1;
            }
            boolean isTextBlock = source.startsWith("\"\"\"", start);
            out.append(isTextBlock ? first.toString().strip() : first.toString());
            cursor = next;
        }
        while (cursor < len) {
            int probe = skipCatchTrivia(source, cursor);
            if (probe < len && source.charAt(probe) == '+') {
                int rhs = skipCatchTrivia(source, probe + 1);
                StringBuilder part = new StringBuilder();
                int rhsEnd = readFoldedAtom(source, rhs, part);
                if (rhsEnd > rhs) {
                    out.append(part);
                    cursor = rhsEnd;
                    continue;
                }
                break;
            }
            if (probe < len && source.charAt(probe) == '.') {
                int m = skipCatchTrivia(source, probe + 1);
                if (source.startsWith("concat", m) && (m + 6 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 6)))) {
                    int open = skipCatchTrivia(source, m + 6);
                    if (open < len && source.charAt(open) == '(') {
                        int arg = skipCatchTrivia(source, open + 1);
                        StringBuilder part = new StringBuilder();
                        int argEnd = readFoldedStringChain(source, arg, part);
                        if (argEnd > arg) {
                            int close = skipCatchTrivia(source, argEnd);
                            if (close < len && source.charAt(close) == ')') {
                                out.append(part);
                                cursor = close + 1;
                                continue;
                            }
                        }
                    }
                } else if (source.startsWith("formatted", m) && (m + 9 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 9)))) {
                    int open = skipCatchTrivia(source, m + 9);
                    if (open < len && source.charAt(open) == '(') {
                        StringBuilder formatted = new StringBuilder();
                        int endFmt = readSimpleFormatArgs(source, out.toString(), open + 1, formatted);
                        if (endFmt > open + 1) {
                            out.setLength(0);
                            out.append(formatted);
                            cursor = endFmt;
                            continue;
                        }
                    }
                } else if (source.startsWith("toLowerCase", m) && (m + 11 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 11)))) {
                    int open = skipCatchTrivia(source, m + 11);
                    if (open < len && source.charAt(open) == '(') {
                        int close = findMatchingCloseParen(source, open + 1);
                        if (close > open) {
                            String lowered = out.toString().toLowerCase(Locale.ROOT);
                            out.setLength(0);
                            out.append(lowered);
                            cursor = close;
                            continue;
                        }
                    }
                }
            }
            break;
        }
        return cursor;
    }

    private static int readFoldedAtom(String source, int start, StringBuilder out) {
        if (start < source.length() && source.charAt(start) == '(') {
            int end = readFoldedStringChain(source, skipCatchTrivia(source, start + 1), out);
            if (end <= start + 1) {
                return -1;
            }
            int close = skipCatchTrivia(source, end);
            return close < source.length() && source.charAt(close) == ')' ? close + 1 : -1;
        }
        StringBuilder part = new StringBuilder();
        int end = readSingleStringOrCharLiteral(source, start, part);
        if (end > start) {
            out.append(source.startsWith("\"\"\"", start) ? part.toString().strip() : part.toString());
            return end;
        }
        return -1;
    }

    private static int tryReadStringFormat(String source, int start, StringBuilder out) {
        int len = source.length();
        int i = skipCatchTrivia(source, start + "String".length());
        if (i >= len || source.charAt(i) != '.') {
            return -1;
        }
        i = skipCatchTrivia(source, i + 1);
        if (!source.startsWith("format", i) || (i + 6 < len && Character.isJavaIdentifierPart(source.charAt(i + 6)))) {
            return -1;
        }
        i = skipCatchTrivia(source, i + 6);
        if (i >= len || source.charAt(i) != '(') {
            return -1;
        }
        i = skipCatchTrivia(source, i + 1);
        StringBuilder template = new StringBuilder();
        int afterTemplate = readFoldedStringChain(source, i, template);
        if (afterTemplate <= i) {
            // Skip optional Locale argument
            int comma = i;
            int depth = 0;
            while (comma < len) {
                char ch = source.charAt(comma);
                if (ch == '(') depth++;
                else if (ch == ')') {
                    if (depth == 0) return -1;
                    depth--;
                } else if (ch == ',' && depth == 0) {
                    break;
                }
                comma++;
            }
            if (comma >= len || source.charAt(comma) != ',') {
                return -1;
            }
            i = skipCatchTrivia(source, comma + 1);
            afterTemplate = readFoldedStringChain(source, i, template);
            if (afterTemplate <= i) {
                return -1;
            }
        }
        int next = skipCatchTrivia(source, afterTemplate);
        if (next < len && source.charAt(next) == ',') {
            return readSimpleFormatArgs(source, template.toString(), next + 1, out);
        }
        if (next < len && source.charAt(next) == ')') {
            out.append(template);
            return next + 1;
        }
        return -1;
    }

    private static int readSimpleFormatArgs(String source, String template, int start, StringBuilder out) {
        int len = source.length();
        int i = skipCatchTrivia(source, start);
        List<String> args = new ArrayList<>();
        while (i < len && source.charAt(i) != ')') {
            StringBuilder arg = new StringBuilder();
            int afterArg = readFoldedStringChain(source, i, arg);
            if (afterArg <= i) {
                return -1;
            }
            args.add(arg.toString());
            i = skipCatchTrivia(source, afterArg);
            if (i < len && source.charAt(i) == ',') {
                i = skipCatchTrivia(source, i + 1);
            } else {
                break;
            }
        }
        if (i >= len || source.charAt(i) != ')') {
            return -1;
        }
        int argIdx = 0;
        for (int p = 0; p < template.length(); p++) {
            char ch = template.charAt(p);
            if (ch == '%' && p + 1 < template.length() && template.charAt(p + 1) == 's' && argIdx < args.size()) {
                out.append(args.get(argIdx++));
                p++;
            } else if (ch == '%' && p + 1 < template.length() && template.charAt(p + 1) == '%') {
                out.append('%');
                p++;
            } else {
                out.append(ch);
            }
        }
        return i + 1;
    }

    private static int tryReadStringBuilderChain(String source, int start, StringBuilder out) {
        int len = source.length();
        int i = skipCatchTrivia(source, start + 3);
        String type;
        if (source.startsWith("StringBuilder", i)) {
            type = "StringBuilder";
        } else if (source.startsWith("StringBuffer", i)) {
            type = "StringBuffer";
        } else {
            return -1;
        }
        i = skipCatchTrivia(source, i + type.length());
        if (i >= len || source.charAt(i) != '(') {
            return -1;
        }
        i = skipCatchTrivia(source, i + 1);
        if (i < len && source.charAt(i) != ')') {
            int afterInit = readFoldedStringChain(source, i, out);
            if (afterInit <= i) {
                return -1;
            }
            i = skipCatchTrivia(source, afterInit);
        }
        if (i >= len || source.charAt(i) != ')') {
            return -1;
        }
        int cursor = i + 1;
        boolean sawAppend = false;
        while (cursor < len) {
            int dot = skipCatchTrivia(source, cursor);
            if (dot >= len || source.charAt(dot) != '.') {
                break;
            }
            int m = skipCatchTrivia(source, dot + 1);
            if (!source.startsWith("append", m) || (m + 6 < len && Character.isJavaIdentifierPart(source.charAt(m + 6)))) {
                break;
            }
            int open = skipCatchTrivia(source, m + 6);
            if (open >= len || source.charAt(open) != '(') {
                break;
            }
            StringBuilder part = new StringBuilder();
            int afterArg = readFoldedStringChain(source, skipCatchTrivia(source, open + 1), part);
            if (afterArg <= open + 1) {
                break;
            }
            int close = skipCatchTrivia(source, afterArg);
            if (close >= len || source.charAt(close) != ')') {
                break;
            }
            out.append(part);
            sawAppend = true;
            cursor = close + 1;
        }
        return sawAppend || !out.isEmpty() ? cursor : -1;
    }

    private static int readSingleStringOrCharLiteral(String source, int start, StringBuilder out) {
        int len = source.length();
        if (start >= len) {
            return -1;
        }
        char quote = source.charAt(start);
        if (quote != '"' && quote != '\'') {
            return -1;
        }
        if (quote == '"' && start + 2 < len && source.charAt(start + 1) == '"' && source.charAt(start + 2) == '"') {
            int i = start + 3;
            if (i < len && source.charAt(i) == '\r') {
                i++;
            }
            if (i < len && source.charAt(i) == '\n') {
                i++;
            }
            while (i < len) {
                char c = source.charAt(i);
                if (c == '\\' && i + 1 < len) {
                    out.append(source.charAt(i + 1));
                    i += 2;
                } else if (c == '"' && i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                    return i + 3;
                } else {
                    out.append(c);
                    i++;
                }
            }
            return -1;
        }
        int i = start + 1;
        while (i < len) {
            char c = source.charAt(i);
            if (c == '\\' && i + 1 < len) {
                out.append(source.charAt(i + 1));
                i += 2;
            } else if (c == quote) {
                return i + 1;
            } else {
                out.append(c);
                i++;
            }
        }
        return -1;
    }

    private static int tryReadStringJoin(String source, int start, StringBuilder out) {
        int len = source.length();
        int i = skipCatchTrivia(source, start + "String".length());
        if (i >= len || source.charAt(i) != '.') {
            return -1;
        }
        i = skipCatchTrivia(source, i + 1);
        if (!source.startsWith("join", i) || (i + 4 < len && Character.isJavaIdentifierPart(source.charAt(i + 4)))) {
            return -1;
        }
        i = skipCatchTrivia(source, i + 4);
        if (i >= len || source.charAt(i) != '(') {
            return -1;
        }
        i = skipCatchTrivia(source, i + 1);
        StringBuilder delimiter = new StringBuilder();
        int afterDelim = readFoldedStringChain(source, i, delimiter);
        if (afterDelim <= i) {
            return -1;
        }
        i = skipCatchTrivia(source, afterDelim);
        if (i >= len || source.charAt(i) != ',') {
            return -1;
        }
        i = skipCatchTrivia(source, i + 1);
        int innerClose = -1;
        int wrapperEnd = trySkipJoinWrapper(source, i);
        if (wrapperEnd > i) {
            innerClose = source.charAt(wrapperEnd - 1) == '{' ? '}' : ')';
            i = skipCatchTrivia(source, wrapperEnd);
        }
        List<String> parts = new ArrayList<>();
        while (i < len && source.charAt(i) != ')' && source.charAt(i) != '}') {
            StringBuilder part = new StringBuilder();
            int afterPart = readFoldedStringChain(source, i, part);
            if (afterPart <= i) {
                return -1;
            }
            parts.add(part.toString());
            i = skipCatchTrivia(source, afterPart);
            if (i < len && source.charAt(i) == ',') {
                i = skipCatchTrivia(source, i + 1);
            } else {
                break;
            }
        }
        if (innerClose >= 0) {
            if (i >= len || source.charAt(i) != innerClose) {
                return -1;
            }
            i = skipCatchTrivia(source, i + 1);
        }
        if (i >= len || source.charAt(i) != ')' || parts.isEmpty()) {
            return -1;
        }
        out.append(String.join(delimiter.toString(), parts));
        return i + 1;
    }

    private static int trySkipJoinWrapper(String source, int start) {
        int i = start;
        if (source.startsWith("java.util.", i)) {
            i += "java.util.".length();
        }
        if (source.startsWith("List", i) || source.startsWith("Set", i)) {
            int typeLen = source.startsWith("List", i) ? 4 : 3;
            int dot = skipCatchTrivia(source, i + typeLen);
            if (dot < source.length() && source.charAt(dot) == '.') {
                int m = skipCatchTrivia(source, dot + 1);
                if (source.startsWith("of", m)) {
                    int open = skipCatchTrivia(source, m + 2);
                    if (open < source.length() && source.charAt(open) == '(') {
                        return open + 1;
                    }
                }
            }
        }
        if (source.startsWith("Arrays", i)) {
            int dot = skipCatchTrivia(source, i + 6);
            if (dot < source.length() && source.charAt(dot) == '.') {
                int m = skipCatchTrivia(source, dot + 1);
                if (source.startsWith("asList", m)) {
                    int open = skipCatchTrivia(source, m + 6);
                    if (open < source.length() && source.charAt(open) == '(') {
                        return open + 1;
                    }
                }
            }
        }
        if (source.startsWith("new", start)) {
            int p = skipCatchTrivia(source, start + 3);
            if (source.startsWith("java.lang.", p)) {
                p += "java.lang.".length();
            }
            if (source.startsWith("String", p)) {
                p = skipCatchTrivia(source, p + 6);
                if (p < source.length() && source.charAt(p) == '[') {
                    p = skipCatchTrivia(source, p + 1);
                    if (p < source.length() && source.charAt(p) == ']') {
                        p = skipCatchTrivia(source, p + 1);
                        if (p < source.length() && source.charAt(p) == '{') {
                            return p + 1;
                        }
                    }
                }
            }
        }
        return -1;
    }

    private static int tryReadCharArrayLiteral(String source, int start, StringBuilder out) {
        int len = source.length();
        int i = skipCatchTrivia(source, start + 3);
        if (!source.startsWith("char", i) || (i + 4 < len && Character.isJavaIdentifierPart(source.charAt(i + 4)))) {
            return -1;
        }
        i = skipCatchTrivia(source, i + 4);
        if (i >= len || source.charAt(i) != '[') {
            return -1;
        }
        i = skipCatchTrivia(source, i + 1);
        if (i >= len || source.charAt(i) != ']') {
            return -1;
        }
        i = skipCatchTrivia(source, i + 1);
        if (i >= len || source.charAt(i) != '{') {
            return -1;
        }
        i = skipCatchTrivia(source, i + 1);
        while (i < len && source.charAt(i) != '}') {
            if (source.charAt(i) != '\'') {
                return -1;
            }
            StringBuilder ch = new StringBuilder();
            int afterCh = readSingleStringOrCharLiteral(source, i, ch);
            if (afterCh <= i || ch.length() != 1) {
                return -1;
            }
            out.append(ch);
            i = skipCatchTrivia(source, afterCh);
            if (i < len && source.charAt(i) == ',') {
                i = skipCatchTrivia(source, i + 1);
            } else {
                break;
            }
        }
        if (i >= len || source.charAt(i) != '}' || out.isEmpty()) {
            return -1;
        }
        return i + 1;
    }

    /**
     * A-DIR (Principles 3.2), A-LOMBOK (8.2) and A-REFLECT (8.2) in the build file of one module. {@code module} is the name without the opermand- prefix;
     * a null module is the root build or settings file (no project dependencies to check).
     */
    List<Violation> scanBuildFile(Path buildFile, String module) {
        String text;
        try {
            text = Files.readString(buildFile);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + buildFile, e);
        }
        List<Violation> violations = new ArrayList<>();
        String codeOnly = stripCommentsTrim(text);
        if (hasOsSniffing(codeOnly)) {
            violations.add(new Violation(RuleIds.OS, buildFile, "uses OS name/platform sniffing instead of capability detection (Principles 1.1)"));
        }
        if (codeOnly.toLowerCase(Locale.ROOT).contains("lombok")) {
            violations.add(new Violation(RuleIds.LOMBOK, buildFile, "mentions lombok (Principles 8.2)"));
        }
        for (String flag : Set.of("add-opens", "add-exports", "enable-preview")) {
            if (codeOnly.contains(flag)) {
                violations.add(new Violation(RuleIds.REFLECT, buildFile, "uses " + flag + " (Principles 8.1, 8.2)"));
            }
        }
        if (BUILD_PROCESS_PATTERN.matcher(codeOnly).find()) {
            violations.add(new Violation(RuleIds.PROCESS, buildFile, "spawns a local process directly from a build script (Principles 1.1)"));
        }
        if (module != null && table.mayUse().containsKey(module)) {
            boolean[] masked = buildNonCodeMask(text);
            checkProjectDependencyCalls(text, masked, module, buildFile, violations);
            checkTypesafeProjectDependencies(text, masked, module, buildFile, violations);
        }
        return violations;
    }

    private void checkProjectDependencyCalls(String text, boolean[] masked, String module, Path buildFile, List<Violation> violations) {
        Matcher matcher = PROJECT_CALL.matcher(text);
        while (matcher.find()) {
            int openEnd = matcher.end();
            if (openEnd <= text.length() && masked[matcher.start()]) {
                continue;
            }
            int closeAfter = findMatchingCloseParen(text, openEnd);
            int argEnd = closeAfter < 0 ? text.length() : closeAfter - 1;
            String argsBody = text.substring(openEnd, argEnd);
            String trimmedArgs = stripCommentsTrim(argsBody);
            Matcher mapPathMatcher = MAP_OF_PATH_PREFIX.matcher(trimmedArgs);
            if (mapPathMatcher.lookingAt() && trimmedArgs.endsWith(")")) {
                String resolved = resolveProjectArgPath(trimmedArgs.substring(mapPathMatcher.end(), trimmedArgs.length() - 1));
                if (resolved != null && !table.mayUse().get(module).contains(resolved)) {
                    violations.add(new Violation(RuleIds.DIR, buildFile, "opermand-" + module + " depends on opermand-" + resolved + " (Principles 3.2)"));
                }
                continue;
            }
            List<String> args = splitTopLevelArgs(argsBody);
            for (int idx = 0; idx < args.size(); idx++) {
                String arg = stripCommentsTrim(args.get(idx));
                if (idx == 0 || arg.startsWith("path")) {
                    String used = resolveProjectArgPath(arg);
                    if (used != null) {
                        if (!table.mayUse().get(module).contains(used)) {
                            violations.add(new Violation(RuleIds.DIR, buildFile, "opermand-" + module + " depends on opermand-" + used + " (Principles 3.2)"));
                        }
                        break;
                    }
                }
            }
        }
    }

    private static String resolveProjectArgPath(String rawArg) {
        String arg = rawArg.trim();
        Matcher argMatcher = PROJECT_ARG_PATH.matcher(arg);
        if (argMatcher.matches()) {
            return argMatcher.group(1);
        }
        if (arg.startsWith("path")) {
            int eq = arg.indexOf('=');
            if (eq >= 0) {
                arg = arg.substring(eq + 1).trim();
            }
        }
        StringBuilder folded = new StringBuilder();
        int end = readFoldedStringChain(arg, 0, folded);
        if (end > 0 && skipCatchTrivia(arg, end) == arg.length()) {
            String value = folded.toString();
            if (value.startsWith(":opermand-")) {
                return value.substring(":opermand-".length());
            }
        }
        return null;
    }

    private static boolean[] buildNonCodeMask(String text) {
        boolean[] mask = new boolean[text.length()];
        int i = 0;
        int len = text.length();
        while (i < len) {
            char c = text.charAt(i);
            if (c == '/' && i + 1 < len && (text.charAt(i + 1) == '/' || text.charAt(i + 1) == '*')) {
                int end = skipComment(text, i);
                java.util.Arrays.fill(mask, i, Math.min(end, len), true);
                i = end;
            } else if (c == '"' || c == '\'') {
                int end = skipJavaLiteral(text, i);
                java.util.Arrays.fill(mask, i, Math.min(end, len), true);
                i = end;
            } else {
                i++;
            }
        }
        return mask;
    }

    private static List<String> splitTopLevelArgs(String argsBody) {
        List<String> args = new ArrayList<>();
        int len = argsBody.length();
        int start = 0;
        int depth = 0;
        for (int i = 0; i < len; ) {
            char c = argsBody.charAt(i);
            if (c == '/' && i + 1 < len && (argsBody.charAt(i + 1) == '/' || argsBody.charAt(i + 1) == '*')) {
                i = skipComment(argsBody, i);
                continue;
            }
            if (c == '"' || c == '\'') {
                i = skipJavaLiteral(argsBody, i);
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')' && depth > 0) {
                depth--;
            } else if (c == ',' && depth == 0) {
                args.add(argsBody.substring(start, i));
                start = i + 1;
            }
            i++;
        }
        args.add(argsBody.substring(start));
        return args;
    }

    private static String stripCommentsTrim(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int len = text.length();
        for (int i = 0; i < len; ) {
            char c = text.charAt(i);
            if (c == '/' && i + 1 < len && (text.charAt(i + 1) == '/' || text.charAt(i + 1) == '*')) {
                i = skipComment(text, i);
                out.append(' ');
            } else if (c == '"' || c == '\'') {
                int end = skipJavaLiteral(text, i);
                out.append(text, i, end);
                i = end;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString().trim();
    }

    private void checkTypesafeProjectDependencies(String text, boolean[] masked, String module, Path buildFile, List<Violation> violations) {
        Matcher matcher = TYPESAFE_PROJECT_DEPENDENCY.matcher(text);
        while (matcher.find()) {
            if (masked[matcher.start()]) {
                continue;
            }
            String used = camelToKebab(matcher.group(1));
            if (!table.mayUse().get(module).contains(used)) {
                violations.add(new Violation(RuleIds.DIR, buildFile, "opermand-" + module + " depends on opermand-" + used + " (Principles 3.2)"));
            }
        }
    }

    private static String camelToKebab(String value) {
        StringBuilder out = new StringBuilder(value.length() + 4);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (i > 0 && Character.isUpperCase(c)) {
                out.append('-');
            }
            out.append(Character.toLowerCase(c));
        }
        return out.toString();
    }
}
