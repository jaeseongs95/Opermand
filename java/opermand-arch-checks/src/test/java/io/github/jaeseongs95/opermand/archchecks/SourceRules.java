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

/**
 * The rules that read text instead of bytecode: a string literal is not in the class file's reachable model, and a build file has no class at all.
 * A violation names its rule id and the file.
 */
final class SourceRules {

    record Violation(String rule, Path file, String message) {
        @Override
        public String toString() {
            return rule + " " + file + ": " + message;
        }
    }

    private static final Pattern PROJECT_DEPENDENCY = Pattern.compile("project\\(\":opermand-([a-z-]+)\"\\)");
    private static final Pattern LOMBOK_PATTERN = Pattern.compile("\\blombok\\b");
    private static final Pattern OS_SNIFFING_PATTERN = Pattern.compile(
        "\"os\\.(?:name|arch|version)\""
            + "|\\bSystemUtils\\b"
            + "|\\bIS_OS_[A-Z0-9_]+\\b"
            + "|@(?:EnabledOnOs|DisabledOnOs)\\b"
            + "|\\bOS\\.(?:WINDOWS|LINUX|MAC|SOLARIS|AIX|FREEBSD|OPENBSD|OTHER)\\b"
    );
    private static final List<String> TEST_SOURCE_ROOTS = List.of(
        "src/test/java",
        "src/testFixtures/java",
        "src/uiPlaywright/java",
        "src/realOpenSsh/java",
        "src/externalDbmsTest/java"
    );
    private static final Pattern SWALLOWED_CATCH = Pattern.compile(
        "\\bcatch\\s*+\\([^)]*+\\)\\s*+\\{\\s*+(?:(?://[^\\r\\n]*+|/\\*[^*]*+(?:\\*(?!/)[^*]*+)*+\\*/)\\s*+)*+}"
    );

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
                // The system property key is a string literal. A value named "os" whose enum name() is read (os.name()) is no operating system judgement.
                if (OS_SNIFFING_PATTERN.matcher(text).find()) {
                    violations.add(new Violation(RuleIds.OS, file, "uses OS name/platform sniffing instead of capability detection (Principles 1.1)"));
                }
                if (mainTree && LOMBOK_PATTERN.matcher(text).find()) {
                    violations.add(new Violation(RuleIds.LOMBOK, file, "refers to lombok (Principles 8.2)"));
                }
                if (mainTree && SWALLOWED_CATCH.matcher(text).find()) {
                    violations.add(new Violation(RuleIds.SWALLOWED_CATCH, file, "has an empty catch block (Principles 6)"));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the sources under " + sources, e);
        }
    }

    /**
     * A-DIR (Principles 3.2), A-LOMBOK (8.2) and A-REFLECT (8.2) in the build file of one module. {@code module} is the name without the portal- prefix;
     * a null module is the root build file (no project dependencies to check).
     */
    List<Violation> scanBuildFile(Path buildFile, String module) {
        String text;
        try {
            text = Files.readString(buildFile);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + buildFile, e);
        }
        List<Violation> violations = new ArrayList<>();
        if (OS_SNIFFING_PATTERN.matcher(text).find()) {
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
            Matcher matcher = PROJECT_DEPENDENCY.matcher(text);
            while (matcher.find()) {
                String used = matcher.group(1);
                if (!table.mayUse().get(module).contains(used)) {
                    violations.add(new Violation(RuleIds.DIR, buildFile, "opermand-" + module + " depends on opermand-" + used + " (Principles 3.2)"));
                }
            }
        }
        return violations;
    }
}
