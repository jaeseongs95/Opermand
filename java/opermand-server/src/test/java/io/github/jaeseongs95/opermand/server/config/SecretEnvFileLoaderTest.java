package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.store.storage.PrivateFileVault;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class SecretEnvFileLoaderTest {

    private final SecretEnvFileLoader loader = new SecretEnvFileLoader();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4268")
    @Test
    @DisplayName("Parses KEY=VALUE, export prefix, comments, blank lines, and single/double quotes into Spring Environment")
    void parsesEnvFileAndRegistersPropertySource(@TempDir Path dir) throws Exception {
        Path envFile = PrivateFileVault.defaultVault().createNewOwnerOnly(dir.resolve("opermand.env"), """
            # Comment line

            BRIDGE_MCP_PORT=39124
            export\tBRIDGE_ADMIN_TOKEN='single-quoted-secret'
            BRIDGE_DISPLAY_NAME="Opermand\\tLine\\r\\n\\"Quoted\\"\\\\End\\x"
            """.getBytes(StandardCharsets.UTF_8));

        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of(SecretEnvFileLoader.FILE_PROPERTY, envFile.toString())));

        loader.postProcessEnvironment(env, new org.springframework.boot.SpringApplication());

        assertThat(env.getProperty("BRIDGE_MCP_PORT")).isEqualTo("39124");
        assertThat(env.getProperty("BRIDGE_ADMIN_TOKEN")).isEqualTo("single-quoted-secret");
        assertThat(env.getProperty("BRIDGE_DISPLAY_NAME")).isEqualTo("Opermand\tLine\r\n\"Quoted\"\\End\\x");
        assertThat(loader.getOrder()).isEqualTo(SecretEnvFileLoader.ORDER);

        DefaultConversionService conversion = new DefaultConversionService();
        conversion.addConverter(new SecretValueConverter());
        conversion.addConverter(new BridgeTargetsConverter());
        BridgeProperties bound = new Binder(ConfigurationPropertySources.get(env), null, conversion).bindOrCreate("bridge", BridgeProperties.class);
        assertThat(bound.mcp().port()).isEqualTo(39124);
        assertThat(bound.admin().token()).isEqualTo(SecretValue.of("single-quoted-secret"));
        assertThat(bound.display().name()).isEqualTo("Opermand\tLine\r\n\"Quoted\"\\End\\x");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4269")
    @Test
    @DisplayName("Skips cleanly when opermand.secret-env-file is unset and fails fast on missing or malformed files without leaking values")
    void skipsWhenUnsetAndFailsOnMalformedEntries(@TempDir Path dir) throws Exception {
        StandardEnvironment emptyEnv = new StandardEnvironment();
        loader.postProcessEnvironment(emptyEnv, new org.springframework.boot.SpringApplication());
        assertThat(emptyEnv.getPropertySources().contains(SecretEnvFileLoader.PROPERTY_SOURCE_NAME)).isFalse();

        Path missing = dir.resolve("does-not-exist.env");
        assertThatThrownBy(() -> loader.loadInto(emptyEnv, missing))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("does not exist");

        Path missingEquals = Files.writeString(dir.resolve("bad1.env"), "NOT_A_PAIR\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> loader.parseFile(missingEquals))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("line 1");

        Path badKey = Files.writeString(dir.resolve("bad2.env"), "BAD$KEY=secret123\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> loader.parseFile(badKey))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("secret123");

        Path unterminated = Files.writeString(dir.resolve("bad3.env"), "BRIDGE_ADMIN_TOKEN=\"unterminated-secret\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> loader.parseFile(unterminated))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unterminated quote")
            .hasMessageNotContaining("unterminated-secret");

        // Rejects oversized secret env files
        Path oversized = PrivateFileVault.defaultVault().createNewOwnerOnly(
            dir.resolve("oversized.env"),
            ("BRIDGE_DISPLAY_NAME=" + "X".repeat(EnvironmentFileEditor.MAX_ENV_FILE_BYTES + 64) + "\n").getBytes(StandardCharsets.UTF_8)
        );
        assertThatThrownBy(() -> loader.loadInto(emptyEnv, oversized))
            .isInstanceOf(RuntimeException.class);

        // Rejects non-owner-only permissions on both POSIX and ACL filesystems
        Path looseSecret = PrivateFileVault.defaultVault().createNewOwnerOnly(
            dir.resolve("loose-secret.env"),
            "BRIDGE_ADMIN_TOKEN=abc\n".getBytes(StandardCharsets.UTF_8)
        );
        io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.widenFileReadPermission(looseSecret);
        assertThatThrownBy(() -> loader.loadInto(emptyEnv, looseSecret))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("owner-only");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4270")
    @Test
    @Tag("windows-only")
    @DisplayName("Rejects unprivileged Windows NTFS junctions on ancestor directory")
    void rejectsWindowsJunctionAncestor(@TempDir Path dir) throws Exception {
        Path realDir = Files.createDirectories(dir.resolve("real-secret-dir"));
        PrivateFileVault.defaultVault().createNewOwnerOnly(
            realDir.resolve("opermand.env"),
            "BRIDGE_ADMIN_TOKEN=hidden\n".getBytes(StandardCharsets.UTF_8)
        );
        Path junction = io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createNtfsJunction(
            dir.resolve("junction-secret-dir"),
            realDir
        );

        StandardEnvironment env = new StandardEnvironment();
        assertThatThrownBy(() -> loader.loadInto(env, junction.resolve("opermand.env")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("unsafe");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4271")
    @Test
    @DisplayName("Rejects UNC, mixed-slash UNC, Win32 device, drive-relative, and reserved device opermand.secret-env-file paths before any OS I/O")
    void rejectsUncMixedSlashAndDevicePathsBeforeIo() {
        for (String unsafeFile : List.of(
            "\\\\127.0.0.1\\share\\secret.env",
            "//127.0.0.1/share/secret.env",
            "\\/127.0.0.1/share/secret.env",
            "/\\127.0.0.1/share/secret.env",
            "\\\\.\\pipe\\secret",
            "\\\\?\\UNC\\127.0.0.1\\share\\secret.env",
            "C:relative\\secret.env",
            "C:\\temp\\NUL.env"
        )) {
            StandardEnvironment env = new StandardEnvironment();
            env.getPropertySources().addFirst(new MapPropertySource("test", Map.of(SecretEnvFileLoader.FILE_PROPERTY, unsafeFile)));
            assertThatThrownBy(() -> loader.postProcessEnvironment(env, new org.springframework.boot.SpringApplication()))
                .as("postProcessEnvironment for %s", unsafeFile)
                .isInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(UnsafeStorageException.class);
        }

        StandardEnvironment env = new StandardEnvironment();
        assertThatThrownBy(() -> loader.loadInto(env, Path.of("\\\\127.0.0.1\\share\\secret.env")))
            .isInstanceOf(IllegalStateException.class)
            .hasCauseInstanceOf(UnsafeStorageException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4272")
    @Test
    @DisplayName("Rejects malformed UTF-8 bytes fail-closed instead of substituting replacement characters")
    void rejectsMalformedUtf8Bytes(@TempDir Path dir) throws Exception {
        Path malformed = dir.resolve("malformed.env");
        Files.write(malformed, new byte[] {'A', '=', (byte) 0xC3, (byte) 0x28, '\n'});

        assertThatThrownBy(() -> loader.parseFile(malformed))
            .isInstanceOf(java.io.UncheckedIOException.class)
            .hasCauseInstanceOf(java.nio.charset.CharacterCodingException.class);
    }
}
