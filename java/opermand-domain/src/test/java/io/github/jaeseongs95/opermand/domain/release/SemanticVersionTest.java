package io.github.jaeseongs95.opermand.domain.release;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class SemanticVersionTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3803")
    @Test
    @DisplayName("a version is read with a v prefix and a pre-release, and a text that is no version gives nothing")
    void parsing() {
        assertThat(SemanticVersion.parse("v2.4.0")).map(SemanticVersion::normalized).hasValue("2.4.0");
        assertThat(SemanticVersion.parse("2.4.1-rc.1")).map(SemanticVersion::normalized).hasValue("2.4.1-rc.1");
        assertThat(SemanticVersion.parse(" 3.0.0+build.5 ")).map(SemanticVersion::normalized).hasValue("3.0.0");
        for (String text : new String[] {"invalid", "", "2.4", "2.4.0.1", "02.4.0", "2.4.0-", "2.4.0-a..b", "V2.4.0", "1.2.3-ä", "1.2.3-00", "1.2.3-01", "1.2.3-alpha.01"}) {
            assertThat(SemanticVersion.parse(text)).as("text '%s'", text).isEmpty();
        }
        assertThat(SemanticVersion.parse("1.2.3-0a")).map(SemanticVersion::normalized).hasValue("1.2.3-0a");
        assertThat(SemanticVersion.parse("1.2.3-0")).map(SemanticVersion::normalized).hasValue("1.2.3-0");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new SemanticVersion(1, 2, 3, java.util.List.of("01")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3804")
    @Test
    @DisplayName("versions are compared by number, a release is above its pre-releases, identifiers are compared one by one")
    void ordering() {
        assertThat(compare("2.5.0", "2.4.0")).isEqualTo(1);
        assertThat(compare("2.4.0", "2.4.0")).isZero();
        assertThat(compare("2.3.9", "2.4.0")).isEqualTo(-1);
        assertThat(compare("2.4.0", "2.4.0-rc.1")).isEqualTo(1);
        assertThat(compare("2.4.0-rc.1", "2.4.0-rc.2")).isEqualTo(-1);
        assertThat(compare("2.4.0-rc.2", "2.4.0-rc.10")).as("numbers compare as numbers").isEqualTo(-1);
        assertThat(compare("2.4.0-rc", "2.4.0-rc.1")).as("a shorter list is lower").isEqualTo(-1);
        assertThat(compare("2.4.0-1", "2.4.0-alpha")).as("a number is lower than a word").isEqualTo(-1);
        assertThat(compare("2.4.0-alpha", "2.4.0-beta")).isEqualTo(-1);
        assertThat(compare("v10.0.0", "9.99.99")).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4373")
    @Test
    @DisplayName("SemVer build metadata rejects empty dot-separated identifiers and values longer than 64 characters")
    void buildMetadataBoundaries() {
        for (String invalid : new String[] {
            "1.2.3+a..b",
            "1.2.3+.",
            "1.2.3+a.",
            "1.2.3+.a",
            "1.2.3+",
            "1.2.3+" + "a".repeat(65)
        }) {
            assertThat(SemanticVersion.parse(invalid)).as("invalid build metadata '%s'", invalid).isEmpty();
        }
        assertThat(SemanticVersion.parse("1.2.3+exp.sha.5114f85")).map(SemanticVersion::normalized).hasValue("1.2.3");
        assertThat(SemanticVersion.parse("1.2.3+" + "a".repeat(64))).map(SemanticVersion::normalized).hasValue("1.2.3");
    }

    private static int compare(String left, String right) {
        return Integer.signum(SemanticVersion.parse(left).orElseThrow().compareTo(SemanticVersion.parse(right).orElseThrow()));
    }
}
