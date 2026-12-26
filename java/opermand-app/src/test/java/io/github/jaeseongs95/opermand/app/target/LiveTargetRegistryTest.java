package io.github.jaeseongs95.opermand.app.target;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.remote.ProfileLookup;
import io.github.jaeseongs95.opermand.app.remote.ProfileMetadataSource;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class LiveTargetRegistryTest {

    private static final Instant NOW = Instant.parse("2026-12-03T00:00:00Z");
    private static final String PIN = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU";

    private static ConnectionProfile conn(AccessMode access, Setting<ProfileAlias> via) {
        return new ConnectionProfile(
            "host.internal",
            22,
            "ops",
            Setting.given(PIN),
            via,
            AuthMethod.KEY,
            Setting.unset(),
            Setting.unset(),
            access,
            TtyMode.NO_TTY
        );
    }

    private static Target target(Toggle enabled) {
        return new Target(
            new TargetId("alpha"),
            TargetDisplayName.of("alpha"),
            new ProfileAlias("alpha_ro"),
            new ProfileAlias("alpha_rw"),
            new ProfileAlias("v1"),
            enabled,
            TargetOs.LINUX,
            WindowsRuntime.none(),
            new CapacityOverride.Inherited(),
            new CapacityOverride.Inherited(),
            new DesktopSettings.NoDesktop()
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4114")
    @Test
    @DisplayName("rejects missing profile and cyclic jump chains on construction")
    void validatesMissingProfilesAndJumpCycles() {
        Target alpha = target(Toggle.ON);
        ManagedTargetSnapshot missingProfile = new ManagedTargetSnapshot(
            1L,
            NOW,
            List.of(),
            List.of(new ManagedTargetRecord(alpha, TargetOrigin.BOOTSTRAP, NOW))
        );
        assertThatThrownBy(() -> new LiveTargetRegistry(missingProfile, new Sha256Digester()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("unknown SSH profile");

        ManagedProfileRecord jumpA = new ManagedProfileRecord(new ProfileAlias("jump_a"), null, TargetOrigin.BOOTSTRAP,
            conn(AccessMode.READ_ONLY, Setting.given(new ProfileAlias("jump_b"))), false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord jumpB = new ManagedProfileRecord(new ProfileAlias("jump_b"), null, TargetOrigin.BOOTSTRAP,
            conn(AccessMode.READ_ONLY, Setting.given(new ProfileAlias("jump_a"))), false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord ro = new ManagedProfileRecord(new ProfileAlias("alpha_ro"), null, TargetOrigin.BOOTSTRAP,
            conn(AccessMode.READ_ONLY, Setting.given(new ProfileAlias("jump_a"))), false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord rw = new ManagedProfileRecord(new ProfileAlias("alpha_rw"), null, TargetOrigin.BOOTSTRAP,
            conn(AccessMode.READ_WRITE, Setting.given(new ProfileAlias("jump_a"))), false, Setting.unset(), null, null, null, NOW);

        ManagedTargetSnapshot cyclic = new ManagedTargetSnapshot(
            1L,
            NOW,
            List.of(jumpA, jumpB, ro, rw),
            List.of(new ManagedTargetRecord(alpha, TargetOrigin.BOOTSTRAP, NOW))
        );
        assertThatThrownBy(() -> new LiveTargetRegistry(cyclic, new Sha256Digester()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Cyclic SSH jump chain");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4115")
    @Test
    @DisplayName("atomically hot-reloads TargetSource, ConfiguredTargets, ProfileSource, and ProfileMetadataSource")
    void hotReloadsSnapshotsAtomically() {
        ManagedTargetSnapshot empty = new ManagedTargetSnapshot(1L, NOW, List.of(), List.of());
        LiveTargetRegistry registry = new LiveTargetRegistry(empty, new Sha256Digester());

        assertThat(registry.entries()).isEmpty();
        assertThat(registry.lookup(new TargetId("alpha"))).isInstanceOf(TargetLookup.NotRegistered.class);
        assertThat(registry.lookup(new ProfileAlias("alpha_rw"))).isInstanceOf(ProfileLookup.NotConfigured.class);
        assertThat(registry.lookupMetadata(new ProfileAlias("alpha_rw"))).isInstanceOf(ProfileMetadataSource.ProfileMetadataLookup.Absent.class);

        ManagedProfileRecord ro = new ManagedProfileRecord(new ProfileAlias("alpha_ro"), new TargetId("alpha"), TargetOrigin.MANAGED,
            conn(AccessMode.READ_ONLY, Setting.unset()), true, Setting.given("svc/ro"), null, null, null, NOW);
        ManagedProfileRecord rw = new ManagedProfileRecord(new ProfileAlias("alpha_rw"), new TargetId("alpha"), TargetOrigin.MANAGED,
            conn(AccessMode.READ_WRITE, Setting.unset()), true, Setting.given("svc/rw"), null, null, null, NOW);
        Target alphaOff = target(Toggle.OFF);

        registry.publish(new ManagedTargetSnapshot(2L, NOW, List.of(ro, rw), List.of(new ManagedTargetRecord(alphaOff, TargetOrigin.MANAGED, NOW))));

        assertThat(registry.currentVersion()).isEqualTo(2L);
        assertThat(registry.entries()).hasSize(1);
        assertThat(registry.lookup(new TargetId("alpha"))).isInstanceOf(TargetLookup.Disabled.class);
        assertThat(registry.lookup(new ProfileAlias("alpha_rw"))).isInstanceOf(ProfileLookup.Found.class);
        assertThat(registry.lookupMetadata(new ProfileAlias("alpha_rw")))
            .isEqualTo(new ProfileMetadataSource.ProfileMetadataLookup.Found(true, Setting.given("svc/rw")));

        Target alphaOn = target(Toggle.ON);
        registry.publish(new ManagedTargetSnapshot(3L, NOW, List.of(ro, rw), List.of(new ManagedTargetRecord(alphaOn, TargetOrigin.MANAGED, NOW))));
        assertThat(registry.lookup(new TargetId("alpha"))).isInstanceOf(TargetLookup.Found.class);
    }
}
