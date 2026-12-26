package io.github.jaeseongs95.opermand.server.web.admin;

import io.github.jaeseongs95.opermand.web.admin.AdminRequestHelper;
import io.github.jaeseongs95.opermand.web.admin.AdminSystemController;
import io.github.jaeseongs95.opermand.web.admin.DesktopAdminController;
import io.github.jaeseongs95.opermand.web.admin.DeviceTokenAdminController;
import io.github.jaeseongs95.opermand.web.admin.DownloadCapabilityController;
import io.github.jaeseongs95.opermand.web.admin.EnvironmentAdminController;
import io.github.jaeseongs95.opermand.web.admin.FileTransferAdminController;
import io.github.jaeseongs95.opermand.web.admin.HistoryAdminController;
import io.github.jaeseongs95.opermand.web.admin.OperationAdminController;
import io.github.jaeseongs95.opermand.web.admin.OutputAdminController;
import io.github.jaeseongs95.opermand.web.admin.ReconciliationAdminController;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckPort;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckStatus;
import io.github.jaeseongs95.opermand.web.admin.StagedFileAdminController;
import io.github.jaeseongs95.opermand.web.admin.TargetAdminController;
import io.github.jaeseongs95.opermand.web.admin.TargetManagementAdminController;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.security.AdminPersistentSessionService;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

/**
 * Registers all Admin HTTP API controllers, helper beans, and default extension fallbacks inside the admin child context.
 */
@Configuration(proxyBeanMethods = false)
@Import({
    OperationViewPresenter.class,
    TargetAdminController.class,
    OperationAdminController.class,
    ReconciliationAdminController.class,
    OutputAdminController.class,
    HistoryAdminController.class,
    DeviceTokenAdminController.class,
    FileTransferAdminController.class,
    StagedFileAdminController.class,
    DownloadCapabilityController.class,
    AdminSystemController.class,
    DesktopAdminController.class,
    EnvironmentAdminController.class,
    TargetManagementAdminController.class
})
public class AdminApiAssembly {

    @Bean
    public AdminRequestHelper adminRequestHelper(
        JsonMapper jsonMapper,
        DeviceTokenService deviceTokens,
        BrowserSessionAdapter sessionAdapter,
        WebSecuritySettings securitySettings,
        ConfiguredTargets configuredTargets,
        TargetSource targetSource,
        ObjectProvider<AdminPersistentSessionService> persistentSessionServiceProvider
    ) {
        return new AdminRequestHelper(
            jsonMapper, deviceTokens, sessionAdapter, securitySettings,
            configuredTargets, targetSource, persistentSessionServiceProvider
        );
    }


    /** Baseline unavailable fallback for {@code GET /api/version} until a live release checker bean is registered. */
    @Bean
    @ConditionalOnMissingBean(ReleaseCheckPort.class)
    public ReleaseCheckPort defaultReleaseCheckPort(Clock clock) {
        return refresh -> new ReleaseCheckPort.ReleaseStatusView(
            ReleaseCheckPort.CURRENT_VERSION,
            null,
            false,
            ReleaseCheckStatus.UNAVAILABLE,
            ReleaseCheckPort.DEFAULT_RELEASE_URL,
            null,
            clock.instant().toEpochMilli()
        );
    }
}
