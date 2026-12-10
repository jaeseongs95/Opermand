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

class OAuthEnvironmentEditorTest {

    @Test
    void sevenOAuthKeysAreEditableAndLiveSyncRuntimePolicyWhileSixBoundaryKeysAreReadOnly(@TempDir Path tmp) throws Exception {
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        Path envFile = tmp.resolve("opermand.env");
        Path backupDir = tmp.resolve("backups");
        try (FileChannel channel = storages.open(envFile, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            channel.write(ByteBuffer.wrap("BRIDGE_DISPLAY_NAME=Test\n".getBytes(StandardCharsets.UTF_8)));
        }

        Clock clock = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC);
        StartupFailureGuard guard = new StartupFailureGuard(tmp.resolve("pending.json"));
        EnvironmentFileEditor editor = new EnvironmentFileEditor(
            envFile,
            backupDir,
            SettingsKeys.loadDefault(),
            storages,
            guard,
            reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
            clock,
            new PortalMessages(PortalMessages.defaultMessageSource())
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

        // Direct persistPolicy() writes all 7 keys to .env
        OAuthRuntimePolicy next = new OAuthRuntimePolicy(
            Duration.ofSeconds(300),
            Duration.ofSeconds(7200),
            Duration.ofSeconds(60),
            Duration.ofSeconds(180),
            false,
            25,
            Duration.ofSeconds(43_200)
        );
        assertThat(editor.persistPolicy(next)).isTrue();
        String fileText = Files.readString(envFile, StandardCharsets.UTF_8);
        assertThat(fileText).contains("BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS=300");
        assertThat(fileText).contains("BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS=7200");
        assertThat(fileText).contains("BRIDGE_OAUTH_DCR_ENABLED=false");
        assertThat(fileText).contains("BRIDGE_OAUTH_DCR_MAX_CLIENTS=25");
    }
}
