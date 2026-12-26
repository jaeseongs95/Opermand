package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies AGPL-3.0-or-later dependency license policy rules in
 * {@code java/build-logic/src/main/java/io/github/jaeseongs95/opermand/buildlogic/LicenseCheckPlugin.java}
 * so incompatible licenses (EPL-1.0, EPL-2.0, CDDL-1.0) and substring MIT false positives are not accepted.
 */
@VeridgerKind("SEC")
class LicenseCheckPolicyTest {

    private static final String PLUGIN_SOURCE =
        "java/build-logic/src/main/java/io/github/jaeseongs95/opermand/buildlogic/LicenseCheckPlugin.java";

    @VeridgerCase("SSH_PORTAL-TC-SEC-0928")
    @Test
    @DisplayName("license check excludes incompatible EPL/CDDL from allowlist, uses word-boundary MIT matching, and embeds negative self-checks")
    void licenseCheckEnforcesAgplCompatibilityAndWordBoundaries() throws IOException {
        Path repoRoot = findRepoRoot();
        String script = Files.readString(repoRoot.resolve(PLUGIN_SOURCE), StandardCharsets.UTF_8);

        assertThat(script).contains("ALLOWED_LICENSES = Set.of(");
        int allowStart = script.indexOf("ALLOWED_LICENSES = Set.of(");
        int allowEnd = script.indexOf(");", allowStart);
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
        assertThat(script).contains("Apache 2.0 Incompatible Proprietary License");
        assertThat(script).contains("MIT-style custom proprietary");
        assertThat(script).contains("GPL v3.0 without classpath (see FAQ on classpath)");
        assertThat(script).contains("not-really-apache-2.0");
        assertThat(script).contains("lgpl-2.0.html#sec3.0");
        assertThat(script).contains("migrated-from-2.0-to-2.1");
        assertThat(script).contains("https://evil.example/proprietary-only");
        assertThat(script).contains("LICENSE-2.0?custom=1");
        assertThat(script).contains("LICENSE-2.0#sec9");
        assertThat(script).contains("user:pass@opensource.org");
        assertThat(script).contains("file:///etc/passwd");
        assertThat(script).contains("GNU Lesser General Public License v2.1 or later");
        assertThat(script).contains("LOCAL_FILE:");
        assertThat(script).doesNotContain("getSubprojects()");
        assertThat(script).doesNotContain("sub.getProviders().provider(");
        assertThat(script).contains("CheckDependencyLicensesTask");
    }

    private static Path findRepoRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve(PLUGIN_SOURCE))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Could not locate repository root");
    }
}
