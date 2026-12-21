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

    private static final Pattern PROJECT_DEPENDENCY = Pattern.compile(
        "project\\(\\s*(?:path\\s*=\\s*)?[\"']:opermand-([a-z-]+)[\"']\\s*\\)"
    );
    private static final Pattern TYPESAFE_PROJECT_DEPENDENCY = Pattern.compile(
        "\\bprojects\\.opermand([A-Z][A-Za-z0-9]*)\\b"
    );
    private static final Pattern QUOTED_CONCAT = Pattern.compile("\"([^\"]*)\"\\s*\\+\\s*\"([^\"]*)\"");
    private static final Pattern LOMBOK_PATTERN = Pattern.compile("\\blombok\\b");
    private static final Pattern OS_SNIFFING_PATTERN = Pattern.compile(
        "\"os\\.(?:name|arch|version)\""
            + "|\\bSystemUtils\\b"
            + "|\\bIS_OS_[A-Z0-9_]+\\b"
            + "|@(?:EnabledOnOs|DisabledOnOs)\\b"
            + "|\\bOS\\.(?:WINDOWS|LINUX|MAC|SOLARIS|AIX|FREEBSD|OPENBSD|OTHER)\\b"
            + "|\\bStandardSystemProperty\\.OS_(?:NAME|ARCH|VERSION)\\b"
            + "|\\bOperatingSystem\\.current\\s*\\("
            + "|\\bcom\\.sun\\.jna\\.Platform\\b"
            + "|\\bPlatform\\.is(?:Windows|Linux|Mac|Solaris|AIX|FreeBSD|OpenBSD|NetBSD|GNU|Android|WindowsCE|Intel|ARM|64Bit)\\s*\\("
    );
    private static final List<String> TEST_SOURCE_ROOTS = List.of(
        "src/test/java",
        "src/testFixtures/java",
        "src/uiPlaywright/java",
        "src/realOpenSsh/java",
        "src/externalDbmsTest/java"
    );
    private static final Pattern CATCH_HEADER = Pattern.compile("\\bcatch\\s*\\([^)]*\\)\\s*\\{");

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
                if (mainTree && LOMBOK_PATTERN.matcher(text).find()) {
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
        Matcher matcher = CATCH_HEADER.matcher(text);
        while (matcher.find()) {
            int pos = skipCatchTrivia(text, matcher.end());
            while (pos < text.length()) {
                char ch = text.charAt(pos);
                if (ch == '}') {
                    return true;
                }
                if (ch == ';') {
                    pos = skipCatchTrivia(text, pos + 1);
                    continue;
                }
                int afterReturnNull = matchReturnNullStatement(text, pos);
                if (afterReturnNull > pos) {
                    pos = skipCatchTrivia(text, afterReturnNull);
                    continue;
                }
                break;
            }
        }
        return false;
    }

    private static int skipCatchTrivia(String text, int start) {
        int pos = start;
        int len = text.length();
        while (pos < len) {
            char ch = text.charAt(pos);
            if (Character.isWhitespace(ch)) {
                pos++;
            } else if (ch == '/' && pos + 1 < len && text.charAt(pos + 1) == '/') {
                pos += 2;
                while (pos < len && text.charAt(pos) != '\n' && text.charAt(pos) != '\r') {
                    pos++;
                }
            } else if (ch == '/' && pos + 1 < len && text.charAt(pos + 1) == '*') {
                int end = text.indexOf("*/", pos + 2);
                if (end < 0) {
                    return len;
                }
                pos = end + 2;
            } else {
                break;
            }
        }
        return pos;
    }

    private static int matchReturnNullStatement(String text, int start) {
        if (!text.startsWith("return", start)) {
            return -1;
        }
        int pos = start + "return".length();
        int wsStart = pos;
        while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
            pos++;
        }
        if (pos == wsStart || !text.startsWith("null", pos)) {
            return -1;
        }
        pos += "null".length();
        while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
            pos++;
        }
        return pos < text.length() && text.charAt(pos) == ';' ? pos + 1 : -1;
    }

    private static boolean hasOsSniffing(String text) {
        if (OS_SNIFFING_PATTERN.matcher(text).find()) {
            return true;
        }
        String decoded = translateJavaUnicodeEscapes(text);
        if (!decoded.equals(text) && OS_SNIFFING_PATTERN.matcher(decoded).find()) {
            return true;
        }
        if (decoded.indexOf('+') >= 0) {
            String collapsed = collapseQuotedConcats(decoded);
            return !collapsed.equals(decoded) && OS_SNIFFING_PATTERN.matcher(collapsed).find();
        }
        return false;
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

    private static String collapseQuotedConcats(String text) {
        String current = text;
        for (int pass = 0; pass < 8; pass++) {
            Matcher matcher = QUOTED_CONCAT.matcher(current);
            if (!matcher.find()) {
                return current;
            }
            StringBuilder out = new StringBuilder(current.length());
            do {
                matcher.appendReplacement(out, Matcher.quoteReplacement("\"" + matcher.group(1) + matcher.group(2) + "\""));
            } while (matcher.find());
            matcher.appendTail(out);
            current = out.toString();
        }
        return current;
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
            checkProjectDependencyMatches(PROJECT_DEPENDENCY.matcher(text), module, buildFile, false, violations);
            checkProjectDependencyMatches(TYPESAFE_PROJECT_DEPENDENCY.matcher(text), module, buildFile, true, violations);
        }
        return violations;
    }

    private void checkProjectDependencyMatches(Matcher matcher, String module, Path buildFile, boolean camelCase, List<Violation> violations) {
        while (matcher.find()) {
            String raw = matcher.group(1);
            String used = camelCase ? camelToKebab(raw) : raw;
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
