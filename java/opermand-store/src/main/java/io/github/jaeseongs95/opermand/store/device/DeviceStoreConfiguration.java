package io.github.jaeseongs95.opermand.store.device;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.store.UtcTimestamps;

/** Explicit bean registrations for device token storage adapters. */
@Configuration(proxyBeanMethods = false)
public class DeviceStoreConfiguration {

    @Bean
    public JdbcDeviceTokenStore jdbcDeviceTokenStore(JdbcClient jdbc, UtcTimestamps timestamps) {
        return new JdbcDeviceTokenStore(jdbc, timestamps);
    }
}
