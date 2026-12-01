package io.github.jaeseongs95.opermand.web.admin;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/**
 * Registers all U6 Admin HTTP API controllers, helper beans, and default extension fallbacks inside the admin child context
 * (stage 4 design A.4, B-2, B-10, {@code S4-AD-01..11}).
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
    AgentCliAdminController.class,
    EnvironmentAdminController.class
})
public class AdminApiConfiguration {

    public static final String CURRENT_VERSION = "3.0.1";

    /** Baseline unavailable fallback for {@code GET /api/version} until U9 registers a live release checker. */
    @Bean
    @ConditionalOnMissingBean(ReleaseCheckPort.class)
    public ReleaseCheckPort defaultReleaseCheckPort(Clock clock) {
        return refresh -> new ReleaseCheckPort.ReleaseStatusView(
            CURRENT_VERSION,
            null,
            false,
            "unavailable",
            ReleaseCheckPort.DEFAULT_RELEASE_URL,
            null,
            clock.instant().toEpochMilli()
        );
    }
}
