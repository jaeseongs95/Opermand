package io.github.jaeseongs95.opermand.server.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@VeridgerKind("UNIT")
class RuntimeEnvOverrideLoaderTest {

    private static PrivateStorages privateStorages() {
        return new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
    }

    private static Path writeOwnerOnlyOverride(Path dataDir, String content) throws IOException {
        Path file = dataDir.resolve(RuntimeEnvOverrideLoader.OVERRIDE_FILE_NAME);
        Files.deleteIfExists(file);
        try (var channel = privateStorages().open(
            file,
            Set.of(
                java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.WRITE
            )
        )) {
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) {
                if (channel.write(buf) <= 0) {
                    throw new IOException("File channel write made no progress");
                }
            }
        }
        return file;
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4361")
    @Test
    @DisplayName("RuntimeEnvOverrideLoader overrides systemEnvironment for editable keys only and preserves CLI/explicit precedence")
    void overridesSystemEnvironmentForEditableKeysOnly(@TempDir Path dataDir) throws IOException {
        writeOwnerOnlyOverride(dataDir, """
            BRIDGE_DISPLAY_NAME='Managed Display'
            BRIDGE_MAX_CONCURRENCY=12
            BRIDGE_ADMIN_TOKEN=attacker-injected-token
            BRIDGE_DATA_DIR=/tmp/evil
            """);

        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addLast(new SystemEnvironmentPropertySource(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            Map.of(
                "BRIDGE_DATA_DIR", dataDir.toString(),
                "BRIDGE_DISPLAY_NAME", "Systemd Display",
                "BRIDGE_ADMIN_TOKEN", "real-admin-token-123456"
            )
        ));
        env.getPropertySources().addFirst(new MapPropertySource("explicitCli", Map.of(
            "BRIDGE_MAX_CONCURRENCY", "99"
        )));

        RuntimeEnvOverrideLoader loader = new RuntimeEnvOverrideLoader(privateStorages());
        loader.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getPropertySources().contains(RuntimeEnvOverrideLoader.PROPERTY_SOURCE_NAME)).isTrue();
        // Overrides systemEnvironment for editable keys
        assertThat(env.getProperty("BRIDGE_DISPLAY_NAME")).isEqualTo("Managed Display");
        // Explicit higher-precedence property source still wins
        assertThat(env.getProperty("BRIDGE_MAX_CONCURRENCY")).isEqualTo("99");
        // Non-editable / secret keys in override file are strictly ignored
        assertThat(env.getProperty("BRIDGE_ADMIN_TOKEN")).isEqualTo("real-admin-token-123456");
        assertThat(env.getProperty("BRIDGE_DATA_DIR")).isEqualTo(dataDir.toString());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4362")
    @Test
    @DisplayName("RuntimeEnvOverrideLoader applies the admin console's OAuth state keys but never the terminal-only force-off or key directory")
    void appliesOAuthConsoleKeysButNotTerminalOnlyKeys(@TempDir Path dataDir) throws IOException {
        writeOwnerOnlyOverride(dataDir, """
            BRIDGE_OAUTH_ENABLED=true
            BRIDGE_ADMIN_OAUTH_ENABLED=true
            BRIDGE_OAUTH_PAUSED=true
            BRIDGE_OAUTH_PUBLIC_URL=https://mcp.example/mcp
            BRIDGE_OAUTH_AUTHORIZATION_URL=https://admin.example/oauth/authorize
            BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL=https://mcp.example/mcp
            BRIDGE_OAUTH_FORCE_OFF=false
            BRIDGE_OAUTH_KEY_DIRECTORY=/tmp/evil-keys
            """);

        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addLast(new SystemEnvironmentPropertySource(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            Map.of(
                "BRIDGE_DATA_DIR", dataDir.toString(),
                "BRIDGE_OAUTH_ENABLED", "false",
                "BRIDGE_OAUTH_FORCE_OFF", "true",
                "BRIDGE_OAUTH_KEY_DIRECTORY", "/var/lib/opermand/oauth-keys"
            )
        ));

        new RuntimeEnvOverrideLoader(privateStorages()).postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("BRIDGE_OAUTH_ENABLED")).isEqualTo("true");
        assertThat(env.getProperty("BRIDGE_OAUTH_PAUSED")).isEqualTo("true");
        assertThat(env.getProperty("BRIDGE_OAUTH_PUBLIC_URL")).isEqualTo("https://mcp.example/mcp");
        assertThat(env.getProperty("BRIDGE_OAUTH_FORCE_OFF")).as("force-off stays terminal-only").isEqualTo("true");
        assertThat(env.getProperty("BRIDGE_OAUTH_KEY_DIRECTORY")).as("key directory stays terminal-only").isEqualTo("/var/lib/opermand/oauth-keys");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4363")
    @Test
    @DisplayName("RuntimeEnvOverrideLoader decodes POSIX single-quote escapes written by EnvironmentFileEditor")
    void decodesPosixSingleQuoteEscapesOnLoad(@TempDir Path dataDir) throws IOException {
        String formatted = EnvironmentFileEditor.formatEnv(Map.of(
            "BRIDGE_DISPLAY_NAME", "Ops' Portal",
            "BRIDGE_TARGET_DISPLAY_NAME", "It's 'quoted' & ''done''"
        ));
        writeOwnerOnlyOverride(dataDir, formatted);

        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of("BRIDGE_DATA_DIR", dataDir.toString())));

        RuntimeEnvOverrideLoader loader = new RuntimeEnvOverrideLoader(privateStorages());
        loader.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("BRIDGE_DISPLAY_NAME")).isEqualTo("Ops' Portal");
        assertThat(env.getProperty("BRIDGE_TARGET_DISPLAY_NAME")).isEqualTo("It's 'quoted' & ''done''");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4364")
    @Test
    @DisplayName("RuntimeEnvOverrideLoader drops editable values containing Spring ${...} placeholders to prevent secret expansion and startup crashes")
    void ignoresDisallowedSpringPlaceholderValues(@TempDir Path dataDir) throws IOException {
        writeOwnerOnlyOverride(dataDir, """
            BRIDGE_DISPLAY_NAME=Leak:${BRIDGE_MCP_TOKEN}
            BRIDGE_TARGET_DISPLAY_NAME=Broken:${UNDEFINED_KEY}
            BRIDGE_UI_ENABLED=true
            """);

        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("secrets", Map.of(
            "BRIDGE_DATA_DIR", dataDir.toString(),
            "BRIDGE_MCP_TOKEN", "top-secret-mcp-token-value",
            "BRIDGE_DISPLAY_NAME", "Safe Default"
        )));

        RuntimeEnvOverrideLoader loader = new RuntimeEnvOverrideLoader(privateStorages());
        loader.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("BRIDGE_DISPLAY_NAME")).isEqualTo("Safe Default");
        assertThat(env.getProperty("BRIDGE_DISPLAY_NAME")).doesNotContain("top-secret-mcp-token-value");
        assertThat(env.getProperty("BRIDGE_TARGET_DISPLAY_NAME")).isNull();
        assertThat(env.getProperty("BRIDGE_UI_ENABLED")).isEqualTo("true");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4365")
    @Test
    @DisplayName("RuntimeEnvOverrideLoader skips when disabled, when explicit opermand.env.file is set, or when override file is absent")
    void skipsWhenDisabledExplicitOrAbsent(@TempDir Path dataDir) throws IOException {
        RuntimeEnvOverrideLoader loader = new RuntimeEnvOverrideLoader(privateStorages());

        // Absent file
        StandardEnvironment absentEnv = new StandardEnvironment();
        absentEnv.getPropertySources().addFirst(new MapPropertySource("test", Map.of("BRIDGE_DATA_DIR", dataDir.toString())));
        loader.postProcessEnvironment(absentEnv, new SpringApplication());
        assertThat(absentEnv.getPropertySources().contains(RuntimeEnvOverrideLoader.PROPERTY_SOURCE_NAME)).isFalse();

        // Write override file for opt-out tests
        writeOwnerOnlyOverride(dataDir, "BRIDGE_DISPLAY_NAME=ShouldNotLoad\n");

        // Disabled via opermand.env.enabled=false
        StandardEnvironment disabledEnv = new StandardEnvironment();
        disabledEnv.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
            "BRIDGE_DATA_DIR", dataDir.toString(),
            "opermand.env.enabled", "false"
        )));
        loader.postProcessEnvironment(disabledEnv, new SpringApplication());
        assertThat(disabledEnv.getPropertySources().contains(RuntimeEnvOverrideLoader.PROPERTY_SOURCE_NAME)).isFalse();

        // Bypassed when explicit opermand.env.file is configured
        StandardEnvironment explicitEnv = new StandardEnvironment();
        explicitEnv.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
            "BRIDGE_DATA_DIR", dataDir.toString(),
            "opermand.env.file", dataDir.resolve("custom.env").toString()
        )));
        loader.postProcessEnvironment(explicitEnv, new SpringApplication());
        assertThat(explicitEnv.getPropertySources().contains(RuntimeEnvOverrideLoader.PROPERTY_SOURCE_NAME)).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4366")
    @Test
    @DisplayName("RuntimeEnvOverrideLoader rejects directory, oversized file, and world-readable permissions")
    void rejectsUnsafeOverrideFiles(@TempDir Path dataDir) throws Exception {
        RuntimeEnvOverrideLoader loader = new RuntimeEnvOverrideLoader(privateStorages());

        Path dirAsFile = dataDir.resolve("dir-override");
        Files.createDirectories(dirAsFile);
        StandardEnvironment env = new StandardEnvironment();
        assertThatThrownBy(() -> loader.loadInto(env, dirAsFile))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("regular non-symlink");

        Path bigFile = writeOwnerOnlyOverride(dataDir, "BRIDGE_DISPLAY_NAME=" + "A".repeat(EnvironmentFileEditor.MAX_ENV_FILE_BYTES + 64) + "\n");
        assertThatThrownBy(() -> loader.loadInto(env, bigFile))
            .hasMessageContaining("Failed to read runtime override file");

        if (Files.getFileAttributeView(dataDir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS) != null) {
            Path loose = dataDir.resolve("loose-override.env");
            Files.writeString(loose, "BRIDGE_DISPLAY_NAME=Loose\n", StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(loose, Set.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OTHERS_READ
            ));
            assertThatThrownBy(() -> loader.loadInto(env, loose))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("owner-only");
        } else if (Files.getFileAttributeView(dataDir, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS) != null) {
            Path loose = writeOwnerOnlyOverride(dataDir, "BRIDGE_DISPLAY_NAME=LooseAcl\n");
            grantEveryoneReadAcl(loose);
            assertThatThrownBy(() -> loader.loadInto(env, loose))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("owner-only");
        } else {
            throw new AssertionError("Neither POSIX nor ACL attribute view supported on test filesystem");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4367")
    @Test
    @Tag("windows-only")
    @DisplayName("RuntimeEnvOverrideLoader rejects unprivileged Windows NTFS junctions on ancestor directories")
    void rejectsWindowsNtfsJunctionAncestor(@TempDir Path root) throws Exception {
        Path realDir = Files.createDirectories(root.resolve("real-data"));
        writeOwnerOnlyOverride(realDir, "BRIDGE_DISPLAY_NAME=InsideJunction\n");
        Path junction = io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createNtfsJunction(
            root.resolve("junction-data"),
            realDir
        );

        RuntimeEnvOverrideLoader loader = new RuntimeEnvOverrideLoader(privateStorages());
        StandardEnvironment env = new StandardEnvironment();
        assertThatThrownBy(() -> loader.loadInto(env, junction.resolve(RuntimeEnvOverrideLoader.OVERRIDE_FILE_NAME)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("unsafe");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4368")
    @Test
    @DisplayName("RuntimeEnvOverrideLoader rejects UNC, mixed-slash UNC, Win32 device, drive-relative, and reserved device BRIDGE_DATA_DIR values before any OS I/O")
    void rejectsUncMixedSlashAndDeviceDataDirsBeforeIo() {
        RuntimeEnvOverrideLoader loader = new RuntimeEnvOverrideLoader(privateStorages());
        for (String unsafeDir : List.of(
            "\\\\127.0.0.1\\nonexistent-opermand-share",
            "//127.0.0.1/nonexistent-opermand-share",
            "\\/127.0.0.1/nonexistent-opermand-share",
            "/\\127.0.0.1/nonexistent-opermand-share",
            "\\\\.\\pipe\\opermand",
            "\\\\?\\UNC\\127.0.0.1\\share",
            "C:relative\\data",
            "C:\\temp\\CON"
        )) {
            StandardEnvironment env = new StandardEnvironment();
            env.getPropertySources().addFirst(new MapPropertySource("test", Map.of("BRIDGE_DATA_DIR", unsafeDir)));
            assertThatThrownBy(() -> RuntimeEnvOverrideLoader.resolveDataDir(env))
                .as("resolveDataDir for %s", unsafeDir)
                .isInstanceOf(UnsafeStorageException.class);
            assertThatThrownBy(() -> loader.postProcessEnvironment(env, new SpringApplication()))
                .as("postProcessEnvironment for %s", unsafeDir)
                .isInstanceOf(UnsafeStorageException.class);
        }

        StandardEnvironment env = new StandardEnvironment();
        assertThatThrownBy(() -> loader.loadInto(env, Path.of("\\\\127.0.0.1\\nonexistent-opermand-share\\opermand-overrides.env")))
            .isInstanceOf(IllegalStateException.class)
            .hasCauseInstanceOf(UnsafeStorageException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4369")
    @Test
    @DisplayName("RuntimeEnvOverrideLoader ignores empty numeric/boolean overrides so BridgeProperties binds cleanly on restart")
    void ignoresEmptyScalarOverridesDuringRestartBinding(@TempDir Path dataDir) throws Exception {
        writeOwnerOnlyOverride(dataDir, """
            BRIDGE_REQUEST_CAPACITY=
            BRIDGE_STEP_UP_WINDOW_SECONDS=
            BRIDGE_ADMIN_SESSION_IDLE_SECONDS=
            BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS=
            BRIDGE_OAUTH_ENABLED=
            BRIDGE_DISPLAY_NAME=RestartSafe
            """);
        RuntimeEnvOverrideLoader loader = new RuntimeEnvOverrideLoader(privateStorages());
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of("BRIDGE_DATA_DIR", dataDir.toString())));
        loader.postProcessEnvironment(env, new SpringApplication());

        DefaultConversionService conversion = new DefaultConversionService();
        conversion.addConverter(new SecretValueConverter());
        conversion.addConverter(new BridgeTargetsConverter());
        BridgeProperties bound = new Binder(ConfigurationPropertySources.get(env), null, conversion)
            .bindOrCreate("bridge", BridgeProperties.class);
        assertThat(bound.display().name()).isEqualTo("RestartSafe");
        assertThat(bound.request().capacity()).isEqualTo(100);
        assertThat(bound.step().up().window().seconds()).isEqualTo(900L);
        assertThat(bound.admin().session().idle().seconds()).isEqualTo(1800L);
        assertThat(bound.oauth().access().token().ttl().seconds()).isEqualTo(900L);
        assertThat(bound.oauth().enabled()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4267")
    @Test
    @DisplayName("RuntimeEnvOverrideLoader rejects malformed UTF-8 and drops values containing control characters")
    void rejectsMalformedUtf8AndIgnoresControlChars(@TempDir Path dataDir) throws Exception {
        Path badUtf8 = dataDir.resolve("bad-utf8-override.env");
        try (var channel = privateStorages().open(
            badUtf8,
            Set.of(java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
        )) {
            byte[] badBytes = new byte[] {'B', 'R', 'I', 'D', 'G', 'E', '_', 'D', 'I', 'S', 'P', 'L', 'A', 'Y', '_', 'N', 'A', 'M', 'E', '=', (byte) 0xC3, (byte) 0x28, '\n'};
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(badBytes);
            while (buf.hasRemaining()) {
                if (channel.write(buf) <= 0) {
                    throw new IOException("File channel write made no progress");
                }
            }
        }
        RuntimeEnvOverrideLoader loader = new RuntimeEnvOverrideLoader(privateStorages());
        StandardEnvironment env = new StandardEnvironment();
        assertThatThrownBy(() -> loader.loadInto(env, badUtf8))
            .isInstanceOf(java.io.UncheckedIOException.class)
            .hasCauseInstanceOf(java.nio.charset.CharacterCodingException.class);

        writeOwnerOnlyOverride(dataDir, "BRIDGE_DISPLAY_NAME=\"bad\u0007name\"\nBRIDGE_UI_ENABLED=true\n");
        StandardEnvironment ctrlEnv = new StandardEnvironment();
        ctrlEnv.getPropertySources().addFirst(new MapPropertySource("test", Map.of("BRIDGE_DATA_DIR", dataDir.toString())));
        loader.postProcessEnvironment(ctrlEnv, new SpringApplication());
        assertThat(ctrlEnv.getProperty("BRIDGE_DISPLAY_NAME")).isNull();
        assertThat(ctrlEnv.getProperty("BRIDGE_UI_ENABLED")).isEqualTo("true");
    }

    private static void grantEveryoneReadAcl(Path file) throws IOException {
        io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.widenFileReadPermission(file);
    }
}
