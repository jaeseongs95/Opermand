package io.github.jaeseongs95.opermand.store.artifact;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class ArtifactLimitsTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4121")
    @Test
    @DisplayName("the default limits are 512 MiB budget, 64 MiB per file, 256 KiB chunk and 10 minutes of staging")
    void theDefaultsAreThose2xProduct() {
        ArtifactLimits defaults = ArtifactLimits.defaults();

        assertThat(defaults.budgetBytes()).isEqualTo(536_870_912L);
        assertThat(defaults.maxFileBytes()).isEqualTo(67_108_864L);
        assertThat(defaults.chunkBytes()).isEqualTo(262_144);
        assertThat(defaults.uploadTimeToLive()).isEqualTo(Duration.ofMinutes(10));
        assertThat(defaults.diskMarginBytes()).isEqualTo(ArtifactLimits.DEFAULT_DISK_MARGIN_BYTES);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4122")
    @Test
    @DisplayName("a limit that the table could not hold (a file over 64 MiB), a chunk over 256 KiB, a zero budget, a zero or negative time and a negative margin are refused")
    void impossibleLimitsAreRefused() {
        Duration ttl = ArtifactLimits.UPLOAD_TTL;

        assertThatThrownBy(() -> new ArtifactLimits(1, ArtifactLimits.MAX_FILE_BYTES + 1, 1, ttl, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactLimits(1, 1, ArtifactLimits.CHUNK_BYTES + 1, ttl, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactLimits(0, 1, 1, ttl, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactLimits(1, 1, 1, Duration.ZERO, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArtifactLimits(1, 1, 1, ttl, -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4123")
    @Test
    @DisplayName("a budget below the largest file is refused (no file of that size could ever be let in, as OutputLimits refuses a budget below one output); equal is accepted")
    void aBudgetBelowOneFileIsRefused() {
        Duration ttl = ArtifactLimits.UPLOAD_TTL;

        assertThatThrownBy(() -> new ArtifactLimits(9, 10, 1, ttl, 0)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("budget");
        assertThatThrownBy(() -> new ArtifactLimits(ArtifactLimits.MAX_FILE_BYTES - 1, ArtifactLimits.MAX_FILE_BYTES, 1, ttl, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new ArtifactLimits(10, 10, 1, ttl, 0).budgetBytes()).isEqualTo(10);
        assertThat(ArtifactLimits.defaults().budgetBytes()).isGreaterThanOrEqualTo(ArtifactLimits.defaults().maxFileBytes());
    }
}
