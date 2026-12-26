package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.app.i18n.PortalMessages;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRuntimePolicy;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartOutcome;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRefusalReason;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OAuthEnvironmentEditorTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4356")
    @Test
    void sevenOAuthKeysAreEditableAndLiveSyncRuntimePolicyWhileSixBoundaryKeysAreReadOnly(@TempDir Path tmp) throws java.io.IOException {
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        Path envFile = tmp.resolve("opermand.env");
        Path backupDir = tmp.resolve("backups");
        writeAll(storages, envFile, "BRIDGE_DISPLAY_NAME=Test\n");

        Clock clock = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC);
        StartupFailureGuard guard = new StartupFailureGuard(tmp.resolve("pending.json"));
        EnvironmentFileEditor editor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(envFile, backupDir, SettingsKeys.loadDefault(), storages),
            new EnvironmentFileEditor.LifecycleHooks(
                guard,
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                clock,
                new PortalMessages(PortalMessages.defaultMessageSource())
            )
        );

        OAuthServerSettings.RuntimePolicyHolder holder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());
        editor.setOAuthPolicyHolder(holder);

        // 6 security-boundary OAuth keys MUST remain read-only
        String rev = editor.get().revision();
        for (String boundaryKey : List.of(
            "BRIDGE_OAUTH_ENABLED",
            "BRIDGE_ADMIN_OAUTH_ENABLED",
            "BRIDGE_OAUTH_PUBLIC_URL",
            "BRIDGE_OAUTH_AUTHORIZATION_URL",
            "BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL",
            "BRIDGE_OAUTH_KEY_DIRECTORY"
        )) {
            String payload = "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"" + boundaryKey + "\":\"true\"}}";
            assertThatThrownBy(() -> editor.save(payload))
                .isInstanceOf(AdminApiException.class)
                .hasMessageContaining("ENV_KEY_READ_ONLY");
        }

        // Cross-field violation (access > refresh) rejected
        String badCross = "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{"
            + "\"BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS\":\"1200\","
            + "\"BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS\":\"600\"}}";
        assertThatThrownBy(() -> editor.save(badCross))
            .isInstanceOf(AdminApiException.class)
            .hasMessageContaining("INVALID_OPERATION_INPUT");

        // Valid update of all 7 editable OAuth keys saves to .env AND live-updates RuntimePolicyHolder
        String goodSave = "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{"
            + "\"BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS\":\"600\","
            + "\"BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS\":\"86400\","
            + "\"BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS\":\"90\","
            + "\"BRIDGE_OAUTH_HANDOFF_TTL_SECONDS\":\"240\","
            + "\"BRIDGE_OAUTH_DCR_ENABLED\":\"true\","
            + "\"BRIDGE_OAUTH_DCR_MAX_CLIENTS\":\"50\","
            + "\"BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS\":\"86400\"}}";
        var saved = editor.save(goodSave);
        assertThat(saved.saved()).isTrue();
        assertThat(holder.current().accessTokenTtl()).isEqualTo(Duration.ofSeconds(600));
        assertThat(holder.current().refreshTokenTtl()).isEqualTo(Duration.ofSeconds(86_400));
        assertThat(holder.current().authCodeTtl()).isEqualTo(Duration.ofSeconds(90));
        assertThat(holder.current().handoffTtl()).isEqualTo(Duration.ofSeconds(240));
        assertThat(holder.current().dcrEnabled()).isTrue();
        assertThat(holder.current().dcrMaxClients()).isEqualTo(50);
        assertThat(holder.current().pruneRetention()).isEqualTo(Duration.ofSeconds(86_400));

        // DCR redirect host allowlist: invalid host refused, valid list saved and applied live
        String hostRev = editor.get().revision();
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + hostRev + "\",\"acknowledged\":true,\"changes\":{"
                + "\"BRIDGE_OAUTH_DCR_REDIRECT_HOSTS\":\"ok.example, bad host!\"}}"))
            .isInstanceOf(AdminApiException.class)
            .hasMessageContaining("INVALID_OPERATION_INPUT");
        assertThat(editor.save("{\"expectedRevision\":\"" + hostRev + "\",\"acknowledged\":true,\"changes\":{"
                + "\"BRIDGE_OAUTH_DCR_REDIRECT_HOSTS\":\"App.Example.com,client.example.org\"}}").saved()).isTrue();
        assertThat(holder.current().dcrRedirectHosts()).containsExactly("app.example.com", "client.example.org");
        assertThat(holder.current().accessTokenTtl()).as("other keys keep their saved values").isEqualTo(Duration.ofSeconds(600));

        // Direct persistPolicy() writes all 7 keys to .env
        OAuthRuntimePolicy next = new OAuthRuntimePolicy(
            Duration.ofSeconds(300),
            Duration.ofSeconds(7200),
            Duration.ofSeconds(60),
            Duration.ofSeconds(180),
            false,
            25,
            Duration.ofSeconds(43_200),
            List.of("app.example.com", "client.example.org")
        );
        assertThat(editor.persistPolicy(next)).isTrue();
        String fileText = Files.readString(envFile, StandardCharsets.UTF_8);
        assertThat(fileText).contains("BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS=300");
        assertThat(fileText).contains("BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS=7200");
        assertThat(fileText).contains("BRIDGE_OAUTH_DCR_ENABLED=false");
        assertThat(fileText).contains("BRIDGE_OAUTH_DCR_MAX_CLIENTS=25");
        assertThat(fileText).contains("BRIDGE_OAUTH_DCR_REDIRECT_HOSTS=app.example.com,client.example.org");

        // The admin console's OAuth state is written by persistControl() only, never by the generic editor.
        editor.persistControl(new OAuthServerSettings.Snapshot(
            true, true, true, "https://mcp.example/mcp", "https://admin.example/oauth/authorize", "https://mcp.example/mcp"));
        String controlText = Files.readString(envFile, StandardCharsets.UTF_8);
        assertThat(controlText).contains(
            "BRIDGE_OAUTH_ENABLED=true",
            "BRIDGE_ADMIN_OAUTH_ENABLED=true",
            "BRIDGE_OAUTH_PAUSED=true",
            "BRIDGE_OAUTH_PUBLIC_URL=https://mcp.example/mcp",
            "BRIDGE_OAUTH_AUTHORIZATION_URL=https://admin.example/oauth/authorize",
            "BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL=https://mcp.example/mcp",
            "BRIDGE_OAUTH_DCR_MAX_CLIENTS=25");
        assertThat(controlText).doesNotContain("BRIDGE_OAUTH_FORCE_OFF", "BRIDGE_OAUTH_KEY_DIRECTORY");
        editor.persistControl(new OAuthServerSettings.Snapshot(false, false, false, "", "", ""));
        assertThat(Files.readString(envFile, StandardCharsets.UTF_8)).contains("BRIDGE_OAUTH_ENABLED=false", "BRIDGE_OAUTH_PAUSED=false");
        assertThatThrownBy(() -> editor.persistControl(new OAuthServerSettings.Snapshot(
            false, false, false, "https://x.example/${BRIDGE_ADMIN_TOKEN}", "", "")))
            .isInstanceOf(IllegalArgumentException.class);
        String controlRev = editor.get().revision();
        assertThatThrownBy(() -> editor.save("{\"expectedRevision\":\"" + controlRev + "\",\"acknowledged\":true,\"changes\":{"
                + "\"BRIDGE_OAUTH_PAUSED\":\"true\"}}"))
            .isInstanceOf(AdminApiException.class)
            .hasMessageContaining("ENV_KEY_READ_ONLY");
        assertThat(editor.save("{\"expectedRevision\":\"" + controlRev + "\",\"acknowledged\":true,\"changes\":{"
                + "\"BRIDGE_DISPLAY_NAME\":\"Renamed\"}}").saved()).isTrue();
        assertThat(Files.readString(envFile, StandardCharsets.UTF_8))
            .as("a generic save keeps the console-managed OAuth keys").contains("BRIDGE_OAUTH_ENABLED=false", "BRIDGE_DISPLAY_NAME=Renamed");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4357")
    @Test
    void bridgePropertiesAndEnvironmentEditorValidateRequiredUrlsNullDefaultsEmptyClearsAndInvalidBooleans(@TempDir Path tmp) throws Exception {
        // 1. BridgeProperties.OAuth and Admin.AdminOAuth null component defaults
        var nullOAuth = new BridgeProperties.OAuth(false, null, null, null, null, null, null, null, null, null);
        assertThat(nullOAuth.toRuntimePolicy()).isEqualTo(OAuthRuntimePolicy.defaults());
        assertThat(new BridgeProperties.OAuth.UrlHolder(null).url()).isEmpty();
        assertThat(new BridgeProperties.OAuth.TokenTtl(null).token().ttl().seconds())
            .isEqualTo(OAuthRuntimePolicy.DEFAULT_ACCESS_TOKEN_TTL_SECONDS);
        assertThat(new BridgeProperties.OAuth.TokenTtl.AccessToken(null).ttl().seconds())
            .isEqualTo(OAuthRuntimePolicy.DEFAULT_ACCESS_TOKEN_TTL_SECONDS);
        assertThat(new BridgeProperties.OAuth.RefreshTtl(null).token().ttl().seconds())
            .isEqualTo(OAuthRuntimePolicy.DEFAULT_REFRESH_TOKEN_TTL_SECONDS);
        assertThat(new BridgeProperties.OAuth.RefreshTtl.RefreshToken(null).ttl().seconds())
            .isEqualTo(OAuthRuntimePolicy.DEFAULT_REFRESH_TOKEN_TTL_SECONDS);
        assertThat(new BridgeProperties.OAuth.AuthCode(null).code().ttl().seconds())
            .isEqualTo(OAuthRuntimePolicy.DEFAULT_AUTH_CODE_TTL_SECONDS);
        assertThat(new BridgeProperties.OAuth.AuthCode.CodeTtl(null).ttl().seconds())
            .isEqualTo(OAuthRuntimePolicy.DEFAULT_AUTH_CODE_TTL_SECONDS);
        assertThat(new BridgeProperties.OAuth.Handoff(null).ttl().seconds())
            .isEqualTo(OAuthRuntimePolicy.DEFAULT_HANDOFF_TTL_SECONDS);
        assertThat(new BridgeProperties.OAuth.Dcr(false, null).max().clients())
            .isEqualTo(OAuthRuntimePolicy.DEFAULT_DCR_MAX_CLIENTS);
        assertThat(new BridgeProperties.OAuth.Prune(null).retention().seconds())
            .isEqualTo(OAuthRuntimePolicy.DEFAULT_PRUNE_RETENTION_SECONDS);

        var nullAdminOAuth = new BridgeProperties.Admin.AdminOAuth(false, null);
        assertThat(nullAdminOAuth.mcp().resource().url()).isEmpty();
        assertThat(new BridgeProperties.Admin.AdminOAuth.McpResource(null).resource().url()).isEmpty();
        assertThat(new BridgeProperties.Admin.AdminOAuth.McpResource.ResourceUrl(null).url()).isEmpty();
        var adminWithNullOAuth = new BridgeProperties.Admin(39125, null, "", null, null, null);
        assertThat(adminWithNullOAuth.oauth().enabled()).isFalse();

        // 2. Required URL cross-checks when BRIDGE_OAUTH_ENABLED=true or BRIDGE_ADMIN_OAUTH_ENABLED=true
        var enabledMissingPublic = new BridgeProperties.OAuth(
            true, new BridgeProperties.OAuth.UrlHolder(""), new BridgeProperties.OAuth.UrlHolder("https://admin.example/oauth/authorize"),
            null, null, null, null, null, null, null
        );
        assertThatThrownBy(() -> new BridgeProperties(
            null, null, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, enabledMissingPublic
        )).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("BRIDGE_OAUTH_PUBLIC_URL");

        var enabledMissingAuth = new BridgeProperties.OAuth(
            true, new BridgeProperties.OAuth.UrlHolder("https://mcp.example/mcp"), new BridgeProperties.OAuth.UrlHolder(""),
            null, null, null, null, null, null, null
        );
        assertThatThrownBy(() -> new BridgeProperties(
            null, null, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, enabledMissingAuth
        )).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("BRIDGE_OAUTH_AUTHORIZATION_URL");

        var enabledValidOAuth = new BridgeProperties.OAuth(
            true, new BridgeProperties.OAuth.UrlHolder("https://mcp.example/mcp"), new BridgeProperties.OAuth.UrlHolder("https://admin.example/oauth/authorize"),
            null, null, null, null, null, null, null
        );
        var adminMissingResource = new BridgeProperties.Admin(
            39125, null, "", null, null, new BridgeProperties.Admin.AdminOAuth(true, null)
        );
        assertThatThrownBy(() -> new BridgeProperties(
            null, adminMissingResource, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, enabledValidOAuth
        )).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL");

        var validProps = buildValidOAuthProperties(enabledValidOAuth);
        assertThat(validProps.oauth().enabled()).isTrue();
        assertThat(validProps.admin().oauth().enabled()).isTrue();

        // 3. EnvironmentFileEditor: invalid boolean DCR, non-OAuth key touch skip, and empty value clears
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        Path envFile = tmp.resolve("opermand2.env");
        Path backupDir = tmp.resolve("backups2");
        writeAll(storages, envFile, "BRIDGE_DISPLAY_NAME=Initial\n");
        Clock clock = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC);
        EnvironmentFileEditor editor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(envFile, backupDir, SettingsKeys.loadDefault(), storages),
            new EnvironmentFileEditor.LifecycleHooks(
                new StartupFailureGuard(tmp.resolve("pending2.json")),
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                clock,
                new PortalMessages(PortalMessages.defaultMessageSource())
            )
        );
        OAuthServerSettings.RuntimePolicyHolder holder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());
        editor.setOAuthPolicyHolder(holder);

        String rev1 = editor.get().revision();
        String badDcr = "{\"expectedRevision\":\"" + rev1 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_OAUTH_DCR_ENABLED\":\"maybe\"}}";
        assertThatThrownBy(() -> editor.save(badDcr))
            .isInstanceOf(AdminApiException.class)
            .hasMessageContaining("INVALID_OPERATION_INPUT");

        // Saving a non-OAuth key succeeds without altering OAuth RuntimePolicyHolder
        var nonOAuthSave = editor.save("{\"expectedRevision\":\"" + rev1 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Renamed\"}}");
        assertThat(nonOAuthSave.saved()).isTrue();

        // Clearing all 7 OAuth keys with empty strings removes optional numeric overrides instead of writing KEY=
        String rev2 = editor.get().revision();
        String clearSave = "{\"expectedRevision\":\"" + rev2 + "\",\"acknowledged\":true,\"changes\":{"
            + "\"BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS\":\"\","
            + "\"BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS\":\"\","
            + "\"BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS\":\"\","
            + "\"BRIDGE_OAUTH_HANDOFF_TTL_SECONDS\":\"\","
            + "\"BRIDGE_OAUTH_DCR_ENABLED\":\"false\","
            + "\"BRIDGE_OAUTH_DCR_MAX_CLIENTS\":\"\","
            + "\"BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS\":\"\"}}";
        assertThat(editor.save(clearSave).saved()).isTrue();
        String clearedText = Files.readString(envFile, StandardCharsets.UTF_8);
        assertThat(clearedText).doesNotContain(
            "BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS=",
            "BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS=",
            "BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS=",
            "BRIDGE_OAUTH_HANDOFF_TTL_SECONDS=",
            "BRIDGE_OAUTH_DCR_MAX_CLIENTS=",
            "BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS="
        );

        // Clearing ACCESS while setting REFRESH < default ACCESS (900) must fail validation with 400 BEFORE touching disk or guard
        StartupFailureGuard isolatedGuard = new StartupFailureGuard(tmp.resolve("pending-cross-empty.json"));
        Path envCross = tmp.resolve("opermand-cross.env");
        writeAll(storages, envCross, "BRIDGE_DISPLAY_NAME=BeforeCross\n");
        EnvironmentFileEditor crossEditor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(envCross, tmp.resolve("backups-cross"), SettingsKeys.loadDefault(), storages),
            new EnvironmentFileEditor.LifecycleHooks(
                isolatedGuard,
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                clock,
                new PortalMessages(PortalMessages.defaultMessageSource())
            )
        );
        OAuthServerSettings.RuntimePolicyHolder crossHolder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());
        crossEditor.setOAuthPolicyHolder(crossHolder);
        String crossRev = crossEditor.get().revision();
        assertThatThrownBy(() -> crossEditor.save("{\"expectedRevision\":\"" + crossRev + "\",\"acknowledged\":true,\"changes\":{"
                + "\"BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS\":\"\","
                + "\"BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS\":\"600\"}}"))
            .isInstanceOf(AdminApiException.class)
            .hasMessageContaining("INVALID_OPERATION_INPUT");
        assertThat(Files.readString(envCross, StandardCharsets.UTF_8)).isEqualTo("BRIDGE_DISPLAY_NAME=BeforeCross\n");
        assertThat(isolatedGuard.hasPending()).isFalse();
        assertThat(crossHolder.current()).isEqualTo(OAuthRuntimePolicy.defaults());

        // Same cross-field invariant check for session idle (default 1800) vs max (1200) when idle is cleared with ""
        assertThatThrownBy(() -> crossEditor.save("{\"expectedRevision\":\"" + crossRev + "\",\"acknowledged\":true,\"changes\":{"
                + "\"BRIDGE_ADMIN_SESSION_IDLE_SECONDS\":\"\","
                + "\"BRIDGE_ADMIN_SESSION_MAX_SECONDS\":\"1200\"}}"))
            .isInstanceOf(AdminApiException.class)
            .hasMessageContaining("INVALID_OPERATION_INPUT");
        assertThat(Files.readString(envCross, StandardCharsets.UTF_8)).isEqualTo("BRIDGE_DISPLAY_NAME=BeforeCross\n");
        assertThat(isolatedGuard.hasPending()).isFalse();

        // 4. Fresh StartupFailureGuard pending write on persistPolicy + atomic rollback when FileReplacer throws
        Path env3 = tmp.resolve("opermand3.env");
        writeAll(storages, env3, "BRIDGE_DISPLAY_NAME=BeforePolicy\n");
        StartupFailureGuard freshGuard = new StartupFailureGuard(tmp.resolve("pending-fresh.json"));
        EnvironmentFileEditor freshEditor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(env3, tmp.resolve("backups3"), SettingsKeys.loadDefault(), storages),
            new EnvironmentFileEditor.LifecycleHooks(
                freshGuard,
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                clock,
                new PortalMessages(PortalMessages.defaultMessageSource())
            )
        );
        assertThat(freshGuard.hasPending()).isFalse();
        assertThat(freshEditor.persistPolicy(OAuthRuntimePolicy.defaults())).isTrue();
        assertThat(freshGuard.hasPending()).isTrue();

        StartupFailureGuard rollbackGuard = new StartupFailureGuard(tmp.resolve("pending-rollback.json"));
        EnvironmentFileEditor failingEditor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(env3, tmp.resolve("backups-fail"), SettingsKeys.loadDefault(), storages),
            new EnvironmentFileEditor.LifecycleHooks(
                rollbackGuard,
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                clock,
                new PortalMessages(PortalMessages.defaultMessageSource())
            ),
            (src, dst) -> { throw new java.io.IOException("simulated replace failure"); }
        );
        assertThatThrownBy(() -> failingEditor.persistPolicy(OAuthRuntimePolicy.defaults()))
            .isInstanceOf(RuntimeException.class);
        assertThat(rollbackGuard.hasPending()).isFalse();

        // 5. managedOverrideMode=true retains only editable keys on persistPolicy and falls back to base Environment on partial/corrupt keys
        Path env4 = tmp.resolve("opermand4.env");
        writeAll(storages, env4, "BRIDGE_ADMIN_TOKEN=secret\nBRIDGE_OAUTH_DCR_MAX_CLIENTS=corrupt_int\n");
        org.springframework.mock.env.MockEnvironment baseEnv = new org.springframework.mock.env.MockEnvironment()
            .withProperty("BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS", "600")
            .withProperty("BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS", "7200");
        EnvironmentFileEditor managedEditor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(env4, tmp.resolve("backups4"), SettingsKeys.loadDefault(), storages),
            new EnvironmentFileEditor.LifecycleHooks(
                new StartupFailureGuard(tmp.resolve("pending4.json")),
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                clock,
                new PortalMessages(PortalMessages.defaultMessageSource())
            ),
            EnvironmentFileEditor.RuntimeOptions.managed(baseEnv)
        );
        OAuthServerSettings.RuntimePolicyHolder managedHolder = new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults());
        managedEditor.setOAuthPolicyHolder(managedHolder);

        String rev4 = managedEditor.get().revision();
        assertThat(managedEditor.save("{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS\":\"900\"}}").saved()).isTrue();
        assertThat(managedHolder.current().accessTokenTtl()).isEqualTo(Duration.ofSeconds(900));
        assertThat(managedHolder.current().refreshTokenTtl()).isEqualTo(Duration.ofSeconds(7200));

        assertThat(managedEditor.persistPolicy(OAuthRuntimePolicy.defaults())).isTrue();
        assertThat(Files.readString(env4, StandardCharsets.UTF_8)).doesNotContain("BRIDGE_ADMIN_TOKEN");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4358")
    @Test
    void bridgePropertiesRejectsStartupOAuthUrlCrossInvariantViolations() {
        var adminForMcpB = new BridgeProperties.Admin(
            39125, null, "", null, null,
            new BridgeProperties.Admin.AdminOAuth(true, new BridgeProperties.Admin.AdminOAuth.McpResource(
                new BridgeProperties.Admin.AdminOAuth.McpResource.ResourceUrl("https://mcp-b.example/mcp")
            ))
        );
        var oauthForMcpA = new BridgeProperties.OAuth(
            true,
            new BridgeProperties.OAuth.UrlHolder("https://mcp-a.example/mcp"),
            new BridgeProperties.OAuth.UrlHolder("https://admin.example/oauth/authorize"),
            null, null, null, null, null, null, null
        );
        assertThatThrownBy(() -> new BridgeProperties(
            null, adminForMcpB, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, oauthForMcpA
        )).isInstanceOf(IllegalArgumentException.class);

        var adminForMcpA = new BridgeProperties.Admin(
            39125, null, "", null, null,
            new BridgeProperties.Admin.AdminOAuth(true, new BridgeProperties.Admin.AdminOAuth.McpResource(
                new BridgeProperties.Admin.AdminOAuth.McpResource.ResourceUrl("https://mcp-a.example/mcp")
            ))
        );
        var collidingAuthOrigin = new BridgeProperties.OAuth(
            true,
            new BridgeProperties.OAuth.UrlHolder("https://mcp-a.example/mcp"),
            new BridgeProperties.OAuth.UrlHolder("https://mcp-a.example/oauth/authorize"),
            null, null, null, null, null, null, null
        );
        assertThatThrownBy(() -> new BridgeProperties(
            null, adminForMcpA, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, collidingAuthOrigin
        )).isInstanceOf(IllegalArgumentException.class);

        var badAuthPath = new BridgeProperties.OAuth(
            true,
            new BridgeProperties.OAuth.UrlHolder("https://mcp-a.example/mcp"),
            new BridgeProperties.OAuth.UrlHolder("https://admin.example/not-authorize"),
            null, null, null, null, null, null, null
        );
        assertThatThrownBy(() -> new BridgeProperties(
            null, adminForMcpA, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, badAuthPath
        )).isInstanceOf(IllegalArgumentException.class);

        BridgeProperties forcedOff = buildForcedOffOAuthProperties(adminForMcpB);
        assertThat(forcedOff.oauth().force().off()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4359")
    @Test
    void editableEnvKeyCatalogAndCrossFieldOAuthValidationBeforeDiskWrite(@TempDir Path tmp) throws Exception {
        // EditableEnvKey catalog metadata contract
        assertThat(EditableEnvKey.fromKey(null)).isNull();
        assertThat(EditableEnvKey.fromKey("UNKNOWN_KEY")).isNull();
        for (EditableEnvKey entry : EditableEnvKey.values()) {
            assertThat(EditableEnvKey.fromKey(entry.key())).isEqualTo(entry);
            assertThat(EditableEnvKey.allKeys()).contains(entry.key());
            assertThat(EditableEnvKey.scalarKeys().contains(entry.key())).isEqualTo(entry.scalarValue());
        }

        // Cross-field OAuth policy failure via EnvironmentFileEditor (access > refresh) rejects 400 before writing disk
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        Path envBadPolicy = tmp.resolve("opermand-bad-policy.env");
        writeAll(storages, envBadPolicy, "BRIDGE_DISPLAY_NAME=BeforeBadPolicy\n");
        EnvironmentFileEditor badPolicyEditor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(envBadPolicy, tmp.resolve("backups-bad-policy"), SettingsKeys.loadDefault(), storages),
            new EnvironmentFileEditor.LifecycleHooks(
                new StartupFailureGuard(tmp.resolve("pending-bad-policy.json")),
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC),
                new PortalMessages(PortalMessages.defaultMessageSource())
            )
        );
        badPolicyEditor.setOAuthPolicyHolder(new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults()));
        String revBad = badPolicyEditor.get().revision();
        assertThatThrownBy(() -> badPolicyEditor.save(
            "{\"expectedRevision\":\"" + revBad + "\",\"acknowledged\":true,\"changes\":{"
                + "\"BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS\":\"7200\","
                + "\"BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS\":\"3600\"}}"
        )).isInstanceOf(AdminApiException.class)
          .hasMessageContaining("INVALID_OPERATION_INPUT");
        assertThat(Files.readString(envBadPolicy, StandardCharsets.UTF_8)).isEqualTo("BRIDGE_DISPLAY_NAME=BeforeBadPolicy\n");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4360")
    @Test
    void invalidPreExistingDcrRedirectHostsMapsToBadRequestAdminApiException(@TempDir Path tmp) throws Exception {
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        Path envFile = tmp.resolve("invalid-hosts.env");
        writeAll(storages, envFile, "BRIDGE_OAUTH_DCR_REDIRECT_HOSTS=ok.example, bad host!\n");
        EnvironmentFileEditor editor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(envFile, tmp.resolve("backups-invalid-hosts"), SettingsKeys.loadDefault(), storages),
            new EnvironmentFileEditor.LifecycleHooks(
                new StartupFailureGuard(tmp.resolve("pending-invalid-hosts")),
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC),
                new PortalMessages(PortalMessages.defaultMessageSource())
            )
        );
        editor.setOAuthPolicyHolder(new OAuthServerSettings.RuntimePolicyHolder(OAuthRuntimePolicy.defaults()));
        String rev = editor.get().revision();
        assertThatThrownBy(() -> editor.save(
            "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{"
                + "\"BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS\":\"600\"}}"
        )).isInstanceOfSatisfying(AdminApiException.class, ex -> {
            assertThat(ex.code()).isEqualTo("INVALID_OPERATION_INPUT");
            assertThat(ex.status().value()).isEqualTo(400);
        });
    }

    private static void writeAll(PrivateStorages storages, Path file, String text) throws java.io.IOException {
        try (FileChannel ch = storages.open(file, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            ByteBuffer buf = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
            while (buf.hasRemaining()) {
                if (ch.write(buf) <= 0) {
                    throw new java.io.IOException("File channel write made no progress");
                }
            }
        }
    }

    private static BridgeProperties buildValidOAuthProperties(BridgeProperties.OAuth enabledValidOAuth) {
        var adminValidResource = new BridgeProperties.Admin(
            39125, null, "", null, null,
            new BridgeProperties.Admin.AdminOAuth(true, new BridgeProperties.Admin.AdminOAuth.McpResource(
                new BridgeProperties.Admin.AdminOAuth.McpResource.ResourceUrl("https://mcp.example/mcp")
            ))
        );
        return new BridgeProperties(
            null, adminValidResource, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, enabledValidOAuth
        );
    }

    private static BridgeProperties buildForcedOffOAuthProperties(BridgeProperties.Admin adminForMcpB) {
        var forceOffWithInvalidUrls = new BridgeProperties.OAuth(
            true,
            new BridgeProperties.OAuth.UrlHolder("http://insecure.example/mcp"),
            new BridgeProperties.OAuth.UrlHolder("https://admin.example/not-authorize"),
            null, null, null, null, null, null, null, false, new BridgeProperties.OAuth.Force(true)
        );
        return new BridgeProperties(
            null, adminForMcpB, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, forceOffWithInvalidUrls
        );
    }
}
