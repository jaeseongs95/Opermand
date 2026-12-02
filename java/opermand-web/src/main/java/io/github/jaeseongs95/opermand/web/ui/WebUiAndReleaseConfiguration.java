package io.github.jaeseongs95.opermand.web.ui;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.web.client.RestClient;

import io.github.jaeseongs95.opermand.web.release.NpmRegistryCatalog;
import io.github.jaeseongs95.opermand.web.release.PortalReleaseChecker;

/**
 * Wires static admin UI serving ({@link StaticPageConfiguration}) and release adapters
 * ({@link NpmRegistryCatalog}, {@link PortalReleaseChecker}).
 */
@Configuration(proxyBeanMethods = false)
@Import(StaticPageConfiguration.class)
public class WebUiAndReleaseConfiguration {

    @Bean
    @Primary
    public NpmRegistryCatalog npmRegistryCatalog(ObjectProvider<RestClient.Builder> restClientBuilder) {
        return new NpmRegistryCatalog(restClientBuilder.getIfAvailable(RestClient::builder));
    }

    @Bean
    @Primary
    public PortalReleaseChecker portalReleaseChecker(
        ObjectProvider<RestClient.Builder> restClientBuilder,
        ObjectProvider<Clock> clock
    ) {
        return new PortalReleaseChecker(
            restClientBuilder.getIfAvailable(RestClient::builder),
            clock.getIfAvailable(Clock::systemUTC)
        );
    }
}
