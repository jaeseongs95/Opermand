package io.github.jaeseongs95.opermand.server.config;

import java.nio.file.Path;
import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.i18n.PortalMessages;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;
import io.github.jaeseongs95.opermand.web.admin.AdminRequestHelper;
import io.github.jaeseongs95.opermand.web.admin.EnvironmentAdminController;
import io.github.jaeseongs95.opermand.web.admin.EnvironmentEditorPort;

/**
 * Standalone configuration registering {@link EnvironmentFileEditor} either for an explicit
 * {@code opermand.env.file} or, by default, for the managed runtime override file
 * {@code <BRIDGE_DATA_DIR>/opermand-overrides.env}. Leaves {@code /api/environment*} disabled (404)
 * when {@code opermand.env.enabled=false} or when neither path nor data directory is configured.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(EnvironmentEditorProperties.class)
@Conditional(EnvironmentEditorCondition.class)
public class EnvironmentEditorConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public SettingsKeys settingsKeys() {
        return SettingsKeys.loadDefault();
    }

    public record EditorSupport(
        PrivateStorages privateStorages,
        StartupFailureGuard startupFailureGuard,
        RestartRequester restartRequester,
        Clock clock,
        ObjectProvider<PortalMessages> messagesProvider,
        ObjectProvider<JsonMapper> jsonMapperProvider
    ) {
    }

    @Bean
    public EditorSupport environmentEditorSupport(
        PrivateStorages privateStorages,
        StartupFailureGuard startupFailureGuard,
        RestartRequester restartRequester,
        Clock clock,
        ObjectProvider<PortalMessages> messagesProvider,
        ObjectProvider<JsonMapper> jsonMapperProvider
    ) {
        return new EditorSupport(
            privateStorages,
            startupFailureGuard,
            restartRequester,
            clock,
            messagesProvider,
            jsonMapperProvider
        );
    }

    @Bean
    public EnvironmentFileEditor environmentFileEditor(
        EnvironmentEditorProperties envProperties,
        BridgeProperties bridgeProperties,
        SettingsKeys settingsKeys,
        EditorSupport support,
        ObjectProvider<OAuthServerSettings.RuntimePolicyHolder> oauthPolicyHolderProvider,
        Environment environment
    ) {
        Path explicitFile = envProperties.file();
        Path dataDir = bridgeProperties.data() != null ? bridgeProperties.data().dir() : null;
        if (dataDir == null && environment != null) {
            dataDir = RuntimeEnvOverrideLoader.resolveDataDir(environment);
        }
        boolean managedOverrideMode = explicitFile == null;
        if (managedOverrideMode && dataDir == null) {
            throw new IllegalStateException("BRIDGE_DATA_DIR must be configured when opermand.env.file is unset");
        }
        Path envFile = managedOverrideMode
            ? dataDir.resolve(RuntimeEnvOverrideLoader.OVERRIDE_FILE_NAME)
            : explicitFile;

        Path backupDir = envProperties.backupDir();
        if (backupDir == null) {
            backupDir = dataDir != null
                ? dataDir.resolve("env-backups")
                : envFile.toAbsolutePath().normalize().getParent().resolve("env-backups");
        }
        PortalMessages messages = support.messagesProvider().getIfAvailable(
            () -> new PortalMessages(PortalMessages.defaultMessageSource())
        );
        EnvironmentFileEditor editor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(envFile, backupDir, settingsKeys, support.privateStorages()),
            new EnvironmentFileEditor.LifecycleHooks(support.startupFailureGuard(), support.restartRequester(), support.clock(), messages),
            new EnvironmentFileEditor.RuntimeOptions(environment, managedOverrideMode, support.jsonMapperProvider().getIfAvailable())
        );
        editor.setOAuthPolicyHolder(oauthPolicyHolderProvider.getIfAvailable());
        return editor;
    }

    @Bean
    @ConditionalOnBean(AdminRequestHelper.class)
    @ConditionalOnMissingBean(EnvironmentAdminController.class)
    public EnvironmentAdminController environmentAdminController(
        EnvironmentEditorPort editor,
        AdminRequestHelper helper
    ) {
        return new EnvironmentAdminController(editor, helper);
    }
}
