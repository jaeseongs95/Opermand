package io.github.jaeseongs95.opermand.server.assembly;

import java.time.Duration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.IntervalTask;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactReaper;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentReaper;
import io.github.jaeseongs95.opermand.app.config.CoreAppConfiguration;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAppConfiguration;
import io.github.jaeseongs95.opermand.app.oauth.OAuthPruner;
import io.github.jaeseongs95.opermand.app.output.OutputReaper;
import io.github.jaeseongs95.opermand.store.StoreConfiguration;

/**
 * The part of the assembly that has no remote side and no execution side: the explicit storage configuration,
 * core application configuration (including domain beans), storage settings/startup wiring, and core scheduled tasks.
 * A test that fakes the SSH boundary and the intake of uploads builds on this class alone; {@link PortalAssembly} adds
 * the execution side and the SSH adapter.
 *
 * <p>{@code @EnableScheduling} lives in this single assembly class. The {@link StorageSettings} are not made here: a test
 * supplies them, and {@link SettingsAssembly} binds them from {@code bridge.*}.
 */
@Configuration(proxyBeanMethods = false)
@Import({StoreConfiguration.class, CoreAppConfiguration.class, OAuthAppConfiguration.class, StorageBeans.class, StorageStartup.class})
@EnableScheduling
public class CoreAssembly {

    static final long MAX_OAUTH_PRUNE_DELAY_MS = Duration.ofDays(30).toMillis();

    @Bean
    public SchedulingConfigurer coreSchedulingConfigurer(
        ObjectProvider<TaskScheduler> taskScheduler,
        OutputReaper outputReaper,
        ArtifactReaper artifactReaper,
        AttachmentReaper attachmentReaper,
        OAuthPruner oAuthPruner,
        Environment environment
    ) {
        long pruneIntervalMs = validatePositiveBoundedMillis(
            "opermand.oauth.prune-interval-ms",
            environment.getProperty("opermand.oauth.prune-interval-ms", Long.class, 300_000L)
        );
        long pruneInitialDelayMs = validatePositiveBoundedMillis(
            "opermand.oauth.prune-initial-delay-ms",
            environment.getProperty("opermand.oauth.prune-initial-delay-ms", Long.class, 60_000L)
        );
        return registrar -> {
            taskScheduler.ifAvailable(registrar::setTaskScheduler);
            registrar.addFixedDelayTask(new IntervalTask(
                outputReaper::reapOnSchedule, Duration.ofMillis(60_000L), Duration.ofMillis(60_000L)));
            registrar.addFixedDelayTask(new IntervalTask(
                artifactReaper::reapOnSchedule, Duration.ofMillis(60_000L), Duration.ofMillis(60_000L)));
            registrar.addFixedDelayTask(new IntervalTask(
                attachmentReaper::reapOnSchedule, Duration.ofMillis(300_000L), Duration.ofMillis(300_000L)));
            registrar.addFixedDelayTask(new IntervalTask(
                oAuthPruner::runScheduled, Duration.ofMillis(pruneIntervalMs), Duration.ofMillis(pruneInitialDelayMs)));
        };
    }

    private static long validatePositiveBoundedMillis(String propertyName, long value) {
        if (value <= 0L || value > MAX_OAUTH_PRUNE_DELAY_MS) {
            throw new IllegalArgumentException(propertyName + " must be between 1 and " + MAX_OAUTH_PRUNE_DELAY_MS + " ms, got: " + value);
        }
        return value;
    }
}
