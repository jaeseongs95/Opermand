package io.github.jaeseongs95.opermand.store.oauth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import tools.jackson.databind.json.JsonMapper;

/** Explicit bean registrations for OAuth persistence and signing-key storage adapters. */
@Configuration(proxyBeanMethods = false)
public class OAuthStoreConfiguration {

    @Bean
    public FileOAuthSigningKeyStore fileOAuthSigningKeyStore(PrivateStorages privateStorages) {
        return new FileOAuthSigningKeyStore(privateStorages);
    }

    @Bean
    public JdbcOAuthRepository jdbcOAuthRepository(
        NamedParameterJdbcTemplate jdbc,
        UtcTimestamps timestamps,
        JsonMapper jsonMapper
    ) {
        return new JdbcOAuthRepository(jdbc, timestamps, jsonMapper);
    }
}
