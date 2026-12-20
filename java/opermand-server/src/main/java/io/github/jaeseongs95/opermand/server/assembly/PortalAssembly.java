package io.github.jaeseongs95.opermand.server.assembly;

import java.time.Duration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.IntervalTask;

import io.github.jaeseongs95.opermand.app.config.ExecutionAppConfiguration;
import io.github.jaeseongs95.opermand.app.recovery.SettlementRecovery;
import io.github.jaeseongs95.opermand.ssh.SshConfiguration;

/**
 * Complete product assembly combining {@link CoreAssembly}, execution services, and the SSH adapter.
 * Settings ({@link StorageSettings}, SSH settings, profiles, limits, targets, pools) are provided by
 * {@link SettingsAssembly} in production or by test configurations.
 */
@Configuration(proxyBeanMethods = false)
@Import({CoreAssembly.class, ExecutionAppConfiguration.class, SshConfiguration.class})
public class PortalAssembly {

    @Bean
    public SchedulingConfigurer portalSchedulingConfigurer(
        ObjectProvider<TaskScheduler> taskScheduler,
        SettlementRecovery settlementRecovery
    ) {
        return registrar -> {
            taskScheduler.ifAvailable(registrar::setTaskScheduler);
            registrar.addFixedDelayTask(new IntervalTask(
                settlementRecovery::sweepOnSchedule,
                Duration.ofMillis(60_000L),
                Duration.ofMillis(90_000L)
            ));
        };
    }
}
