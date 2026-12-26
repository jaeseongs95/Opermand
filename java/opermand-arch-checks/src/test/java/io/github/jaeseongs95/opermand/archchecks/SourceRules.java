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
                if (hasOsSniffing(text)) {
                    violations.add(new Violation(RuleIds.OS, file, "uses OS name/platform sniffing instead of capability detection (Principles 1.1)"));
                }
                if (mainTree && text.indexOf("lombok") >= 0 && LOMBOK_PATTERN.matcher(stripCommentsTrim(text)).find()) {
                    violations.add(new Violation(RuleIds.LOMBOK, file, "refers to lombok (Principles 8.2)"));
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
                    int openBrace = findCatchOpenBrace(source, end);
                    if (openBrace >= 0 && isSilentCatchBody(source, openBrace + 1)) {
                        return true;
                    }
                    if (openBrace >= 0) {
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

    private static int findCatchOpenBrace(String source, int afterCatch) {
        int pos = skipCatchTrivia(source, afterCatch);
        if (pos >= source.length() || source.charAt(pos) != '(') {
            return -1;
        }
        int afterParams = findMatchingCloseParen(source, pos + 1);
        if (afterParams < 0) {
            return -1;
        }
        pos = skipCatchTrivia(source, afterParams);
        return pos < source.length() && source.charAt(pos) == '{' ? pos : -1;
    }

    private static boolean isSilentCatchBody(String source, int start) {
        return findSilentBlockEnd(source, start, 0) >= 0;
    }

    private static int findSilentBlockEnd(String source, int start, int depth) {
        if (depth > MAX_CATCH_NESTING_DEPTH) {
            return -1;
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
                int nestedEnd = findSilentBlockEnd(source, pos + 1, depth + 1);
                if (nestedEnd < 0) {
                    return -1;
                }
                pos = skipCatchTrivia(source, nestedEnd);
                continue;
            }
            int afterReturnNull = matchReturnNullStatement(source, pos);
            if (afterReturnNull > pos) {
                pos = skipCatchTrivia(source, afterReturnNull);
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

    private static int matchReturnNullStatement(String text, int start) {
        int len = text.length();
        if (!text.startsWith("return", start)) {
            return -1;
        }
        int afterReturn = start + "return".length();
        if (afterReturn < len && Character.isJavaIdentifierPart(text.charAt(afterReturn))) {
            return -1;
        }
        int pos = skipCatchTrivia(text, afterReturn);
        int parens = 0;
        while (pos < len && text.charAt(pos) == '(') {
            parens++;
            pos = skipCatchTrivia(text, pos + 1);
        }
        if (pos == afterReturn && parens == 0) {
            return -1;
        }
        if (!text.startsWith("null", pos)) {
            return -1;
        }
        int afterNull = pos + "null".length();
        if (afterNull < len && Character.isJavaIdentifierPart(text.charAt(afterNull))) {
            return -1;
        }
        pos = skipCatchTrivia(text, afterNull);
        for (int p = 0; p < parens; p++) {
            if (pos >= len || text.charAt(pos) != ')') {
                return -1;
            }
            pos = skipCatchTrivia(text, pos + 1);
        }
        return pos < len && text.charAt(pos) == ';' ? pos + 1 : -1;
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
            }
            if (c == 'n' && source.startsWith("new", i) && isWordBoundaryBefore(source, i)) {
                StringBuilder chars = new StringBuilder();
                int arrayEnd = tryReadCharArrayLiteral(source, i, chars);
                if (arrayEnd > i) {
                    appendQuoted(out, chars.toString());
                    i = arrayEnd;
                    continue;
                }
            }
            if (c == '"' || c == '\'') {
                StringBuilder folded = new StringBuilder();
                int exprEnd = readFoldedStringChain(source, i, folded);
                if (exprEnd > i) {
                    appendQuoted(out, folded.toString());
                    i = exprEnd;
                    continue;
                }
                int litEnd = skipJavaLiteral(source, i);
                out.append(source, i, litEnd);
                i = litEnd;
                continue;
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
        StringBuilder first = new StringBuilder();
        int next = readSingleStringOrCharLiteral(source, start, first);
        if (next <= start) {
            return -1;
        }
        boolean isTextBlock = source.startsWith("\"\"\"", start);
        String firstValue = isTextBlock ? first.toString().strip() : first.toString();
        out.append(firstValue);
        int cursor = next;
        int len = source.length();
        while (cursor < len) {
            int probe = skipCatchTrivia(source, cursor);
            if (probe < len && source.charAt(probe) == '+') {
                int rhs = skipCatchTrivia(source, probe + 1);
                StringBuilder part = new StringBuilder();
                int rhsEnd = readSingleStringOrCharLiteral(source, rhs, part);
                if (rhsEnd > rhs) {
                    boolean rhsTextBlock = source.startsWith("\"\"\"", rhs);
                    out.append(rhsTextBlock ? part.toString().strip() : part.toString());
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
                }
            }
            break;
        }
        return cursor;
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
        if (source.startsWith("List", i)) {
            int dot = skipCatchTrivia(source, i + 4);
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
        if (hasOsSniffing(text)) {
            violations.add(new Violation(RuleIds.OS, buildFile, "uses OS name/platform sniffing instead of capability detection (Principles 1.1)"));
        }
        if (text.toLowerCase(Locale.ROOT).contains("lombok")) {
            violations.add(new Violation(RuleIds.LOMBOK, buildFile, "mentions lombok (Principles 8.2)"));
        }
        for (String flag : Set.of("add-opens", "enable-preview")) {
            if (text.contains(flag)) {
                violations.add(new Violation(RuleIds.REFLECT, buildFile, "uses " + flag + " (Principles 8.1, 8.2)"));
            }
        }
        if (module != null && table.mayUse().containsKey(module)) {
            checkProjectDependencyCalls(text, module, buildFile, violations);
            checkTypesafeProjectDependencies(text, module, buildFile, violations);
        }
        return violations;
    }

    private void checkProjectDependencyCalls(String text, String module, Path buildFile, List<Violation> violations) {
        Matcher matcher = PROJECT_CALL.matcher(text);
        while (matcher.find()) {
            int openEnd = matcher.end();
            if (openEnd <= text.length() && isInsideCommentOrString(text, matcher.start())) {
                continue;
            }
            int closeAfter = findMatchingCloseParen(text, openEnd);
            int argEnd = closeAfter < 0 ? text.length() : closeAfter - 1;
            String argsBody = text.substring(openEnd, argEnd);
            List<String> args = splitTopLevelArgs(argsBody);
            for (int idx = 0; idx < args.size(); idx++) {
                String arg = stripCommentsTrim(args.get(idx));
                if (idx == 0 || arg.startsWith("path")) {
                    Matcher argMatcher = PROJECT_ARG_PATH.matcher(arg);
                    if (argMatcher.matches()) {
                        String used = argMatcher.group(1);
                        if (!table.mayUse().get(module).contains(used)) {
                            violations.add(new Violation(RuleIds.DIR, buildFile, "opermand-" + module + " depends on opermand-" + used + " (Principles 3.2)"));
                        }
                        break;
                    }
                }
            }
        }
    }

    private static boolean isInsideCommentOrString(String text, int targetIndex) {
        int i = 0;
        while (i < targetIndex) {
            char c = text.charAt(i);
            if (c == '/' && i + 1 < text.length() && (text.charAt(i + 1) == '/' || text.charAt(i + 1) == '*')) {
                int end = skipComment(text, i);
                if (targetIndex < end) {
                    return true;
                }
                i = end;
            } else if (c == '"' || c == '\'') {
                int end = skipJavaLiteral(text, i);
                if (targetIndex < end) {
                    return true;
                }
                i = end;
            } else {
                i++;
            }
        }
        return false;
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

    private void checkTypesafeProjectDependencies(String text, String module, Path buildFile, List<Violation> violations) {
        Matcher matcher = TYPESAFE_PROJECT_DEPENDENCY.matcher(text);
        while (matcher.find()) {
            if (isInsideCommentOrString(text, matcher.start())) {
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
