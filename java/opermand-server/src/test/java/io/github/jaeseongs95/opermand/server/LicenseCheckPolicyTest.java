package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Verifies AGPL-3.0-or-later dependency license policy rules in {@code java/gradle/license-check.gradle.kts}
 * so incompatible licenses (EPL-1.0, EPL-2.0, CDDL-1.0) and substring MIT false positives are not accepted.
 */
class LicenseCheckPolicyTest {

    @Test
    @DisplayName("license check excludes incompatible EPL/CDDL from allowlist, uses word-boundary MIT matching, and embeds negative self-checks")
    void licenseCheckEnforcesAgplCompatibilityAndWordBoundaries() throws IOException {
        Path repoRoot = findRepoRoot();
        String script = Files.readString(repoRoot.resolve("java/gradle/license-check.gradle.kts"), StandardCharsets.UTF_8);

        assertThat(script).contains("val allowedLicenses = setOf(");
        int allowStart = script.indexOf("val allowedLicenses = setOf(");
        int allowEnd = script.indexOf(')', allowStart);
        String allowBlock = script.substring(allowStart, allowEnd + 1);
        assertThat(allowBlock)
            .doesNotContain("EPL-1.0")
            .doesNotContain("EPL-2.0")
            .doesNotContain("CDDL-1.0");

        assertThat(script).doesNotContain("combined.contains(\"mit\")");
        assertThat(script).contains("MIT_ZERO_REGEX");
        assertThat(script).contains("MIT_WORD_REGEX");
        assertThat(script).contains("\\\\bmit\\\\b");
        assertThat(script).contains("verifyLicensePolicyRules()");
        assertThat(script).contains("Limited Proprietary License");
        assertThat(script).contains("Permitted Distribution Terms");
        assertThat(script).contains("Submitted Contributor Agreement");
    }

    private static Path findRepoRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("java/gradle/license-check.gradle.kts"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Could not locate repository root");
    }
}
