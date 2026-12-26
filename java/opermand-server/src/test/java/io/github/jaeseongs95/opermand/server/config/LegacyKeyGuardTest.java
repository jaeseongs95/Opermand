package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.Map;

import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class LegacyKeyGuardTest {

    private final LegacyKeyGuard guard = new LegacyKeyGuard();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4353")
    @ParameterizedTest
    @ValueSource(strings = {
        "BRIDGE_ACCESS_TEAM_DOMAIN",
        "BRIDGE_ACCESS_AUD",
        "BRIDGE_ACCESS_OWNER_EMAILS",
        "BRIDGE_OIDC_OWNER_EMAILS",
        "BRIDGE_OIDC_JWKS_URL",
        "BRIDGE_AUDIT_PATH",
        "BRIDGE_TRANSFER_ROOT",
        "BRIDGE_COMMAND_AUTOMATION",
        "BRIDGE_JEV_ENABLED",
        "BRIDGE_JEV_MAX_CALLS",
        "BRIDGE_JEV_KEY_REF",
        "JEV_API_KEY"
    })
    @DisplayName("rejects every removed 2.x key with upgrade guide pointer and never echoes its value")
    void rejectsEveryRemovedKeyWithoutLeakingValue(String removedKey) {
        String sensitiveValue = "super-secret-value-999";
        StandardEnvironment env = cleanEnvironment(Map.of(removedKey, sensitiveValue));

        assertThatThrownBy(() -> guard.validate(env))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(removedKey)
            .hasMessageContaining(LegacyKeyGuard.UPGRADE_GUIDE_SECTION)
            .hasMessageNotContaining(sensitiveValue);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4354")
    @Test
    @DisplayName("rejects unknown BRIDGE_* and bridge.* keys while accepting all allowed keys and non-bridge keys")
    void rejectsUnknownBridgeKeysAndAllowsValidKeys() {
        StandardEnvironment invalid = cleanEnvironment(Map.of("bridge.unknown.option", "secret-val", "BRIDGE_FOO_BAR", "other-val"));
        assertThatThrownBy(() -> guard.validate(invalid))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("bridge.unknown.option")
            .hasMessageContaining("BRIDGE_FOO_BAR")
            .hasMessageNotContaining("secret-val")
            .hasMessageNotContaining("other-val");

        StandardEnvironment valid = cleanEnvironment(Map.of(
            "BRIDGE_MCP_PORT", "39124",
            "bridge.admin.port", "39125",
            "spring.application.name", "opermand"
        ));
        guard.validate(valid);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4355")
    @Test
    @DisplayName("Applies default H2 JDBC URL under BRIDGE_DATA_DIR only when spring.datasource.url is unset")
    void appliesDefaultH2DatasourceUrl(@TempDir Path dir) {
        StandardEnvironment env = cleanEnvironment(Map.of("BRIDGE_DATA_DIR", dir.toString()));
        guard.postProcessEnvironment(env, new org.springframework.boot.SpringApplication());
        String expectedPrefix = "jdbc:h2:file:" + dir.toAbsolutePath().normalize().resolve("portal").toString().replace('\\', '/');
        assertThat(env.getProperty("spring.datasource.url")).isEqualTo(expectedPrefix);

        StandardEnvironment explicit = cleanEnvironment(Map.of(
            "BRIDGE_DATA_DIR", dir.toString(),
            "spring.datasource.url", "jdbc:h2:mem:custom"
        ));
        guard.postProcessEnvironment(explicit, new org.springframework.boot.SpringApplication());
        assertThat(explicit.getProperty("spring.datasource.url")).isEqualTo("jdbc:h2:mem:custom");
        assertThat(SecretEnvFileLoader.ORDER).isLessThan(RuntimeEnvOverrideLoader.ORDER);
        assertThat(RuntimeEnvOverrideLoader.ORDER).isLessThan(LegacyKeyGuard.ORDER);
        assertThat(guard.getOrder()).isEqualTo(LegacyKeyGuard.ORDER);

        for (String badDir : new String[] {
            dir + ";INIT=RUNSCRIPT FROM 'evil.sql'",
            dir + "\n;INIT=evil",
            dir + "\r;INIT=evil",
            dir + "\0bad"
        }) {
            StandardEnvironment badEnv = cleanEnvironment(Map.of("BRIDGE_DATA_DIR", badDir));
            assertThatThrownBy(() -> guard.applyDefaultDataSource(badEnv))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("delimiter or control character");
        }

        for (String uncOrDeviceDir : new String[] {
            "\\\\evil.example\\share\\data",
            "//evil.example/share/data",
            "\\/evil.example/share/data",
            "C:relative-data",
            "CON "
        }) {
            StandardEnvironment unsafeEnv = cleanEnvironment(Map.of("bridge.data.dir", uncOrDeviceDir));
            assertThatThrownBy(() -> guard.applyDefaultDataSource(unsafeEnv))
                .isInstanceOf(UnsafeStorageException.class)
                .hasMessageContaining("UNC network share");
        }
    }

    private static StandardEnvironment cleanEnvironment(Map<String, Object> properties) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().forEach(ps -> {});
        // Replace default OS/JVM sources so host environment variables cannot pollute unit assertions
        for (String name : env.getPropertySources().stream().map(org.springframework.core.env.PropertySource::getName).toList()) {
            env.getPropertySources().remove(name);
        }
        env.getPropertySources().addFirst(new MapPropertySource("test", properties));
        return env;
    }
}
