package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Verifies public repository hygiene invariants: absence of internal development/audit identifiers,
 * bilingual English/Korean documentation 1:1 parity in {@code docs/}, accurate {@code /health} documentation,
 * and valid ISO 8601 release dates and schema versions in recent release notes.
 */
class PublicRepositoryHygieneTest {

    private static final Pattern INTERNAL_PREFIX_TOKEN = Pattern.compile("\\bags[-_]", Pattern.CASE_INSENSITIVE);
    private static final Pattern INTERNAL_PHASE_TOKEN = Pattern.compile("\\b(?:B8[a-z]|Wave\\s+\\d+|SSH_PORTAL)\\b");
    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("\\b20\\d{2}-\\d{2}-\\d{2}\\b");

    @Test
    @DisplayName("tracked docs, java sources, packaging, and native files contain no internal project or wave markers")
    void repositoryContainsNoInternalIdentifiers() throws IOException {
        Path repoRoot = findRepoRoot();
        for (String relativeDir : List.of("java", "docs", "packaging", "native")) {
            Path root = repoRoot.resolve(relativeDir);
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                List<Path> files = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> !p.toString().replace('\\', '/').contains("/build/"))
                    .filter(p -> !p.toString().replace('\\', '/').contains("/.gradle/"))
                    .filter(p -> !p.getFileName().toString().equals("PublicRepositoryHygieneTest.java"))
                    .filter(PublicRepositoryHygieneTest::isTextFile)
                    .toList();
                for (Path file : files) {
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    String rel = repoRoot.relativize(file).toString().replace('\\', '/');
                    assertThat(INTERNAL_PREFIX_TOKEN.matcher(content).find())
                        .as("internal ags prefix in %s", rel)
                        .isFalse();
                    assertThat(INTERNAL_PHASE_TOKEN.matcher(content).find())
                        .as("internal audit/wave token in %s", rel)
                        .isFalse();
                }
            }
        }
    }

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

        assertParityInDirectory(docsRoot, Set.of());
        assertParityInDirectory(docsRoot.resolve("releases"), Set.of("v3.0.0-github-release.md"));
    }

    @Test
    @DisplayName("README files document /health status UP and v3.4.x release notes cite ISO dates and real schema migrations")
    void readmesAndReleaseNotesMatchRuntimeFacts() throws IOException {
        Path repoRoot = findRepoRoot();
        for (String readmeName : List.of("README.md", "README.ko.md")) {
            String readme = Files.readString(repoRoot.resolve(readmeName), StandardCharsets.UTF_8);
            assertThat(readme).as("%s /health example", readmeName).contains("{\"status\":\"UP\"}");
            assertThat(readme).as("%s stale /health example", readmeName).doesNotContain("{\"status\":\"ok\"}");
        }

        for (String relNote : List.of(
            "docs/releases/v3.4.0.md",
            "docs/releases/v3.4.0.ko.md",
            "docs/releases/v3.4.1.md",
            "docs/releases/v3.4.1.ko.md",
            "docs/releases/v3.4.2.md",
            "docs/releases/v3.4.2.ko.md",
            "docs/releases/v3.4.3.md",
            "docs/releases/v3.4.3.ko.md",
            "docs/releases/v3.5.0.md",
            "docs/releases/v3.5.0.ko.md",
            "docs/releases/v4.0.0.md",
            "docs/releases/v4.0.0.ko.md",
            "docs/releases/v4.0.1.md",
            "docs/releases/v4.0.1.ko.md",
            "docs/releases/v4.1.0.md",
            "docs/releases/v4.1.0.ko.md",
            "docs/releases/v4.2.0.md",
            "docs/releases/v4.2.0.ko.md",
            "docs/releases/v4.2.1.md",
            "docs/releases/v4.2.1.ko.md",
            "docs/releases/v4.2.2.md",
            "docs/releases/v4.2.2.ko.md",
            "docs/releases/v4.3.0.md",
            "docs/releases/v4.3.0.ko.md",
            "docs/releases/v4.3.1.md",
            "docs/releases/v4.3.1.ko.md",
            "docs/releases/v4.3.2.md",
            "docs/releases/v4.3.2.ko.md",
            "docs/releases/v4.3.3.md",
            "docs/releases/v4.3.3.ko.md",
            "docs/releases/v4.3.4.md",
            "docs/releases/v4.3.4.ko.md",
            "docs/releases/v4.4.0.md",
            "docs/releases/v4.4.0.ko.md",
            "docs/releases/v4.5.0.md",
            "docs/releases/v4.5.0.ko.md",
            "docs/releases/v4.5.1.md",
            "docs/releases/v4.5.1.ko.md"
        )) {
            String text = Files.readString(repoRoot.resolve(relNote), StandardCharsets.UTF_8);
            assertThat(ISO_DATE_PATTERN.matcher(text).find()).as("%s ISO date", relNote).isTrue();
            assertThat(text).as("%s invalid schema range", relNote).doesNotContain("V30").doesNotContain("V31");
        }
    }

    @Test
    void internalPrefixPatternIsCaseInsensitive() {
        assertThat(INTERNAL_PREFIX_TOKEN.matcher("AGS-123").find()).isTrue();
        assertThat(INTERNAL_PREFIX_TOKEN.matcher("Ags_slot").find()).isTrue();
        assertThat(INTERNAL_PREFIX_TOKEN.matcher("ags-1").find()).isTrue();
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
        return name.endsWith(".java")
            || name.endsWith(".md")
            || name.endsWith(".js")
            || name.endsWith(".mjs")
            || name.endsWith(".sh")
            || name.endsWith(".cmd")
            || name.endsWith(".ps1")
            || name.endsWith(".py")
            || name.endsWith(".c")
            || name.endsWith(".h")
            || name.endsWith(".patch")
            || name.endsWith(".spec")
            || name.endsWith(".service")
            || name.endsWith(".sql")
            || name.endsWith(".json");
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
