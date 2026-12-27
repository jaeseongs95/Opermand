package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies public repository hygiene invariants: absence of internal development/audit identifiers,
 * bilingual English/Korean documentation 1:1 parity in {@code docs/}, accurate {@code /health} documentation,
 * and valid ISO 8601 release dates and schema versions in recent release notes.
 */
@VeridgerKind("SEC")
class PublicRepositoryHygieneTest {

    private static final Pattern INTERNAL_PREFIX_TOKEN = Pattern.compile("\\bags[-_]", Pattern.CASE_INSENSITIVE);
    private static final Pattern INTERNAL_PHASE_TOKEN = Pattern.compile(
        "(?i:(?:^|[^a-z0-9])b8[a-z](?:_[a-z0-9]+)?(?=$|[^a-z0-9]))"
            + "|(?i:(?:^|[^a-z0-9])wave[-\\s]*\\d+(?=$|[^a-z0-9]))"
            + "|(?<=[a-z])Wave\\d+(?=$|[^a-z0-9]|[A-Z])"
            + "|\\bR[1-9]\\d*\\b"
    );
    private static final Pattern INTERNAL_LEDGER_OR_AUDIT_TOKEN = Pattern.compile(
        "\\b(?:SSH_" + "PORTAL(?:-[A-Z]+-\\d+)?|ADR-\\d{4}|VER-\\d{4}|TR-\\d{4}|[ISTCDRP]-\\d{4}|TC-[A-Z][A-Z0-9_]{0,31}-\\d{4,})\\b"
            + "|(?i:(?:^|[^a-z0-9])(?:sec[-_]?\\d{2,4}|S\\d+-NEW-\\d{2}|F-S\\d+-\\d{2}|P\\d+[A-Z]-(?:F|NEW-|P\\d+-)\\d+)(?=$|[^a-z0-9]))"
            + "|(?i:\\bre-" + "audit\\b)"
            + "|(?i:\\baudit\\s+round\\s+R?\\d+\\b)"
            + "|(?i:\\bround\\s+R\\d+\\b)"
            + "|(?i:\\baudit\\s+condition\\s+\\d+\\b)"
            + "|(?i:\\baudit\\s+F\\d+\\b)"
            + "|(?i:\\bre" + "work\\s+R\\d+\\b)"
            + "|(?i:\\bTC-" + "R\\d+-F\\d+\\b)"
            + "|(?i:\\(\\s*re" + "work\\s*\\))"
    );
    private static final Pattern INTERNAL_SONAR_RULE_TOKEN = Pattern.compile(
        "\\b(?:java|javascript|typescript|python|kotlin|xml|docker|sh|c|cpp|Web|secrets|css|plsql):S\\d{3,4}\\b"
    );
    private static final Pattern PRIVATE_ENVIRONMENT_TOKEN = Pattern.compile(
        "\\b(?:sonar|nexus|idea|ledger(?:-[a-z0-9]+)?)\\.(?:[a-z0-9.-]+\\.)?(?:dev|internal|lan|local)\\b"
            + "|\\b(?:test|prod)_server_" + "mcp\\b"
            + "|\\bd:[/\\\\]+gemini\\b"
            + "|\\b[a-z]:[/\\\\]+users[/\\\\]+(?!operator\\b|user\\b|x\\b|alice\\b|bob\\b|example\\b|admin\\b|your-?user\\b)[a-z0-9._-]{4,}\\b",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern VERIDGER_CASE_ANNOTATION_JAVA = Pattern.compile(
        "@VeridgerCase\\s*\\(\\s*(?:value\\s*=\\s*)?(?:\\{\\s*\""
            + "SSH_" + "PORTAL-TC-[A-Z][A-Z0-9_]{0,31}-\\d{4,}\""
            + "(?:\\s*,\\s*\"SSH_" + "PORTAL-TC-[A-Z][A-Z0-9_]{0,31}-\\d{4,}\")*\\s*}|"
            + "\"SSH_" + "PORTAL-TC-[A-Z][A-Z0-9_]{0,31}-\\d{4,}\")\\s*\\)"
    );
    private static final Pattern VERIDGER_CASE_CALL_JS = Pattern.compile(
        "\\bveridgerCase\\s*\\(\\s*(?:\\[\\s*['\"]"
            + "SSH_" + "PORTAL-TC-[A-Z][A-Z0-9_]{0,31}-\\d{4,}['\"]"
            + "(?:\\s*,\\s*['\"]SSH_" + "PORTAL-TC-[A-Z][A-Z0-9_]{0,31}-\\d{4,}['\"])*\\s*]|"
            + "['\"]SSH_" + "PORTAL-TC-[A-Z][A-Z0-9_]{0,31}-\\d{4,}['\"])\\s*,"
    );
    private static final Pattern VERIDGER_CASE_DECORATOR_PY = Pattern.compile(
        "@veridger_case\\s*\\(\\s*['\"]"
            + "SSH_" + "PORTAL-TC-[A-Z][A-Z0-9_]{0,31}-\\d{4,}['\"]"
            + "(?:\\s*,\\s*['\"]SSH_" + "PORTAL-TC-[A-Z][A-Z0-9_]{0,31}-\\d{4,}['\"])*\\s*\\)"
    );
    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("\\b20\\d{2}-\\d{2}-\\d{2}\\b");
    private static final Set<String> EXTENSIONLESS_TEXT_FILES = Set.of(
        "Dockerfile",
        "LICENSE",
        "control",
        "postinst",
        "prerm",
        "postrm",
        "gradlew"
    );

    @VeridgerCase("SSH_PORTAL-TC-SEC-0929")
    @Test
    @DisplayName("tracked root markdown, workflows, docs, java sources, packaging, and native files contain no internal identifiers or private environment markers")
    void repositoryContainsNoInternalIdentifiers() throws IOException {
        Path repoRoot = findRepoRoot();
        try (Stream<Path> topLevel = Files.list(repoRoot)) {
            List<Path> rootFiles = topLevel
                .filter(Files::isRegularFile)
                .filter(p -> {
                    String name = p.getFileName().toString();
                    return name.startsWith(".") || isTextFile(p);
                })
                .toList();
            for (Path file : rootFiles) {
                assertNoInternalIdentifiers(repoRoot, file);
            }
        }

        Path githubDir = repoRoot.resolve(".github");
        if (Files.isDirectory(githubDir)) {
            try (Stream<Path> walk = Files.walk(githubDir)) {
                List<Path> githubFiles = walk
                    .filter(Files::isRegularFile)
                    .filter(PublicRepositoryHygieneTest::isTextFile)
                    .toList();
                for (Path file : githubFiles) {
                    assertNoInternalIdentifiers(repoRoot, file);
                }
            }
        }

        Set<String> skippedDirs = Set.of("build", ".gradle", ".git", "node_modules");
        for (String relativeDir : List.of("java", "docs", "packaging", "native", "docker", "dev")) {
            Path root = repoRoot.resolve(relativeDir);
            if (!Files.isDirectory(root)) {
                continue;
            }
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public @NonNull FileVisitResult preVisitDirectory(@NonNull Path dir, @NonNull BasicFileAttributes attrs) {
                    Path name = dir.getFileName();
                    if (!dir.equals(root) && name != null && skippedDirs.contains(name.toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public @NonNull FileVisitResult visitFile(@NonNull Path file, @NonNull BasicFileAttributes attrs) throws IOException {
                    if (attrs.isRegularFile()
                        && !file.getFileName().toString().equals("PublicRepositoryHygieneTest.java")
                        && isTextFile(file)) {
                        assertNoInternalIdentifiers(repoRoot, file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    private static void assertNoInternalIdentifiers(Path repoRoot, Path file) throws IOException {
        String content = Files.readString(file, StandardCharsets.UTF_8);
        String rel = repoRoot.relativize(file).toString().replace('\\', '/');
        String scanned = stripAllowedTestCaseAnnotations(rel, content);
        assertThat(INTERNAL_PREFIX_TOKEN.matcher(scanned).find())
            .as("internal ags prefix in %s", rel)
            .isFalse();
        assertThat(INTERNAL_PHASE_TOKEN.matcher(scanned).find())
            .as("internal phase/wave token in %s", rel)
            .isFalse();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher(scanned).find())
            .as("internal ledger/ADR/audit identifier in %s", rel)
            .isFalse();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher(scanned).find())
            .as("internal static-analysis rule identifier in %s", rel)
            .isFalse();
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher(scanned).find())
            .as("private hostname or local developer path in %s", rel)
            .isFalse();
    }

    private static boolean isTestFilePath(String rel) {
        if (rel.endsWith(".java")) {
            return rel.startsWith("java/")
                && (rel.contains("/src/test/java/")
                    || rel.contains("/src/uiPlaywright/java/")
                    || rel.contains("/src/realOpenSsh/java/")
                    || rel.contains("/src/externalDbmsTest/java/"));
        }
        if (rel.endsWith(".test.mjs")) {
            return rel.startsWith("java/") && rel.contains("/src/test/js/")
                || rel.startsWith("packaging/release/");
        }
        if (rel.endsWith(".py")) {
            String name = rel.substring(rel.lastIndexOf('/') + 1);
            return rel.startsWith("native/") && name.startsWith("test_");
        }
        return false;
    }

    static String stripAllowedTestCaseAnnotations(String rel, String content) {
        if (!isTestFilePath(rel)) {
            return content;
        }
        if (rel.endsWith(".java")) {
            return VERIDGER_CASE_ANNOTATION_JAVA.matcher(content).replaceAll("");
        }
        if (rel.endsWith(".test.mjs")) {
            return VERIDGER_CASE_CALL_JS.matcher(content).replaceAll("veridgerCase(");
        }
        return VERIDGER_CASE_DECORATOR_PY.matcher(content).replaceAll("");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0930")
    @Test
    @DisplayName("docs/ uses *.md and *.ko.md with strict 1:1 bilingual parity and no *.en.md files")
    void docsMaintainStrictBilingualParity() throws IOException {
        Path docsRoot = findRepoRoot().resolve("docs");
        try (Stream<Path> walk = Files.walk(docsRoot)) {
            List<Path> enNamed = walk
                .filter(Files::isRegularFile)
                .filter(p -> p.getFileName().toString().endsWith(".en.md"))
                .toList();
            assertThat(enNamed).isEmpty();
        }

        Path releasesDir = docsRoot.resolve("releases");
        try (Stream<Path> walk = Files.walk(docsRoot)) {
            List<Path> directories = walk.filter(Files::isDirectory).sorted().toList();
            for (Path directory : directories) {
                Set<String> allowedStandalone = directory.equals(releasesDir)
                    ? Set.of("v3.0.0-github-release.md")
                    : Set.of();
                assertParityInDirectory(directory, allowedStandalone);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0931")
    @Test
    @DisplayName("README files document /health status UP and v3.4.x release notes cite ISO dates and real schema migrations")
    void readmesAndReleaseNotesMatchRuntimeFacts() throws IOException {
        Path repoRoot = findRepoRoot();
        for (String readmeName : List.of("README.md", "README.ko.md")) {
            String readme = Files.readString(repoRoot.resolve(readmeName), StandardCharsets.UTF_8);
            assertThat(readme).as("%s /health example", readmeName).contains("{\"status\":\"UP\"}");
            assertThat(readme).as("%s stale /health example", readmeName).doesNotContain("{\"status\":\"ok\"}");
        }

        Path releasesDir = repoRoot.resolve("docs").resolve("releases");
        List<Path> releaseNotes;
        try (Stream<Path> list = Files.list(releasesDir)) {
            releaseNotes = list
                .filter(Files::isRegularFile)
                .filter(p -> {
                    String name = p.getFileName().toString();
                    return name.startsWith("v") && name.endsWith(".md");
                })
                .sorted()
                .toList();
        }
        assertThat(releaseNotes).as("release notes under docs/releases").isNotEmpty();
        for (Path relNotePath : releaseNotes) {
            String relNote = repoRoot.relativize(relNotePath).toString().replace('\\', '/');
            String text = Files.readString(relNotePath, StandardCharsets.UTF_8);
            assertThat(ISO_DATE_PATTERN.matcher(text).find()).as("%s ISO date", relNote).isTrue();
            assertThat(text).as("%s invalid schema range", relNote).doesNotContain("V30").doesNotContain("V31");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0932")
    @Test
    void internalPrefixPatternIsCaseInsensitive() {
        assertThat(INTERNAL_PREFIX_TOKEN.matcher("AGS-123").find()).isTrue();
        assertThat(INTERNAL_PREFIX_TOKEN.matcher("Ags_slot").find()).isTrue();
        assertThat(INTERNAL_PREFIX_TOKEN.matcher("ags-1").find()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0933")
    @Test
    @DisplayName("hygiene patterns catch internal ledger, ADR, Sonar rule, and private environment tokens while sparing benign text")
    void internalIdentifierPatternsMatchExpectedTokensAndSpareBenignText() {
        assertThat(INTERNAL_PHASE_TOKEN.matcher("round " + "R" + "1 review").find()).isTrue();
        assertThat(INTERNAL_PHASE_TOKEN.matcher("round " + "R" + "3 review").find()).isTrue();
        assertThat(INTERNAL_PHASE_TOKEN.matcher("round " + "R" + "8 review").find()).isTrue();
        assertThat(INTERNAL_PHASE_TOKEN.matcher("round " + "R" + "15 gate").find()).isTrue();
        assertThat(INTERNAL_PHASE_TOKEN.matcher("round " + "R" + "20 gate").find()).isTrue();
        assertThat(INTERNAL_PHASE_TOKEN.matcher("round " + "R" + "100 gate").find()).isTrue();
        assertThat(INTERNAL_PHASE_TOKEN.matcher("phase " + "Wave" + "2 fix").find()).isTrue();
        assertThat(INTERNAL_PHASE_TOKEN.matcher("binds" + "Wave" + "2SecurityKeys").find()).isTrue();
        assertThat(INTERNAL_PHASE_TOKEN.matcher("mem:" + "b8" + "d_cov_1").find()).isTrue();
        assertThat(INTERNAL_PHASE_TOKEN.matcher("(" + "re" + "work " + "R" + "1 and " + "audit" + " F" + "4)").find()).isTrue();
        assertThat(INTERNAL_PHASE_TOKEN.matcher("TC-" + "R" + "3-F" + "6: stale").find()).isTrue();
        assertThat(INTERNAL_PHASE_TOKEN.matcher("local vars r8 and r12 and R2D2 and 0xb8a1").find()).isFalse();

        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("ref " + "ADR" + "-0014").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("ref " + "I" + "-0581").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("ref " + "T" + "-0070").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("ref " + "S" + "-0010").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("ref " + "C" + "-0012").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("ref " + "D" + "-0005").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("ref " + "VER" + "-0042").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("ref " + "SEC" + "-12").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("ref " + "sec" + "01-op").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("prefix_" + "sec" + "01_off").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("SSH_" + "PORTAL-" + "I" + "-0581").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("// (" + "re-" + "audit C2, " + "R" + "3): elevated channel").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("// (" + "re-" + "audit condition 1): sftp init").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("// (" + "re-" + "audit C1): early stop").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("// " + "RE-" + "AUDIT review").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("// audit " + "round " + "R" + "3 finding").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("// audit " + "round 13 finding").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("// round " + "R" + "3 marker").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("// audit " + "condition 2 note").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("(" + "audit" + " F" + "2 and F" + "4)").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("(" + "re" + "work " + "R" + "1 and " + "audit" + " F" + "4)").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("TC-" + "R" + "3-F" + "6: stale").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("(" + "re" + "work): test").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("cases S-01 .. S-10, C0/C1 control ranges, SHA-256 and RFC-9728").find()).isFalse();

        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("suppress " + "java" + ":S3776").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("suppress " + "javascript" + ":S1234").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("suppress " + "typescript" + ":S1234").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("suppress " + "python" + ":S123").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("suppress " + "kotlin" + ":S6518").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("suppress " + "xml" + ":S1234").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("suppress " + "docker" + ":S6504").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("suppress " + "sh" + ":S7679").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("suppress " + "c" + ":S123").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("suppress " + "cpp" + ":S123").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("suppress " + "Web" + ":S1234").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("java:25 and docker:1").find()).isFalse();

        assertThat(isTextFile(Path.of("docker/Dockerfile.java"))).isTrue();
        assertThat(isTextFile(Path.of("native/freerdp-input/Dockerfile"))).isTrue();
        assertThat(isTextFile(Path.of("packaging/debian/control"))).isTrue();
        assertThat(isTextFile(Path.of("packaging/debian/postinst"))).isTrue();
        assertThat(isTextFile(Path.of("java/gradle/verification-metadata.xml"))).isTrue();
        assertThat(isTextFile(Path.of("java/opermand-ssh/src/main/resources/ssh/remote/windows-command-receiver.ps1.tmpl"))).isTrue();
        assertThat(isTextFile(Path.of("java/gradle/wrapper/gradle-wrapper.jar"))).isFalse();

        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("https://" + "sonar.private.dev").find()).isTrue();
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("https://" + "nexus.private.dev").find()).isTrue();
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("https://" + "idea.private.dev").find()).isTrue();
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("https://" + "sonar.internal.lan").find()).isTrue();
        assertThat(INTERNAL_PHASE_TOKEN.matcher("Wave-" + "2").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("sec_" + "01").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("R-" + "0007").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("TC-" + "INT-0342").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("S3-" + "NEW-01").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("F-" + "S11-03").find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("P8B-" + "F01").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("secrets:" + "S1234").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("css:" + "S1234").find()).isTrue();
        assertThat(INTERNAL_SONAR_RULE_TOKEN.matcher("plsql:" + "S1234").find()).isTrue();
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("https://" + "ledger-mcp.private.dev").find()).isTrue();
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("https://" + "ledger-admin.private.dev").find()).isTrue();
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("server " + "test_server_" + "mcp").find()).isTrue();
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("server " + "prod_server_" + "mcp").find()).isTrue();
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("d:\\" + "gemini\\project").find()).isTrue();
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("C:\\Users\\" + "devhost\\work").find()).isTrue();
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("C:\\Users\\operator\\.ssh\\id_ed25519").find()).isFalse();
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("https://approve.example.test").find()).isFalse();

        String javaTestRel = "java/opermand-domain/src/test/java/ExampleTest.java";
        String javaMainRel = "java/opermand-domain/src/main/java/Example.java";
        String tcId = "SSH_" + "PORTAL-TC-UNIT-0001";
        String tcId2 = "SSH_" + "PORTAL-TC-UNIT-0002";
        String jsTestRel = "java/opermand-web/src/test/js/example.test.mjs";
        String pyTestRel = "native/freerdp-input/test_bundle.py";

        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher(
            stripAllowedTestCaseAnnotations(javaTestRel, "@VeridgerCase(\"" + tcId + "\")\nvoid a() {}")
        ).find()).isFalse();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher(
            stripAllowedTestCaseAnnotations(javaTestRel, "@VeridgerCase({\"" + tcId + "\", \"" + tcId2 + "\"})\nvoid a() {}")
        ).find()).isFalse();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher(
            stripAllowedTestCaseAnnotations(jsTestRel, "test('ok', veridgerCase('" + tcId + "', () => {}));")
        ).find()).isFalse();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher(
            stripAllowedTestCaseAnnotations(jsTestRel, "test('ok', veridgerCase(['" + tcId + "', '" + tcId2 + "'], () => {}));")
        ).find()).isFalse();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher(
            stripAllowedTestCaseAnnotations(pyTestRel, "@veridger_case('" + tcId + "')\ndef test_ok(self): pass")
        ).find()).isFalse();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher(
            stripAllowedTestCaseAnnotations(javaTestRel, "// " + tcId)
        ).find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher(
            stripAllowedTestCaseAnnotations(javaMainRel, "@VeridgerCase(\"" + tcId + "\")")
        ).find()).isTrue();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher(
            stripAllowedTestCaseAnnotations(javaTestRel, "@VeridgerCase(\"SSH_" + "PORTAL-I-0001\")")
        ).find()).isTrue();
    }

    private static void assertParityInDirectory(Path dir, Set<String> allowedStandalone) throws IOException {
        Set<String> englishStems = new TreeSet<>();
        Set<String> koreanStems = new TreeSet<>();
        try (Stream<Path> list = Files.list(dir)) {
            for (Path entry : list.filter(Files::isRegularFile).toList()) {
                String name = entry.getFileName().toString();
                if (!name.endsWith(".md") || allowedStandalone.contains(name)) {
                    continue;
                }
                if (name.endsWith(".ko.md")) {
                    koreanStems.add(name.substring(0, name.length() - ".ko.md".length()));
                } else {
                    englishStems.add(name.substring(0, name.length() - ".md".length()));
                }
            }
        }
        assertThat(englishStems).as("1:1 English/Korean doc parity in %s", dir).isEqualTo(koreanStems);
    }

    private static boolean isTextFile(Path file) {
        String name = file.getFileName().toString();
        if (EXTENSIONLESS_TEXT_FILES.contains(name) || name.startsWith("Dockerfile.")) {
            return true;
        }
        return name.endsWith(".java")
            || name.endsWith(".md")
            || name.endsWith(".js")
            || name.endsWith(".mjs")
            || name.endsWith(".sh")
            || name.endsWith(".cmd")
            || name.endsWith(".ps1")
            || name.endsWith(".tmpl")
            || name.endsWith(".py")
            || name.endsWith(".c")
            || name.endsWith(".h")
            || name.endsWith(".patch")
            || name.endsWith(".spec")
            || name.endsWith(".service")
            || name.endsWith(".sql")
            || name.endsWith(".json")
            || name.endsWith(".xml")
            || name.endsWith(".toml")
            || name.endsWith(".html")
            || name.endsWith(".css")
            || name.endsWith(".txt")
            || name.endsWith(".tsv")
            || name.endsWith(".conf")
            || name.endsWith(".env")
            || name.endsWith(".example")
            || name.endsWith(".gradle")
            || name.endsWith(".yml")
            || name.endsWith(".yaml")
            || name.endsWith(".kts")
            || name.endsWith(".properties")
            || name.endsWith(".pw");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1023")
    @Test
    @DisplayName("hygiene patterns catch 2-label private domains, TC kinds with digits, P/TR identifiers, and root text files")
    void hygienePatternsCatchTwoLabelPrivateDomainsAndExtendedIds() {
        for (String host : List.of(
            "https://" + "nex" + "us." + "internal/repo",
            "https://" + "son" + "ar." + "lan/dashboard",
            "https://" + "led" + "ger-mcp." + "internal/mcp",
            "https://" + "son" + "ar." + "local/api",
            "https://" + "id" + "ea." + "local/stream",
            "https://" + "led" + "ger." + "internal/mcp"
        )) {
            assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher(host).find()).as("private host: %s", host).isTrue();
        }
        for (String id : List.of(
            "T" + "C-" + "E2E-0001",
            "P" + "-0015",
            "TR" + "-0025"
        )) {
            assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("see " + id + " details").find()).as("internal id: %s", id).isTrue();
        }
        assertThat(PRIVATE_ENVIRONMENT_TOKEN.matcher("https://github.com/jaeseongs95/Opermand").find()).isFalse();
        assertThat(INTERNAL_LEDGER_OR_AUDIT_TOKEN.matcher("Opermand v4.5.4 public release notes").find()).isFalse();
        assertThat(isTextFile(Path.of("LICENSE"))).isTrue();
        assertThat(isTextFile(Path.of("sonar-project.properties"))).isTrue();
        assertThat(isTextFile(Path.of("postgres.pw"))).isTrue();
    }

    private static Path findRepoRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("README.md")) && Files.isDirectory(current.resolve("docs"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Could not locate repository root");
    }
}
