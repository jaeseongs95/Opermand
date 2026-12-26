package io.github.jaeseongs95.opermand.ssh.platform;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Direct boundary and security-regression tests for {@link SharedCommandUtilityRules} covering inputs
 * that higher layers reject earlier (such as null URLs, ISO control characters, UTF-8 BOM, and Windows drive-letter/ADS edge cases).
 */
@VeridgerKind("SEC")
class SharedCommandUtilityRulesTest {

    private final SharedCommandUtilityRules rules = new SharedCommandUtilityRules();

    @VeridgerCase("SSH_PORTAL-TC-SEC-0735")
    @Test
    @DisplayName("isExplicitHttpUrl rejects null, empty, control characters, BOM, and Unicode spaces while accepting valid HTTP(S) URLs")
    void explicitHttpUrlRejectsControlBomAndNull() {
        assertThat(rules.isExplicitHttpUrl(null)).isFalse();
        assertThat(rules.isExplicitHttpUrl("")).isFalse();
        assertThat(rules.isExplicitHttpUrl("https://example.com/\u0007")).isFalse();
        assertThat(rules.isExplicitHttpUrl("https://example.com/\u007f")).isFalse();
        assertThat(rules.isExplicitHttpUrl("https://example.com/\ufeff")).isFalse();
        assertThat(rules.isExplicitHttpUrl("https://example.com/\u00a0")).isFalse();
        assertThat(rules.isExplicitHttpUrl("https://example.com/ space")).isFalse();
        assertThat(rules.isExplicitHttpUrl("ftp://example.com/file")).isFalse();
        assertThat(rules.isExplicitHttpUrl("http:///path")).isFalse();

        assertThat(rules.isExplicitHttpUrl("http://example.com/health")).isTrue();
        assertThat(rules.isExplicitHttpUrl("HTTPS://example.com:8443/v1")).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0736")
    @Test
    @DisplayName("hasRemoteColonSpec distinguishes Windows drive paths from non-letter prefixes and NTFS alternate data streams")
    void remoteColonSpecDistinguishesDrivePathsFromStreamsAndNonLetters() {
        assertThat(SharedCommandUtilityRules.hasRemoteColonSpec("C:\\temp\\archive.tar", true)).isFalse();
        assertThat(SharedCommandUtilityRules.hasRemoteColonSpec("C:\\temp\\archive.tar", false)).isTrue();
        assertThat(SharedCommandUtilityRules.hasRemoteColonSpec("1:archive.tar", true)).isTrue();
        assertThat(SharedCommandUtilityRules.hasRemoteColonSpec("C:\\temp\\archive.tar:stream", true)).isTrue();
        assertThat(SharedCommandUtilityRules.hasRemoteColonSpec("plain.tar", true)).isFalse();
    }
}
