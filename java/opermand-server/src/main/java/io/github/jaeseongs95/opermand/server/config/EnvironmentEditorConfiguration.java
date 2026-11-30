package io.github.jaeseongs95.opermand.server.config;

import java.nio.file.Path;
import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.jaeseongs95.opermand.app.i18n.PortalMessages;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;
import io.github.jaeseongs95.opermand.web.admin.AdminRequestHelper;
import io.github.jaeseongs95.opermand.web.admin.EnvironmentAdminController;
import io.github.jaeseongs95.opermand.web.admin.EnvironmentEditorPort;

/**
 * Standalone configuration registering {@link EnvironmentFileEditor} when {@code opermand.env.file} is configured.
 * Leaves {@code /api/environment*} disabled (404) when unconfigured ({@code S4-AD-05}).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(EnvironmentEditorProperties.class)
@ConditionalOnProperty(prefix = "opermand.env", name = "file")
public class EnvironmentEditorConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public SettingsKeys settingsKeys() {
        return SettingsKeys.loadDefault();
    }

    @Bean
    public EnvironmentFileEditor environmentFileEditor(
        EnvironmentEditorProperties envProperties,
        BridgeProperties bridgeProperties,
        SettingsKeys settingsKeys,
        PrivateStorages privateStorages,
        StartupFailureGuard startupFailureGuard,
        RestartRequester restartRequester,
        Clock clock,
        ObjectProvider<PortalMessages> messagesProvider
    ) {
        Path envFile = envProperties.file();
        Path backupDir = envProperties.backupDir();
        if (backupDir == null) {
            Path dataDir = bridgeProperties.data().dir();
            backupDir = dataDir != null
                ? dataDir.resolve("env-backups")
                : envFile.toAbsolutePath().normalize().getParent().resolve("env-backups");
        }
        PortalMessages messages = messagesProvider.getIfAvailable(
            () -> new PortalMessages(PortalMessages.defaultMessageSource())
        );
        return new EnvironmentFileEditor(
            envFile,
            backupDir,
            settingsKeys,
            privateStorages,
            startupFailureGuard,
            restartRequester,
            clock,
            messages
        );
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
