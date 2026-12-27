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
        "\\bProcessBuilder\\b|\\bRuntime\\s*\\.\\s*getRuntime\\s*\\(\\s*\\)\\s*\\.\\s*exec\\b"
    );
    private static final Pattern BUILD_RUNTIME_GET = Pattern.compile(
        "\\bRuntime\\s*\\.\\s*getRuntime\\s*\\(\\s*\\)"
    );
    private static final Pattern BUILD_EXEC_CALL = Pattern.compile(
        "\\.\\s*exec\\s*\\("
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
                // JLS 3.3: translate Unicode escapes BEFORE lexical comment/literal scanning.
                String translated = JavaSourceText.translateJavaUnicodeEscapes(text);
                String commentStripped = stripCommentsTrim(translated);
                if (hasOsSniffing(commentStripped)) {
                    violations.add(new Violation(RuleIds.OS, file, "uses OS name/platform sniffing instead of capability detection (Principles 1.1)"));
                }
                if (LOMBOK_PATTERN.matcher(commentStripped).find()) {
                    violations.add(new Violation(RuleIds.LOMBOK, file, "refers to lombok (Principles 8.2)"));
                }
                if (DYNAMIC_EXEC_PATTERN.matcher(commentStripped).find()) {
                    violations.add(new Violation(RuleIds.DYNAMIC_EXEC, file, "uses dynamic script or expression evaluation (Principles 6)"));
                }
                if (mainTree && hasSwallowedCatch(translated)) {
                    violations.add(new Violation(RuleIds.SWALLOWED_CATCH, file, "has an empty or silent catch block (Principles 6)"));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the sources under " + sources, e);
        }
    }

    private static boolean hasSwallowedCatch(String text) {
        String source = JavaSourceText.translateJavaUnicodeEscapes(text);
        int len = source.length();
        for (int i = 0; i < len; ) {
            char ch = source.charAt(i);
            if (ch == '/' && i + 1 < len && (source.charAt(i + 1) == '/' || source.charAt(i + 1) == '*')) {
                i = JavaSourceText.skipComment(source, i);
                continue;
            }
            if (ch == '"' || ch == '\'') {
                i = JavaSourceText.skipJavaLiteral(source, i);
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
        int pos = JavaSourceText.skipJavaTrivia(source, afterCatch);
        if (pos >= source.length() || source.charAt(pos) != '(') {
            return null;
        }
        int afterParams = JavaSourceText.findMatchingCloseParen(source, pos + 1);
        if (afterParams < 0) {
            return null;
        }
        int openBrace = JavaSourceText.skipJavaTrivia(source, afterParams);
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
        int pos = JavaSourceText.skipJavaTrivia(source, start);
        int len = source.length();
        while (pos < len) {
            char ch = source.charAt(pos);
            if (ch == '}') {
                return pos + 1;
            }
            if (ch == ';') {
                pos = JavaSourceText.skipJavaTrivia(source, pos + 1);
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
                pos = JavaSourceText.skipJavaTrivia(source, nestedEnd);
                continue;
            }
            int afterSilent = matchSilentCatchStatement(source, pos, broadCatch);
            if (afterSilent > pos) {
                pos = JavaSourceText.skipJavaTrivia(source, afterSilent);
                continue;
            }
            return -1;
        }
        return -1;
    }

    private static int scanJavaIdentifierEnd(String text, int start) {
        int i = start + 1;
        int len = text.length();
        while (i < len && Character.isJavaIdentifierPart(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private static int matchSilentCatchStatement(String text, int start, boolean broadCatch) {
        int len = text.length();
        if (broadCatch) {
            for (String kw : new String[] {"continue", "break"}) {
                if (text.startsWith(kw, start)) {
                    int after = start + kw.length();
                    if (after >= len || !Character.isJavaIdentifierPart(text.charAt(after))) {
                        int pos = JavaSourceText.skipJavaTrivia(text, after);
                        if (pos < len && Character.isJavaIdentifierStart(text.charAt(pos))) {
                            pos = JavaSourceText.skipJavaTrivia(text, scanJavaIdentifierEnd(text, pos));
                        }
                        if (pos < len && text.charAt(pos) == ';') {
                            return pos + 1;
                        }
                    }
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
        int pos = JavaSourceText.skipJavaTrivia(text, afterReturn);
        if (pos < len && text.charAt(pos) == ';') {
            return broadCatch ? pos + 1 : -1;
        }
        int parens = 0;
        while (pos < len && text.charAt(pos) == '(') {
            parens++;
            int afterCast = trySkipCast(text, pos + 1);
            if (afterCast > pos + 1) {
                parens--;
                pos = JavaSourceText.skipJavaTrivia(text, afterCast);
            } else {
                pos = JavaSourceText.skipJavaTrivia(text, pos + 1);
            }
        }
        if (pos == afterReturn && parens == 0) {
            return -1;
        }
        int afterExpr = matchWord(text, pos, "null");
        if (afterExpr < 0 && broadCatch) {
            afterExpr = matchSilentReturnValue(text, pos);
        }
        if (afterExpr < 0) {
            return -1;
        }
        pos = JavaSourceText.skipJavaTrivia(text, afterExpr);
        for (int p = 0; p < parens; p++) {
            if (pos >= len || text.charAt(pos) != ')') {
                return -1;
            }
            pos = JavaSourceText.skipJavaTrivia(text, pos + 1);
        }
        return pos < len && text.charAt(pos) == ';' ? pos + 1 : -1;
    }

    private static int trySkipCast(String text, int startAfterParen) {
        int pos = JavaSourceText.skipJavaTrivia(text, startAfterParen);
        int len = text.length();
        if (pos >= len || !Character.isJavaIdentifierStart(text.charAt(pos))) {
            return -1;
        }
        while (pos < len && (Character.isJavaIdentifierPart(text.charAt(pos)) || text.charAt(pos) == '.')) {
            pos++;
        }
        pos = JavaSourceText.skipJavaTrivia(text, pos);
        if (pos < len && text.charAt(pos) == '<') {
            int depth = 1;
            pos++;
            while (pos < len && depth > 0) {
                char c = text.charAt(pos++);
                if (c == '<') {
                    depth++;
                } else if (c == '>') {
                    depth--;
                } else if (c == ';') {
                    return -1;
                }
            }
            if (depth != 0) {
                return -1;
            }
            pos = JavaSourceText.skipJavaTrivia(text, pos);
        }
        while (pos < len && text.charAt(pos) == '[') {
            pos = JavaSourceText.skipJavaTrivia(text, pos + 1);
            if (pos >= len || text.charAt(pos) != ']') {
                return -1;
            }
            pos = JavaSourceText.skipJavaTrivia(text, pos + 1);
        }
        if (pos >= len || text.charAt(pos) != ')') {
            return -1;
        }
        int afterClose = JavaSourceText.skipJavaTrivia(text, pos + 1);
        if (afterClose < len) {
            char next = text.charAt(afterClose);
            if (next == '(' || next == '"' || Character.isDigit(next) || Character.isJavaIdentifierStart(next)) {
                return afterClose;
            }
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

    private static int matchSilentReturnValue(String text, int start) {
        int after = matchWord(text, start, "false");
        if (after > start) {
            return after;
        }
        if (text.startsWith("\"\"", start)) {
            return start + 2;
        }
        after = matchZeroNumericLiteral(text, start);
        if (after > start) {
            return after;
        }
        after = matchQualifiedConstant(text, start, "java.lang.", "Boolean", "FALSE");
        if (after > start) {
            return after;
        }
        after = matchZeroArgFactoryCall(text, start);
        if (after > start) {
            return after;
        }
        return matchEmptyNewArray(text, start);
    }

    private static int matchZeroNumericLiteral(String text, int start) {
        int len = text.length();
        if (start >= len || text.charAt(start) != '0') {
            return -1;
        }
        int p = start + 1;
        if (p < len && (text.charAt(p) == 'x' || text.charAt(p) == 'X' || text.charAt(p) == 'b' || text.charAt(p) == 'B')) {
            p++;
            boolean sawZero = false;
            while (p < len && (text.charAt(p) == '0' || text.charAt(p) == '_')) {
                if (text.charAt(p) == '0') {
                    sawZero = true;
                }
                p++;
            }
            if (!sawZero) {
                return -1;
            }
        } else {
            while (p < len && (text.charAt(p) == '0' || text.charAt(p) == '_')) {
                p++;
            }
            if (p < len && text.charAt(p) == '.') {
                p++;
                while (p < len && (text.charAt(p) == '0' || text.charAt(p) == '_')) {
                    p++;
                }
            }
        }
        if (p < len && (text.charAt(p) == 'l' || text.charAt(p) == 'L' || text.charAt(p) == 'f' || text.charAt(p) == 'F'
            || text.charAt(p) == 'd' || text.charAt(p) == 'D')) {
            p++;
        }
        return p < len && (Character.isJavaIdentifierPart(text.charAt(p)) || text.charAt(p) == '.') ? -1 : p;
    }

    private static int matchQualifiedConstant(String text, int start, String pkgPrefix, String owner, String field) {
        int p = start;
        if (text.startsWith(pkgPrefix, p)) {
            p += pkgPrefix.length();
        }
        int afterOwner = matchWord(text, p, owner);
        if (afterOwner < 0) {
            return -1;
        }
        int dot = JavaSourceText.skipJavaTrivia(text, afterOwner);
        if (dot >= text.length() || text.charAt(dot) != '.') {
            return -1;
        }
        return matchWord(text, JavaSourceText.skipJavaTrivia(text, dot + 1), field);
    }

    private static int matchZeroArgFactoryCall(String text, int start) {
        int len = text.length();
        int p = start;
        if (text.startsWith("java.util.", p)) {
            p += "java.util.".length();
        }
        String[][] factories = {
            {"Optional", "empty"},
            {"List", "of"},
            {"Set", "of"},
            {"Map", "of"},
            {"Collections", "emptyList"},
            {"Collections", "emptySet"},
            {"Collections", "emptyMap"},
            {"Collections", "emptyIterator"},
            {"Collections", "emptySortedSet"},
            {"Collections", "emptyNavigableSet"},
            {"Collections", "emptySortedMap"},
            {"Collections", "emptyNavigableMap"}
        };
        for (String[] pair : factories) {
            int afterOwner = matchWord(text, p, pair[0]);
            if (afterOwner < 0) {
                continue;
            }
            int dot = JavaSourceText.skipJavaTrivia(text, afterOwner);
            if (dot >= len || text.charAt(dot) != '.') {
                continue;
            }
            int m = JavaSourceText.skipJavaTrivia(text, dot + 1);
            if (m < len && text.charAt(m) == '<') {
                int afterTypeArgs = skipAngleBracketGroup(text, m);
                if (afterTypeArgs < 0) {
                    continue;
                }
                m = JavaSourceText.skipJavaTrivia(text, afterTypeArgs);
            }
            int afterMethod = matchWord(text, m, pair[1]);
            if (afterMethod < 0) {
                continue;
            }
            int open = JavaSourceText.skipJavaTrivia(text, afterMethod);
            if (open < len && text.charAt(open) == '(') {
                int close = JavaSourceText.skipJavaTrivia(text, open + 1);
                if (close < len && text.charAt(close) == ')') {
                    return close + 1;
                }
            }
        }
        return -1;
    }

    private static int skipAngleBracketGroup(String text, int openAngle) {
        int len = text.length();
        int depth = 1;
        int p = openAngle + 1;
        while (p < len && depth > 0) {
            char c = text.charAt(p++);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                depth--;
            } else if (c == ';') {
                return -1;
            }
        }
        return depth == 0 ? p : -1;
    }

    private static int matchEmptyNewArray(String text, int start) {
        int len = text.length();
        int afterNew = matchWord(text, start, "new");
        if (afterNew < 0) {
            return -1;
        }
        int p = JavaSourceText.skipJavaTrivia(text, afterNew);
        if (p >= len || !Character.isJavaIdentifierStart(text.charAt(p))) {
            return -1;
        }
        while (p < len && (Character.isJavaIdentifierPart(text.charAt(p)) || text.charAt(p) == '.')) {
            p++;
        }
        p = JavaSourceText.skipJavaTrivia(text, p);
        if (p >= len || text.charAt(p) != '[') {
            return -1;
        }
        int inner = JavaSourceText.skipJavaTrivia(text, p + 1);
        if (inner < len && text.charAt(inner) == '0') {
            int closeBracket = JavaSourceText.skipJavaTrivia(text, inner + 1);
            return closeBracket < len && text.charAt(closeBracket) == ']' ? closeBracket + 1 : -1;
        }
        if (inner < len && text.charAt(inner) == ']') {
            int openBrace = JavaSourceText.skipJavaTrivia(text, inner + 1);
            if (openBrace < len && text.charAt(openBrace) == '{') {
                int closeBrace = JavaSourceText.skipJavaTrivia(text, openBrace + 1);
                return closeBrace < len && text.charAt(closeBrace) == '}' ? closeBrace + 1 : -1;
            }
        }
        return -1;
    }

    private static boolean hasOsSniffing(String text) {
        if (OS_SNIFFING_PATTERN.matcher(text).find()) {
            return true;
        }
        String decoded = JavaSourceText.translateJavaUnicodeEscapes(text);
        if (!decoded.equals(text) && OS_SNIFFING_PATTERN.matcher(decoded).find()) {
            return true;
        }
        String folded = foldJavaStringExpressions(decoded);
        return !folded.equals(decoded) && OS_SNIFFING_PATTERN.matcher(folded).find();
    }

    /**
     * Folds Java/Kotlin comments, text blocks, unlimited {@code +} string/char concatenations, {@code .concat(...)},
     * {@code String.join(...)}, {@code String.format(...)}, {@code .formatted(...)}, {@code .trim()}/{@code .strip()},
     * {@code .replace(...)}, {@code StringBuilder}, {@code new char[]{...}}, and {@code new String(new byte[]{...})}
     * expressions into quoted literals.
     */
    private static String foldJavaStringExpressions(String source) {
        java.util.Map<String, String> constants = collectSimpleStringConstants(source);
        return foldJavaStringExpressions(source, constants);
    }

    private static java.util.Map<String, String> collectSimpleStringConstants(String source) {
        java.util.Map<String, String> vars = new java.util.HashMap<>();
        int len = source.length();
        for (int pass = 0; pass < 2; pass++) {
            boolean changed = false;
            for (int i = 0; i < len; ) {
                char c = source.charAt(i);
                if (c == '/' && i + 1 < len && (source.charAt(i + 1) == '/' || source.charAt(i + 1) == '*')) {
                    i = JavaSourceText.skipComment(source, i);
                    continue;
                }
                if (c == '"' || c == '\'') {
                    i = JavaSourceText.skipJavaLiteral(source, i);
                    continue;
                }
                if (Character.isJavaIdentifierStart(c) && JavaSourceText.isWordBoundaryBefore(source, i)) {
                    int typeLen = 0;
                    if (source.startsWith("String", i) && (i + 6 >= len || !Character.isJavaIdentifierPart(source.charAt(i + 6)))) {
                        typeLen = 6;
                    } else if ((source.startsWith("var", i) || source.startsWith("val", i))
                        && (i + 3 >= len || !Character.isJavaIdentifierPart(source.charAt(i + 3)))) {
                        typeLen = 3;
                    }
                    if (typeLen > 0) {
                        int nameStart = JavaSourceText.skipJavaTrivia(source, i + typeLen);
                        int nameEnd = nameStart;
                        while (nameEnd < len && Character.isJavaIdentifierPart(source.charAt(nameEnd))) {
                            nameEnd++;
                        }
                        if (nameEnd > nameStart) {
                            String name = source.substring(nameStart, nameEnd);
                            int eq = JavaSourceText.skipJavaTrivia(source, nameEnd);
                            if (eq < len && source.charAt(eq) == '=' && (eq + 1 >= len || source.charAt(eq + 1) != '=')) {
                                StringBuilder val = new StringBuilder();
                                int end = readFoldedStringChain(source, JavaSourceText.skipJavaTrivia(source, eq + 1), val, vars);
                                if (end > eq + 1 && !val.isEmpty()) {
                                    String prev = vars.put(name, val.toString());
                                    if (!val.toString().equals(prev)) {
                                        changed = true;
                                    }
                                    i = end;
                                    continue;
                                }
                            }
                        }
                    }
                }
                i++;
            }
            if (!changed) {
                break;
            }
        }
        return vars;
    }

    private static String foldJavaStringExpressions(String source, java.util.Map<String, String> vars) {
        StringBuilder out = new StringBuilder(source.length());
        int len = source.length();
        int i = 0;
        while (i < len) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < len && (source.charAt(i + 1) == '/' || source.charAt(i + 1) == '*')) {
                i = JavaSourceText.skipComment(source, i);
                out.append(' ');
                continue;
            }
            if ((c == 'S' || c == 'n' || c == 'j' || c == '"' || c == '\''
                || (c == '(' && !isPrecededByIdentifierChar(out))
                || (Character.isJavaIdentifierStart(c) && !vars.isEmpty()))) {
                StringBuilder folded = new StringBuilder();
                int exprEnd = readFoldedStringChain(source, i, folded, vars);
                if (exprEnd > i) {
                    appendQuoted(out, folded.toString());
                    i = exprEnd;
                    continue;
                }
                if (c == '"' || c == '\'') {
                    int litEnd = JavaSourceText.skipJavaLiteral(source, i);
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

    private static boolean isPrecededByIdentifierChar(StringBuilder out) {
        for (int k = out.length() - 1; k >= 0; k--) {
            char ch = out.charAt(k);
            if (!Character.isWhitespace(ch)) {
                return Character.isJavaIdentifierPart(ch);
            }
        }
        return false;
    }

    private static void appendQuoted(StringBuilder out, String value) {
        out.append('"').append(value).append('"');
    }

    private static int readFoldedStringChain(String source, int start, StringBuilder out) {
        return readFoldedStringChain(source, start, out, java.util.Map.of());
    }

    private static int readFoldedStringChain(String source, int start, StringBuilder out, java.util.Map<String, String> vars) {
        int len = source.length();
        StringBuilder firstAtom = new StringBuilder();
        int next = readFoldedAtomWithPostfix(source, start, firstAtom, vars);
        if (next <= start) {
            return -1;
        }
        out.append(firstAtom);
        int cursor = next;
        while (cursor < len) {
            int probe = JavaSourceText.skipJavaTrivia(source, cursor);
            if (probe < len && source.charAt(probe) == '+') {
                int rhs = JavaSourceText.skipJavaTrivia(source, probe + 1);
                StringBuilder part = new StringBuilder();
                int rhsEnd = readFoldedAtomWithPostfix(source, rhs, part, vars);
                if (rhsEnd > rhs) {
                    out.append(part);
                    cursor = rhsEnd;
                    continue;
                }
            }
            break;
        }
        return cursor;
    }

    private static int readFoldedAtomWithPostfix(String source, int start, StringBuilder out, java.util.Map<String, String> vars) {
        int len = source.length();
        int next = readFoldedAtom(source, start, out, vars);
        if (next <= start) {
            return -1;
        }
        int cursor = next;
        while (cursor < len) {
            int probe = JavaSourceText.skipJavaTrivia(source, cursor);
            if (probe < len && source.charAt(probe) == '.') {
                int m = JavaSourceText.skipJavaTrivia(source, probe + 1);
                if (source.startsWith("concat", m) && (m + 6 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 6)))) {
                    int open = JavaSourceText.skipJavaTrivia(source, m + 6);
                    if (open < len && source.charAt(open) == '(') {
                        int arg = JavaSourceText.skipJavaTrivia(source, open + 1);
                        StringBuilder part = new StringBuilder();
                        int argEnd = readFoldedStringChain(source, arg, part, vars);
                        if (argEnd > arg) {
                            int close = JavaSourceText.skipJavaTrivia(source, argEnd);
                            if (close < len && source.charAt(close) == ')') {
                                out.append(part);
                                cursor = close + 1;
                                continue;
                            }
                        }
                    }
                } else if (source.startsWith("formatted", m) && (m + 9 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 9)))) {
                    int open = JavaSourceText.skipJavaTrivia(source, m + 9);
                    if (open < len && source.charAt(open) == '(') {
                        StringBuilder formatted = new StringBuilder();
                        int endFmt = readSimpleFormatArgs(source, out.toString(), open + 1, formatted, vars);
                        if (endFmt > open + 1) {
                            out.setLength(0);
                            out.append(formatted);
                            cursor = endFmt;
                            continue;
                        }
                    }
                } else if (source.startsWith("reverse", m) && (m + 7 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 7)))) {
                    int open = JavaSourceText.skipJavaTrivia(source, m + 7);
                    if (open < len && source.charAt(open) == '(') {
                        int close = JavaSourceText.skipJavaTrivia(source, open + 1);
                        if (close < len && source.charAt(close) == ')') {
                            out.reverse();
                            cursor = close + 1;
                            continue;
                        }
                    }
                } else if (source.startsWith("substring", m) && (m + 9 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 9)))) {
                    int open = JavaSourceText.skipJavaTrivia(source, m + 9);
                    if (open < len && source.charAt(open) == '(') {
                        int close = JavaSourceText.findMatchingCloseParen(source, open + 1);
                        if (close > open) {
                            String sliced = JavaSourceText.applyStaticSubstring(out.toString(), source.substring(open + 1, close - 1));
                            if (sliced != null) {
                                out.setLength(0);
                                out.append(sliced);
                                cursor = close;
                                continue;
                            }
                        }
                    }
                } else if (source.startsWith("toLowerCase", m) && (m + 11 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 11)))) {
                    int open = JavaSourceText.skipJavaTrivia(source, m + 11);
                    if (open < len && source.charAt(open) == '(') {
                        int close = JavaSourceText.findMatchingCloseParen(source, open + 1);
                        if (close > open) {
                            String lowered = out.toString().toLowerCase(Locale.ROOT);
                            out.setLength(0);
                            out.append(lowered);
                            cursor = close;
                            continue;
                        }
                    }
                } else if (source.startsWith("toUpperCase", m) && (m + 11 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 11)))) {
                    int open = JavaSourceText.skipJavaTrivia(source, m + 11);
                    if (open < len && source.charAt(open) == '(') {
                        int close = JavaSourceText.findMatchingCloseParen(source, open + 1);
                        if (close > open) {
                            String upper = out.toString().toUpperCase(Locale.ROOT);
                            out.setLength(0);
                            out.append(upper);
                            cursor = close;
                            continue;
                        }
                    }
                } else if ((source.startsWith("trim", m) && (m + 4 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 4))))
                    || (source.startsWith("strip", m) && (m + 5 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 5))))) {
                    int mLen = source.startsWith("strip", m) ? 5 : 4;
                    int open = JavaSourceText.skipJavaTrivia(source, m + mLen);
                    if (open < len && source.charAt(open) == '(') {
                        int close = JavaSourceText.skipJavaTrivia(source, open + 1);
                        if (close < len && source.charAt(close) == ')') {
                            String trimmed = mLen == 5 ? out.toString().strip() : out.toString().trim();
                            out.setLength(0);
                            out.append(trimmed);
                            cursor = close + 1;
                            continue;
                        }
                    }
                } else if (source.startsWith("toString", m) && (m + 8 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 8)))) {
                    int open = JavaSourceText.skipJavaTrivia(source, m + 8);
                    if (open < len && source.charAt(open) == '(') {
                        int close = JavaSourceText.skipJavaTrivia(source, open + 1);
                        if (close < len && source.charAt(close) == ')') {
                            cursor = close + 1;
                            continue;
                        }
                    }
                } else if (source.startsWith("replace", m) && (m + 7 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 7)))) {
                    int open = JavaSourceText.skipJavaTrivia(source, m + 7);
                    if (open < len && source.charAt(open) == '(') {
                        StringBuilder target = new StringBuilder();
                        int afterTarget = readFoldedStringChain(source, JavaSourceText.skipJavaTrivia(source, open + 1), target, vars);
                        if (afterTarget > open + 1) {
                            int comma = JavaSourceText.skipJavaTrivia(source, afterTarget);
                            if (comma < len && source.charAt(comma) == ',') {
                                StringBuilder repl = new StringBuilder();
                                int afterRepl = readFoldedStringChain(source, JavaSourceText.skipJavaTrivia(source, comma + 1), repl, vars);
                                if (afterRepl > comma + 1) {
                                    int close = JavaSourceText.skipJavaTrivia(source, afterRepl);
                                    if (close < len && source.charAt(close) == ')') {
                                        String replaced = out.toString().replace(target.toString(), repl.toString());
                                        out.setLength(0);
                                        out.append(replaced);
                                        cursor = close + 1;
                                        continue;
                                    }
                                }
                            }
                        }
                    }
                }
            }
            break;
        }
        return cursor;
    }

    private static int readFoldedAtom(String source, int start, StringBuilder out, java.util.Map<String, String> vars) {
        if (start >= source.length()) {
            return -1;
        }
        char c = source.charAt(start);
        if (c == '(') {
            int end = readFoldedStringChain(source, JavaSourceText.skipJavaTrivia(source, start + 1), out, vars);
            if (end <= start + 1) {
                return -1;
            }
            int close = JavaSourceText.skipJavaTrivia(source, end);
            return close < source.length() && source.charAt(close) == ')' ? close + 1 : -1;
        }
        if ((c == 'S' && source.startsWith("String", start) && JavaSourceText.isWordBoundaryBefore(source, start))
            || (c == 'j' && source.startsWith("java.lang.String", start) && JavaSourceText.isWordBoundaryBefore(source, start))) {
            int offset = c == 'S' ? start : start + "java.lang.".length();
            StringBuilder joined = new StringBuilder();
            int joinEnd = tryReadStringJoin(source, offset, joined, vars);
            if (joinEnd > offset) {
                out.append(joined);
                return joinEnd;
            }
            StringBuilder formatted = new StringBuilder();
            int fmtEnd = tryReadStringFormat(source, offset, formatted, vars);
            if (fmtEnd > offset) {
                out.append(formatted);
                return fmtEnd;
            }
            return -1;
        }
        if (c == 'n' && source.startsWith("new", start) && JavaSourceText.isWordBoundaryBefore(source, start)) {
            StringBuilder bytes = new StringBuilder();
            int byteEnd = JavaSourceText.tryReadByteArrayString(source, start, bytes);
            if (byteEnd > start) {
                out.append(bytes);
                return byteEnd;
            }
            StringBuilder chars = new StringBuilder();
            int arrayEnd = JavaSourceText.tryReadCharArrayString(source, start, chars);
            if (arrayEnd > start) {
                out.append(chars);
                return arrayEnd;
            }
            StringBuilder built = new StringBuilder();
            int sbEnd = tryReadStringBuilderChain(source, start, built, vars);
            if (sbEnd > start) {
                out.append(built);
                return sbEnd;
            }
            return -1;
        }
        if (c == '"' || c == '\'') {
            StringBuilder part = new StringBuilder();
            int end = JavaSourceText.readJavaStringOrCharLiteral(source, start, part);
            if (end > start) {
                out.append(source.startsWith("\"\"\"", start) ? part.toString().strip() : part.toString());
                return end;
            }
        }
        if (!vars.isEmpty() && Character.isJavaIdentifierStart(c) && JavaSourceText.isWordBoundaryBefore(source, start)) {
            int idEnd = scanJavaIdentifierEnd(source, start);
            int nextChar = JavaSourceText.skipJavaTrivia(source, idEnd);
            if (nextChar < source.length() && source.charAt(nextChar) == '=' && (nextChar + 1 >= source.length() || source.charAt(nextChar + 1) != '=')) {
                return -1;
            }
            String bound = vars.get(source.substring(start, idEnd));
            if (bound != null) {
                out.append(bound);
                return idEnd;
            }
        }
        return -1;
    }

    private static int tryReadStringFormat(String source, int start, StringBuilder out, java.util.Map<String, String> vars) {
        int len = source.length();
        int i = JavaSourceText.skipJavaTrivia(source, start + "String".length());
        if (i >= len || source.charAt(i) != '.') {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 1);
        if (!source.startsWith("format", i) || (i + 6 < len && Character.isJavaIdentifierPart(source.charAt(i + 6)))) {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 6);
        if (i >= len || source.charAt(i) != '(') {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 1);
        StringBuilder template = new StringBuilder();
        int afterTemplate = readFoldedStringChain(source, i, template, vars);
        if (afterTemplate <= i) {
            int comma = i;
            int depth = 0;
            while (comma < len) {
                char ch = source.charAt(comma);
                if (ch == '(') {
                    depth++;
                } else if (ch == ')') {
                    if (depth == 0) {
                        return -1;
                    }
                    depth--;
                } else if (ch == ',' && depth == 0) {
                    break;
                }
                comma++;
            }
            if (comma >= len || source.charAt(comma) != ',') {
                return -1;
            }
            i = JavaSourceText.skipJavaTrivia(source, comma + 1);
            afterTemplate = readFoldedStringChain(source, i, template, vars);
            if (afterTemplate <= i) {
                return -1;
            }
        }
        int next = JavaSourceText.skipJavaTrivia(source, afterTemplate);
        if (next < len && source.charAt(next) == ',') {
            return readSimpleFormatArgs(source, template.toString(), next + 1, out, vars);
        }
        if (next < len && source.charAt(next) == ')') {
            out.append(template);
            return next + 1;
        }
        return -1;
    }

    private static int readSimpleFormatArgs(String source, String template, int start, StringBuilder out, java.util.Map<String, String> vars) {
        int len = source.length();
        int i = JavaSourceText.skipJavaTrivia(source, start);
        List<String> args = new ArrayList<>();
        while (i < len && source.charAt(i) != ')') {
            StringBuilder arg = new StringBuilder();
            int afterArg = readFoldedStringChain(source, i, arg, vars);
            if (afterArg <= i) {
                return -1;
            }
            args.add(arg.toString());
            i = JavaSourceText.skipJavaTrivia(source, afterArg);
            if (i < len && source.charAt(i) == ',') {
                i = JavaSourceText.skipJavaTrivia(source, i + 1);
            } else {
                break;
            }
        }
        if (i >= len || source.charAt(i) != ')') {
            return -1;
        }
        out.append(JavaSourceText.applyPrintfFormat(template, args));
        return i + 1;
    }

    private static int tryReadStringBuilderChain(String source, int start, StringBuilder out, java.util.Map<String, String> vars) {
        int len = source.length();
        int i = JavaSourceText.skipStringBuilderCtorPrefix(source, start);
        if (i < 0 || i >= len || source.charAt(i) != '(') {
            return -1;
        }
        int openPos = i;
        i = JavaSourceText.skipJavaTrivia(source, i + 1);
        if (i < len && source.charAt(i) != ')') {
            int closeCtor = JavaSourceText.findMatchingCloseParen(source, openPos + 1);
            if (closeCtor > i && JavaSourceText.isDecimalIntegerLiteral(source, i, closeCtor - 1)) {
                i = closeCtor - 1;
            } else {
                int afterInit = readFoldedStringChain(source, i, out, vars);
                if (afterInit <= i) {
                    return -1;
                }
                i = JavaSourceText.skipJavaTrivia(source, afterInit);
            }
        }
        if (i >= len || source.charAt(i) != ')') {
            return -1;
        }
        int cursor = i + 1;
        boolean sawAppend = false;
        while (cursor < len) {
            int dot = JavaSourceText.skipJavaTrivia(source, cursor);
            if (dot >= len || source.charAt(dot) != '.') {
                break;
            }
            int m = JavaSourceText.skipJavaTrivia(source, dot + 1);
            if (source.startsWith("append", m) && (m + 6 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 6)))) {
                int open = JavaSourceText.skipJavaTrivia(source, m + 6);
                if (open >= len || source.charAt(open) != '(') {
                    break;
                }
                StringBuilder part = new StringBuilder();
                int afterArg = readFoldedStringChain(source, JavaSourceText.skipJavaTrivia(source, open + 1), part, vars);
                if (afterArg <= open + 1) {
                    break;
                }
                int close = JavaSourceText.skipJavaTrivia(source, afterArg);
                if (close >= len || source.charAt(close) != ')') {
                    break;
                }
                out.append(part);
                sawAppend = true;
                cursor = close + 1;
            } else if (source.startsWith("reverse", m) && (m + 7 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 7)))) {
                int open = JavaSourceText.skipJavaTrivia(source, m + 7);
                if (open >= len || source.charAt(open) != '(') {
                    break;
                }
                int close = JavaSourceText.skipJavaTrivia(source, open + 1);
                if (close >= len || source.charAt(close) != ')') {
                    break;
                }
                out.reverse();
                sawAppend = true;
                cursor = close + 1;
            } else {
                break;
            }
        }
        return sawAppend || !out.isEmpty() ? cursor : -1;
    }

    private static int tryReadStringJoin(String source, int start, StringBuilder out, java.util.Map<String, String> vars) {
        int len = source.length();
        int i = JavaSourceText.skipJavaTrivia(source, start + "String".length());
        if (i >= len || source.charAt(i) != '.') {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 1);
        if (!source.startsWith("join", i) || (i + 4 < len && Character.isJavaIdentifierPart(source.charAt(i + 4)))) {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 4);
        if (i >= len || source.charAt(i) != '(') {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 1);
        StringBuilder delimiter = new StringBuilder();
        int afterDelim = readFoldedStringChain(source, i, delimiter, vars);
        if (afterDelim <= i) {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, afterDelim);
        if (i >= len || source.charAt(i) != ',') {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 1);
        int innerClose = -1;
        int wrapperEnd = JavaSourceText.trySkipJoinWrapper(source, i);
        if (wrapperEnd > i) {
            innerClose = source.charAt(wrapperEnd - 1) == '{' ? '}' : ')';
            i = JavaSourceText.skipJavaTrivia(source, wrapperEnd);
        }
        List<String> parts = new ArrayList<>();
        while (i < len && source.charAt(i) != ')' && source.charAt(i) != '}') {
            StringBuilder part = new StringBuilder();
            int afterPart = readFoldedStringChain(source, i, part, vars);
            if (afterPart <= i) {
                return -1;
            }
            parts.add(part.toString());
            i = JavaSourceText.skipJavaTrivia(source, afterPart);
            if (i < len && source.charAt(i) == ',') {
                i = JavaSourceText.skipJavaTrivia(source, i + 1);
            } else {
                break;
            }
        }
        if (innerClose >= 0) {
            if (i >= len || source.charAt(i) != innerClose) {
                return -1;
            }
            i = JavaSourceText.skipJavaTrivia(source, i + 1);
        }
        if (i >= len || source.charAt(i) != ')' || parts.isEmpty()) {
            return -1;
        }
        out.append(String.join(delimiter.toString(), parts));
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
        String foldedCode = foldJavaStringExpressions(JavaSourceText.translateJavaUnicodeEscapes(codeOnly));
        if (hasOsSniffing(codeOnly)) {
            violations.add(new Violation(RuleIds.OS, buildFile, "uses OS name/platform sniffing instead of capability detection (Principles 1.1)"));
        }
        if (foldedCode.toLowerCase(Locale.ROOT).contains("lombok")) {
            violations.add(new Violation(RuleIds.LOMBOK, buildFile, "mentions lombok (Principles 8.2)"));
        }
        for (String flag : Set.of("add-opens", "add-exports", "enable-preview")) {
            if (foldedCode.contains(flag)) {
                violations.add(new Violation(RuleIds.REFLECT, buildFile, "uses " + flag + " (Principles 8.1, 8.2)"));
            }
        }
        if (BUILD_PROCESS_PATTERN.matcher(foldedCode).find()
            || (BUILD_RUNTIME_GET.matcher(foldedCode).find() && BUILD_EXEC_CALL.matcher(foldedCode).find())) {
            violations.add(new Violation(RuleIds.PROCESS, buildFile, "spawns a local process directly from a build script (Principles 1.1)"));
        }
        if (DYNAMIC_EXEC_PATTERN.matcher(foldedCode).find()) {
            violations.add(new Violation(RuleIds.DYNAMIC_EXEC, buildFile, "uses dynamic script or expression evaluation in a build script (Principles 6)"));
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
            int closeAfter = JavaSourceText.findMatchingCloseParen(text, openEnd);
            int argEnd = closeAfter < 0 ? text.length() : closeAfter - 1;
            String argsBody = text.substring(openEnd, argEnd);
            String trimmedArgs = stripCommentsTrim(argsBody);
            String mapEntries = extractMapFactoryBody(trimmedArgs);
            if (mapEntries != null) {
                boolean isKeyValuePairs = trimmedArgs.contains("Map.of");
                List<String> entries = splitTopLevelArgs(mapEntries);
                if (isKeyValuePairs) {
                    for (int idx = 0; idx + 1 < entries.size(); idx += 2) {
                        if ("path".equals(resolveFoldedString(entries.get(idx)))) {
                            String resolved = resolveProjectArgPath(entries.get(idx + 1));
                            if (resolved != null && !table.mayUse().get(module).contains(resolved)) {
                                violations.add(new Violation(RuleIds.DIR, buildFile, "opermand-" + module + " depends on opermand-" + resolved + " (Principles 3.2)"));
                            }
                        }
                    }
                } else {
                    for (String entry : entries) {
                        String trimmedEntry = stripCommentsTrim(entry);
                        String[] kv = extractKotlinMapEntry(trimmedEntry);
                        if (kv != null && "path".equals(resolveFoldedString(kv[0]))) {
                            String resolved = resolveProjectArgPath(kv[1]);
                            if (resolved != null && !table.mayUse().get(module).contains(resolved)) {
                                violations.add(new Violation(RuleIds.DIR, buildFile, "opermand-" + module + " depends on opermand-" + resolved + " (Principles 3.2)"));
                            }
                        }
                    }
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

    private static String extractMapFactoryBody(String trimmedArgs) {
        if (!trimmedArgs.endsWith(")")) {
            return null;
        }
        int openMap = trimmedArgs.indexOf('(');
        if (openMap <= 0) {
            return null;
        }
        String head = trimmedArgs.substring(0, openMap).trim();
        int angle = head.indexOf('<');
        if (angle > 0) {
            head = head.substring(0, angle).trim();
        }
        boolean matched = head.equals("mapOf") || head.endsWith(".mapOf")
            || head.equals("mutableMapOf") || head.endsWith(".mutableMapOf")
            || head.equals("linkedMapOf") || head.endsWith(".linkedMapOf")
            || head.equals("hashMapOf") || head.endsWith(".hashMapOf")
            || head.equals("Map.of") || head.endsWith(".Map.of");
        return matched ? trimmedArgs.substring(openMap + 1, trimmedArgs.length() - 1) : null;
    }

    private static String[] extractKotlinMapEntry(String trimmedEntry) {
        int toIdx = findKotlinToSeparator(trimmedEntry);
        if (toIdx > 0) {
            return new String[] {trimmedEntry.substring(0, toIdx), trimmedEntry.substring(toIdx + 2)};
        }
        if (trimmedEntry.endsWith(")")) {
            int open = trimmedEntry.indexOf('(');
            if (open > 0) {
                String head = trimmedEntry.substring(0, open).trim();
                int angle = head.indexOf('<');
                if (angle > 0) {
                    head = head.substring(0, angle).trim();
                }
                if (head.equals("Pair") || head.endsWith(".Pair")) {
                    List<String> pairArgs = splitTopLevelArgs(trimmedEntry.substring(open + 1, trimmedEntry.length() - 1));
                    if (pairArgs.size() == 2) {
                        return new String[] {pairArgs.get(0), pairArgs.get(1)};
                    }
                }
            }
        }
        return null;
    }

    private static String resolveFoldedString(String rawExpr) {
        String arg = stripCommentsTrim(rawExpr);
        StringBuilder folded = new StringBuilder();
        int end = readFoldedStringChain(arg, 0, folded);
        if (end > 0 && JavaSourceText.skipJavaTrivia(arg, end) == arg.length()) {
            return folded.toString();
        }
        return null;
    }

    private static int findKotlinToSeparator(String entry) {
        int len = entry.length();
        for (int i = 0; i < len; ) {
            char c = entry.charAt(i);
            if (c == '"' || c == '\'') {
                i = JavaSourceText.skipJavaLiteral(entry, i);
                continue;
            }
            if (c == 't' && entry.startsWith("to", i)
                && (i == 0 || Character.isWhitespace(entry.charAt(i - 1)))
                && i + 2 < len && Character.isWhitespace(entry.charAt(i + 2))) {
                return i;
            }
            i++;
        }
        return -1;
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
        if (end > 0 && JavaSourceText.skipJavaTrivia(arg, end) == arg.length()) {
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
                int end = JavaSourceText.skipComment(text, i);
                java.util.Arrays.fill(mask, i, Math.min(end, len), true);
                i = end;
            } else if (c == '"' || c == '\'') {
                int end = JavaSourceText.skipJavaLiteral(text, i);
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
                i = JavaSourceText.skipComment(argsBody, i);
                continue;
            }
            if (c == '"' || c == '\'') {
                i = JavaSourceText.skipJavaLiteral(argsBody, i);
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
                i = JavaSourceText.skipComment(text, i);
                out.append(' ');
            } else if (c == '"' || c == '\'') {
                int end = JavaSourceText.skipJavaLiteral(text, i);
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
