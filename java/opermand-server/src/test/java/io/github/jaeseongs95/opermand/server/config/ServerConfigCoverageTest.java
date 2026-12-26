package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.app.i18n.PortalMessages;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.remote.HostKeyMode;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartOutcome;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRefusalReason;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import java.io.ByteArrayInputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileStoreAttributeView;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.mock.env.MockEnvironment;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class ServerConfigCoverageTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4273")
    @Test
    @DisplayName("SettingsKeys.parse rejects malformed catalog JSON structures and skips unknown removedKeys fields")
    void settingsKeysParseBoundaries() {
        assertThatThrownBy(() -> SettingsKeys.parse(stream("[]")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("JSON object");
        assertThatThrownBy(() -> SettingsKeys.parse(stream("{\"allowedKeys\":{}}")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("JSON array");
        assertThatThrownBy(() -> SettingsKeys.parse(stream("{\"defaults\":[]}")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("JSON object");
        assertThatThrownBy(() -> SettingsKeys.parse(stream("{\"removedKeys\":{}}")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("removedKeys");
        assertThatThrownBy(() -> SettingsKeys.parse(stream("{\"removedKeys\":[\"not-an-object\"]}")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("object inside removedKeys");

        SettingsKeys parsed = SettingsKeys.parse(stream("""
            {
              "keyPrefix": "BRIDGE_",
              "adminAuthModes": ["token"],
              "allowedKeys": ["BRIDGE_MCP_PORT"],
              "defaults": {"BRIDGE_MCP_PORT": "39124"},
              "removedKeys": [
                {"key": "OLD_KEY", "reason": "gone", "extra": {"nested": true}},
                {"key": "ONLY_KEY"},
                {"reason": "only-reason"}
              ],
              "unknownTopLevel": [1, 2]
            }
            """));
        assertThat(parsed.removedKeys()).containsOnlyKeys("OLD_KEY");
        assertThat(parsed.allowedKeys()).containsExactly("BRIDGE_MCP_PORT");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4274")
    @Test
    @DisplayName("SecretEnvFileLoader handles blank property, read IO errors, export tabs, key classes, and quote escapes")
    void secretEnvFileLoaderBoundaries(@TempDir Path tempDir) throws Exception {
        SecretEnvFileLoader loader = new SecretEnvFileLoader();

        MockEnvironment blankEnv = new MockEnvironment().withProperty(SecretEnvFileLoader.FILE_PROPERTY, "   ");
        loader.postProcessEnvironment(blankEnv, new SpringApplication());
        assertThat(blankEnv.getPropertySources().contains(SecretEnvFileLoader.PROPERTY_SOURCE_NAME)).isFalse();

        assertThatThrownBy(() -> loader.parseFile(tempDir))
            .isInstanceOf(UncheckedIOException.class);

        Path envFile = tempDir.resolve("rich.env");
        Files.writeString(envFile, """
            # comment
            export\tbridge.key-1_aZ0 = "line1\\nline2\\r\\t\\"\\\\\\q\\"end"
            export SPACE_EXPORT = "trailing-backslash\\\\"
            SINGLE_KEY = 'single-val'
            SHORT_VAL = x
            EMPTY_VAL =
            """, StandardCharsets.UTF_8);
        Map<String, Object> parsed = loader.parseFile(envFile);
        assertThat(parsed.get("bridge.key-1_aZ0")).isEqualTo("line1\nline2\r\t\"\\\\q\"end");
        assertThat(parsed.get("SPACE_EXPORT")).isEqualTo("trailing-backslash\\");
        assertThat(parsed.get("SINGLE_KEY")).isEqualTo("single-val");
        assertThat(parsed.get("SHORT_VAL")).isEqualTo("x");
        assertThat(parsed.get("EMPTY_VAL")).isEqualTo("");

        Path escapedClosingQuote = tempDir.resolve("bad-escaped-closing-quote.env");
        Files.writeString(escapedClosingQuote, "KEY=\"trailing-backslash\\\"\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> loader.parseFile(escapedClosingQuote))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unterminated");

        Path unterminatedSingle = tempDir.resolve("bad-single.env");
        Files.writeString(unterminatedSingle, "KEY='unterminated\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> loader.parseFile(unterminatedSingle))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unterminated");

        Path unterminatedDouble = tempDir.resolve("bad-double.env");
        Files.writeString(unterminatedDouble, "KEY=\"unterminated\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> loader.parseFile(unterminatedDouble))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unterminated");

        Path singleQuoteChar = tempDir.resolve("single-char-quote.env");
        Files.writeString(singleQuoteChar, "KEY=\"\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> loader.parseFile(singleQuoteChar))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unterminated");

        Path badKey = tempDir.resolve("bad-key.env");
        Files.writeString(badKey, "BAD KEY=val\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> loader.parseFile(badKey))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Invalid key");

        for (String invalidName : List.of("BAD/KEY", "BAD:KEY", "BAD@KEY", "BAD[KEY", "BAD`KEY", "BAD{KEY")) {
            Path p = tempDir.resolve("bad-" + invalidName.hashCode() + ".env");
            Files.writeString(p, invalidName + "=1\n", StandardCharsets.UTF_8);
            assertThatThrownBy(() -> loader.parseFile(p)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4275")
    @Test
    @DisplayName("BridgeTargetsConverter validates trailing tokens, missing fields, blank display names, and OS-specific python/windows blocks")
    void bridgeTargetsConverterBoundaries() {
        BridgeTargetsConverter converter = new BridgeTargetsConverter();

        assertThatThrownBy(() -> converter.convert("[] {}"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("trailing");
        assertThatThrownBy(() -> converter.convert("[{\"readProfile\":\"r\",\"writeProfile\":\"w\"}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("id");
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"t1\",\"writeProfile\":\"w\"}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("readProfile");
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"t1\",\"readProfile\":\"r\"}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("writeProfile");

        ConfiguredTargetList winTargets = converter.convert("""
            [
              {
                "id": "win-1",
                "displayName": "   ",
                "readProfile": "r",
                "writeProfile": "w",
                "os": "windows",
                "pythonExecutable": "C:\\\\Python312\\\\python.exe",
                "windows": {"workdir": "   ", "pythonExecutable": null}
              },
              {
                "id": "win-2",
                "readProfile": "r",
                "writeProfile": "w",
                "os": "windows",
                "windows": {"workdir": "C:\\\\work", "python": "   "}
              },
              {
                "id": "win-3",
                "readProfile": "r",
                "writeProfile": "w",
                "os": "windows"
              },
              {
                "id": "lin-1",
                "readProfile": "r",
                "writeProfile": "w",
                "os": "linux",
                "posixPython": "   "
              }
            ]
            """);
        assertThat(Objects.requireNonNull(winTargets).targets()).hasSize(4);
        assertThat(winTargets.targets().getFirst().displayName().value()).isEqualTo("win-1");
        assertThat(winTargets.targets().getFirst().windows().python().isGiven()).isTrue();
        assertThat(winTargets.targets().getFirst().windows().workdir().isGiven()).isFalse();
        assertThat(winTargets.targets().get(1).windows().workdir().isGiven()).isTrue();
        assertThat(winTargets.targets().get(1).windows().python().isGiven()).isFalse();
        assertThat(winTargets.targets().get(2).windows().python().isGiven()).isFalse();
        assertThat(winTargets.targets().get(3).posixPython().isGiven()).isFalse();

        assertThatThrownBy(() -> converter.convert("[{\"id\":\"lin-bad\",\"readProfile\":\"r\",\"writeProfile\":\"w\",\"os\":\"linux\",\"windows\":{\"workdir\":\"C:\\\\w\"}}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Windows targets");
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"lin-bad2\",\"readProfile\":\"r\",\"writeProfile\":\"w\",\"os\":\"linux\",\"windows\":{\"python\":\"py\"}}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Windows targets");
        ConfiguredTargetList confinedLin = converter.convert(
            "[{\"id\":\"lin-conf\",\"readProfile\":\"r\",\"writeProfile\":\"w\",\"os\":\"linux\",\"allowedRoot\":\"/srv/app\"}]");
        assertThat(Objects.requireNonNull(confinedLin).targets().getFirst().allowedRoot().isGiven()).isTrue();
        assertThat(confinedLin.targets().getFirst().allowedRoot().orElse(null).value()).isEqualTo("/srv/app");
        assertThatThrownBy(() -> converter.convert(
            "[{\"id\":\"win-bad-root\",\"readProfile\":\"r\",\"writeProfile\":\"w\",\"os\":\"windows\",\"allowedRoot\":\"/srv/app\"}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Linux targets");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4276")
    @Test
    @DisplayName("BridgeProperties, LegacyKeyGuard, StorageLocationValidator, and EnvironmentEditorConfiguration cover edge cases")
    void propertiesGuardValidatorAndEditorConfigBoundaries(@TempDir Path tempDir) {
        SecretValue tok = SecretValue.of("same-secret-token-123456");
        SecretValue otherTok = SecretValue.of("other-secret-token-12345");
        assertThat(new BridgeProperties(
            new BridgeProperties.Mcp(39124, tok),
            new BridgeProperties.Admin(39125, null, "", new BridgeProperties.Admin.Auth("token")),
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null).mcp().token()).isNotNull();
        assertThat(new BridgeProperties(
            new BridgeProperties.Mcp(39124, tok),
            new BridgeProperties.Admin(39125, otherTok, "", new BridgeProperties.Admin.Auth("token")),
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null).admin().token()).isNotNull();
        assertThatThrownBy(() -> new BridgeProperties(
            new BridgeProperties.Mcp(39124, tok),
            new BridgeProperties.Admin(39125, tok, "", new BridgeProperties.Admin.Auth("token")),
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("distinct");

        assertThat(new BridgeProperties.Admin.Auth("   ").mode()).isEqualTo("token");
        assertThat(new BridgeProperties.Host(new BridgeProperties.Host.Key("   ")).resolvedMode()).isEqualTo(HostKeyMode.STRICT);
        assertThat(new BridgeProperties.Host(new BridgeProperties.Host.Key("STRICT")).resolvedMode()).isEqualTo(HostKeyMode.STRICT);
        assertThat(new BridgeProperties.Host(new BridgeProperties.Host.Key("tofu")).resolvedMode()).isEqualTo(HostKeyMode.TOFU);
        assertThatThrownBy(() -> new BridgeProperties.Host.Key("insecure"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(new BridgeProperties.Vault("", null, null).mount()).isEqualTo("secret");
        assertThat(new BridgeProperties.Vault("", "///", null).mount()).isEqualTo("secret");

        assertThatThrownBy(() -> new BridgeProperties.Vault("vault.example.com", "secret", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Vault("https:///path", "secret", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Vault("https://user@vault.example", "secret", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Vault("https://vault.example?q=1", "secret", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Vault("https://vault.example#frag", "secret", null))
            .isInstanceOf(IllegalArgumentException.class);

        // LegacyKeyGuard
        LegacyKeyGuard guard = new LegacyKeyGuard();
        StandardEnvironment envWithBlankUrl = new StandardEnvironment();
        envWithBlankUrl.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
            "spring.datasource.url", "   ",
            "bridge.data.dir", "   ",
            "BRIDGE_DATA_DIR", tempDir.toString()
        )));
        guard.applyDefaultDataSource(envWithBlankUrl);
        PropertySource<?> defaultSource = envWithBlankUrl.getPropertySources().get(LegacyKeyGuard.DEFAULT_DATASOURCE_SOURCE);
        assertThat(defaultSource).isNotNull();
        assertThat((String) Objects.requireNonNull(defaultSource).getProperty("spring.datasource.url"))
            .startsWith("jdbc:h2:file:");

        StandardEnvironment envNoDataDir = new StandardEnvironment();
        envNoDataDir.getPropertySources().addFirst(new MapPropertySource("test", Map.of("BRIDGE_DATA_DIR", "   ")));
        guard.applyDefaultDataSource(envNoDataDir);
        assertThat(envNoDataDir.getProperty("spring.datasource.url")).isNull();

        // StorageLocationValidator null storeName/storeType and prefix detection
        StorageLocationValidator validator = new StorageLocationValidator();
        assertThat(validator.validateStore(tempDir, fakeStore(null, null)).storeName()).isEqualTo("(unnamed)");
        assertThat(validator.validateStore(tempDir, fakeStore("s", "nfs4-custom")).networkFilesystem()).isTrue();
        assertThat(validator.validateStore(tempDir, fakeStore("s", "smb-custom")).networkFilesystem()).isTrue();
        assertThat(validator.validateStore(tempDir, fakeStore("s", "cifs-custom")).networkFilesystem()).isTrue();

        // EnvironmentEditorConfiguration with null backupDir and null dataDir
        EnvironmentEditorConfiguration cfg = new EnvironmentEditorConfiguration();
        BridgeProperties propsNoData = new BridgeProperties(null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null);
        EnvironmentEditorProperties envProps = new EnvironmentEditorProperties(null, tempDir.resolve("opermand.env"), null);
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        StartupFailureGuard failureGuard = new StartupFailureGuard(tempDir);
        RestartRequester requester = reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of());
        ObjectProvider<PortalMessages> emptyProvider = new ObjectProvider<>() {
            @Override
            public @NonNull PortalMessages getObject(@Nullable Object @NonNull ... args) {
                throw new AssertionError("unused in test");
            }

            @Override
            public PortalMessages getIfAvailable() {
                return null;
            }

            @Override
            public PortalMessages getIfUnique() {
                return null;
            }

            @Override
            public @NonNull PortalMessages getObject() {
                throw new AssertionError("unused in test");
            }
        };
        ObjectProvider<tools.jackson.databind.json.JsonMapper> jsonMapperProvider = new ObjectProvider<>() {
            @Override
            public tools.jackson.databind.json.JsonMapper getIfAvailable() {
                return tools.jackson.databind.json.JsonMapper.builder().build();
            }

            @Override
            public tools.jackson.databind.json.JsonMapper getIfUnique() {
                return getIfAvailable();
            }

            @Override
            public tools.jackson.databind.json.@NonNull JsonMapper getObject() {
                return tools.jackson.databind.json.JsonMapper.builder().build();
            }
        };
        StandardEnvironment mockEnv = new StandardEnvironment();
        ObjectProvider<OAuthServerSettings.RuntimePolicyHolder> emptyPolicyHolder = new ObjectProvider<>() {
            @Override
            public OAuthServerSettings.RuntimePolicyHolder getIfAvailable() {
                return null;
            }

            @Override
            public OAuthServerSettings.RuntimePolicyHolder getIfUnique() {
                return null;
            }

            @Override
            public OAuthServerSettings.@NonNull RuntimePolicyHolder getObject() {
                throw new AssertionError("unused in test");
            }
        };
        EnvironmentEditorConfiguration.EditorSupport support = cfg.environmentEditorSupport(
            storages, failureGuard, requester, Clock.systemUTC(), emptyProvider, jsonMapperProvider
        );
        EnvironmentFileEditor built = cfg.environmentFileEditor(envProps, propsNoData, SettingsKeys.loadDefault(), support, emptyPolicyHolder, mockEnv);
        assertThat(built).isNotNull();
        EnvironmentFileEditor builtExplicitBackup = cfg.environmentFileEditor(
            new EnvironmentEditorProperties(true, tempDir.resolve("opermand.env"), tempDir.resolve("explicit-backups")),
            propsNoData, SettingsKeys.loadDefault(), support, emptyPolicyHolder, mockEnv);
        assertThat(builtExplicitBackup).isNotNull();
        // Managed override mode resolves <dataDir>/opermand-overrides.env when explicit file is null
        StandardEnvironment dataDirEnv = new StandardEnvironment();
        dataDirEnv.getPropertySources().addFirst(new MapPropertySource("dataDirOnly", Map.of("BRIDGE_DATA_DIR", tempDir.toString())));
        EnvironmentFileEditor builtManaged = cfg.environmentFileEditor(
            new EnvironmentEditorProperties(null, null, null),
            propsNoData, SettingsKeys.loadDefault(), support, emptyPolicyHolder, dataDirEnv);
        assertThat(builtManaged).isNotNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4277")
    @Test
    @DisplayName("EnvironmentFileEditor validates values, quotes, formatting, save/restart payloads, and backup/IO failures")
    void environmentFileEditorBoundaries(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve("opermand.env");
        Path backupDir = tempDir.resolve("backups");
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        Clock fixedClock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        EnvironmentFileEditor editor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(envFile, backupDir, SettingsKeys.loadDefault(), storages),
            new EnvironmentFileEditor.LifecycleHooks(
                new StartupFailureGuard(tempDir),
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                fixedClock,
                new PortalMessages(PortalMessages.defaultMessageSource())
            )
        );

        // parseEnv & formatEnv edge cases
        Map<String, String> parsed = EnvironmentFileEditor.parseEnv("A='single'\nB=\"double\"\nC=x\nD=\"mismatch'\nE='mismatch\"\n");
        assertThat(parsed).containsEntry("A", "single").containsEntry("B", "double").containsEntry("C", "x")
            .containsEntry("D", "\"mismatch'").containsEntry("E", "'mismatch\"");

        Map<String, String> toFormat = new LinkedHashMap<>();
        toFormat.put("K1", "");
        toFormat.put("K2", "a#b");
        toFormat.put("K3", "a\"b");
        toFormat.put("K4", "a'b");
        toFormat.put("K5", "a\\b");
        toFormat.put("K6", "a b");
        toFormat.put("K7", "plain");
        String formatted = EnvironmentFileEditor.formatEnv(toFormat);
        assertThat(formatted).contains("K1=\n", "K2=\"a#b\"\n", "K4=\"a'b\"\n", "K7=plain\n");

        // Save valid changes twice at the exact same clock instant to exercise backup filename collision suffix (-1.env)
        String rev1 = editor.get().revision();
        String save1 = "{\"expectedRevision\":\"" + rev1 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_UI_ENABLED\":\"true\",\"BRIDGE_HOST_KEY_MODE\":\"strict\",\"BRIDGE_REQUEST_CAPACITY\":\"50\",\"BRIDGE_SOURCE_URL\":\"https://example.test/src.tgz\"}}";
        String rev2 = editor.save(save1).revision();
        String save2 = "{\"expectedRevision\":\"" + rev2 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_UI_ENABLED\":\"false\",\"BRIDGE_HOST_KEY_MODE\":\"tofu\",\"BRIDGE_STEP_UP_WINDOW_SECONDS\":\"300\",\"BRIDGE_REQUEST_CAPACITY\":\"\",\"BRIDGE_SOURCE_URL\":\"\",\"BRIDGE_DISPLAY_NAME\":\"ops\\tportal\"}}";
        String rev3 = editor.save(save2).revision();
        assertThat(rev3).isNotEqualTo(rev2);
        String save3 = "{\"expectedRevision\":\"" + rev3 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_HOST_KEY_MODE\":\"strict\",\"BRIDGE_DISPLAY_NAME\":\"\"}}";
        String rev4 = editor.save(save3).revision();
        assertThat(editor.get().entries()).anySatisfy(e -> {
            assertThat(e.key()).isEqualTo("BRIDGE_DISPLAY_NAME");
            assertThat(e.configured()).isFalse();
        });
        // Validation error paths on save
        assertThatThrownBy(() -> editor.save(null)).isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.save("   ")).isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true}"))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + rev4 + "\",\"changes\":{}}"))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.save("{\"acknowledged\":true,\"changes\":{}}"))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_UI_ENABLED\":\"maybe\"}}"))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_HOST_KEY_MODE\":\"bogus\"}}"))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_REQUEST_CAPACITY\":\"0\"}}"))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_SOURCE_URL\":\"http://insecure\"}}"))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_SOURCE_URL\":\"https://\"}}"))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> new BridgeProperties.Source("https://user:pass@example.test/src.tgz"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"bad\\rval\"}}"))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"bad\\nval\"}}"))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"bad\\u0000val\"}}"))
            .isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"bad\\u0007val\"}}"))
            .isInstanceOf(AdminApiException.class);

        // Restart request parsing error paths
        assertThatThrownBy(() -> editor.restart(null)).isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.restart("   ")).isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.restart("{\"expectedRevision\":\"" + rev4 + "\"}")).isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.restart("{\"acknowledged\":true}")).isInstanceOf(AdminApiException.class);

        // Directory as envFile fails readCurrentBytes
        Path dirEnv = tempDir.resolve("dir-as-env");
        Files.createDirectories(dirEnv);
        EnvironmentFileEditor dirEditor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(dirEnv, backupDir, SettingsKeys.loadDefault(), storages),
            new EnvironmentFileEditor.LifecycleHooks(
                new StartupFailureGuard(tempDir),
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                fixedClock,
                new PortalMessages(PortalMessages.defaultMessageSource())
            )
        );
        assertThatThrownBy(dirEditor::get).isInstanceOf(UncheckedIOException.class);

        // Blocked backupDir (regular file) fails writeOwnerOnlyBackup
        Path blockedBackup = tempDir.resolve("blocked-backup-file");
        Files.writeString(blockedBackup, "not-a-dir", StandardCharsets.UTF_8);
        EnvironmentFileEditor blockedBackupEditor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(tempDir.resolve("fresh.env"), blockedBackup, SettingsKeys.loadDefault(), storages),
            new EnvironmentFileEditor.LifecycleHooks(
                new StartupFailureGuard(tempDir),
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                fixedClock,
                new PortalMessages(PortalMessages.defaultMessageSource())
            )
        );
        String freshRev = blockedBackupEditor.get().revision();
        assertThatThrownBy(() -> blockedBackupEditor.save(
            "{\"expectedRevision\":\"" + freshRev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_UI_ENABLED\":\"true\"}}"))
            .isInstanceOf(UncheckedIOException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4278")
    @Test
    @DisplayName("SystemdEnvCodec handles non-strict invalid keys, null/control/delimiter value formatting, 2-arg unquote, and empty key rejection")
    void systemdEnvCodecBoundaries() {
        SystemdEnvCodec codec = new SystemdEnvCodec();

        Map<String, String> lenient = codec.parse("BAD KEY=skip\n   =empty\nGOOD_KEY=ok\n", false);
        assertThat(lenient).containsExactlyEntriesOf(Map.of("GOOD_KEY", "ok"));

        assertThat(codec.formatValue(null)).isEmpty();
        assertThat(codec.formatValue("a;b")).isEqualTo("\"a;b\"");
        assertThat(codec.formatValue("a$b")).isEqualTo("\"a$b\"");
        assertThat(codec.formatValue("a\tb\rc\nd")).isEqualTo("\"a\\tb\\rc\\nd\"");

        assertThat(codec.unquote("\"a\\rb\\nc\"", 1)).isEqualTo("a\rb\nc");
        assertThat(codec.unquote("\"foo\"bar\"", 1, false)).isEqualTo("foo\"bar");
        assertThatThrownBy(() -> codec.unquote("\"foo\"bar\"", 8, true))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("line 8");
        assertThatThrownBy(() -> codec.unquote("'a'b'", 9, true))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("line 9");
        assertThat(codec.unquote("\"trailing-slash\\", 1, false)).isEqualTo("\"trailing-slash\\");
        assertThat(codec.unquote("'", 1, false)).isEqualTo("'");
        assertThat(codec.unquote("'unterminated", 1, false)).isEqualTo("'unterminated");
        assertThatThrownBy(() -> codec.unquote("\"trailing-slash\\", 5, true))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("line 5");
        assertThatThrownBy(() -> codec.unquote("'", 6, true))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("line 6");
        assertThatThrownBy(() -> codec.unquote("\"unterminated", 7))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("line 7");

        assertThat(codec.isSafeEnvKey("")).isFalse();
        assertThat(codec.isSafeEnvKey("VALID_KEY.1-a")).isTrue();
    }

    private static ByteArrayInputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private static FileStore fakeStore(String name, String type) {
        return new FileStore() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String type() {
                return type;
            }

            @Override
            public boolean isReadOnly() {
                return false;
            }

            @Override
            public long getTotalSpace() {
                return 0;
            }

            @Override
            public long getUsableSpace() {
                return 0;
            }

            @Override
            public long getUnallocatedSpace() {
                return 0;
            }

            @Override
            public boolean supportsFileAttributeView(Class<? extends FileAttributeView> type) {
                return false;
            }

            @Override
            public boolean supportsFileAttributeView(String viewName) {
                return "posix".equals(viewName);
            }

            @Override
            public <V extends FileStoreAttributeView> V getFileStoreAttributeView(Class<V> type) {
                return null;
            }

            @Override
            public Object getAttribute(String attribute) {
                return null;
            }
        };
    }
}
