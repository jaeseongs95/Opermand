package io.github.jaeseongs95.opermand.web.admin;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/**
 * Registers all Admin HTTP API controllers, helper beans, and default extension fallbacks inside the admin child context.
 */
@Configuration(proxyBeanMethods = false)
@Import({
    OperationViewPresenter.class,
    AdminRequestHelper.class,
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
public class AdminApiConfiguration {

    public static final String CURRENT_VERSION = "4.4.0";

    /** Baseline unavailable fallback for {@code GET /api/version} until a live release checker bean is registered. */
    @Bean
    @ConditionalOnMissingBean(ReleaseCheckPort.class)
    public ReleaseCheckPort defaultReleaseCheckPort(Clock clock) {
        return refresh -> new ReleaseCheckPort.ReleaseStatusView(
            CURRENT_VERSION,
            null,
            false,
            ReleaseCheckStatus.UNAVAILABLE,
            ReleaseCheckPort.DEFAULT_RELEASE_URL,
            null,
            clock.instant().toEpochMilli()
        );
    }
}
