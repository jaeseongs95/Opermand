package io.github.jaeseongs95.opermand.server.assembly;

import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAdminService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthControlPersistencePort;
import io.github.jaeseongs95.opermand.app.oauth.OAuthControlService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthKeyAdminService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthKeyBootstrapService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthPolicyPersistencePort;
import io.github.jaeseongs95.opermand.app.oauth.OAuthPruner;
import io.github.jaeseongs95.opermand.app.oauth.OAuthPruneService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRepository;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerRuntime;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.oauth.OAuthSigningKeyStore;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthUriPolicy;

import java.security.SecureRandom;
import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.transaction.PlatformTransactionManager;

import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.lifecycle.StartupStep;
import io.github.jaeseongs95.opermand.app.storage.ReapGate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Explicit bean registrations for OAuth 2.1 application services. Lives inside {@code app.oauth}
 * to preserve {@code A-OAUTH-APP-ISOLATION} against other packages in {@code opermand-app}.
 */
@Configuration(proxyBeanMethods = false)
public class OAuthAppAssembly {

    @Bean
    public OAuthUriPolicy oAuthUriPolicy() {
        return new OAuthUriPolicy();
    }

    @Bean
    public OAuthAccessTokenCodec oAuthAccessTokenCodec(JsonMapper jsonMapper) {
        return new OAuthAccessTokenCodec(jsonMapper);
    }

    @Bean
    public OAuthServerRuntime oAuthServerRuntime(
        OAuthServerSettings settings,
        OAuthServerSettings.RuntimePolicyHolder policyHolder,
        OAuthServerSettings.KeyRingHolder keyRingHolder,
        OAuthUriPolicy uriPolicy,
        Clock clock,
        SecureRandom random
    ) {
        return new OAuthServerRuntime(settings, policyHolder, keyRingHolder, uriPolicy, clock, random);
    }

    @Bean
    @Order(StartupStep.OAUTH)
    public OAuthKeyBootstrapService oAuthKeyBootstrapService(
        OAuthServerSettings settings,
        OAuthSigningKeyStore keyStore,
        OAuthRepository repository,
        OAuthServerSettings.KeyRingHolder keyRingHolder,
        PlatformTransactionManager tx,
        Clock clock,
        SecureRandom random
    ) {
        return new OAuthKeyBootstrapService(settings, keyStore, repository, keyRingHolder, tx, clock, random);
    }

    @Bean
    public OAuthKeyAdminService oAuthKeyAdminService(
        OAuthServerSettings settings,
        OAuthSigningKeyStore keyStore,
        OAuthRepository repository,
        OAuthKeyBootstrapService bootstrapService,
        AuditLog auditLog,
        PlatformTransactionManager tx,
        Clock clock
    ) {
        return new OAuthKeyAdminService(settings, keyStore, repository, bootstrapService, auditLog, tx, clock);
    }

    @Bean
    public OAuthPruneService oAuthPruneService(
        OAuthRepository repository,
        OAuthServerSettings settings,
        OAuthSigningKeyStore keyStore,
        OAuthKeyBootstrapService bootstrapService,
        PlatformTransactionManager tx,
        Clock clock
    ) {
        return new OAuthPruneService(repository, settings, keyStore, bootstrapService, tx, clock);
    }

    @Bean
    public OAuthPruner oAuthPruner(
        OAuthServerSettings settings,
        OAuthServerSettings.RuntimePolicyHolder policyHolder,
        OAuthPruneService pruneService,
        ReapGate reapGate
    ) {
        return new OAuthPruner(settings, policyHolder, pruneService, reapGate);
    }

    @Bean
    public OAuthAdminService oAuthAdminService(
        OAuthServerRuntime runtime,
        OAuthRepository repository,
        ObjectProvider<OAuthPolicyPersistencePort> policyPersistenceProvider,
        AuditLog auditLog,
        PlatformTransactionManager tx
    ) {
        return new OAuthAdminService(runtime, repository, policyPersistenceProvider, auditLog, tx);
    }

    @Bean
    public OAuthConsentService oAuthConsentService(
        OAuthServerRuntime runtime,
        OAuthRepository repository,
        AuditLog auditLog,
        PlatformTransactionManager tx
    ) {
        return new OAuthConsentService(runtime, repository, auditLog, tx);
    }

    @Bean
    public OAuthControlService oAuthControlService(
        OAuthServerRuntime runtime,
        OAuthRepository repository,
        OAuthKeyBootstrapService keyBootstrap,
        OAuthPruneService pruneService,
        ObjectProvider<OAuthControlPersistencePort> persistenceProvider,
        AuditLog auditLog,
        PlatformTransactionManager tx
    ) {
        return new OAuthControlService(runtime, repository, keyBootstrap, pruneService, persistenceProvider, auditLog, tx);
    }

    @Bean
    public OAuthTokenService oAuthTokenService(
        OAuthServerRuntime runtime,
        OAuthRepository repository,
        OAuthAccessTokenCodec tokenCodec,
        AuditLog auditLog,
        PlatformTransactionManager tx
    ) {
        return new OAuthTokenService(runtime, repository, tokenCodec, auditLog, tx);
    }
}
