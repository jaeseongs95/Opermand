package io.github.jaeseongs95.opermand.app.oauth;

import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.storage.ReapGate;
import io.github.jaeseongs95.opermand.app.storage.ReapPermission;

/**
 * Scheduled OAuth 2.1 pruner respecting {@link ReapGate} maintenance reservations and live {@link OAuthRuntimePolicy}.
 */
@Component
public final class OAuthPruner {

    private static final Logger LOG = LoggerFactory.getLogger(OAuthPruner.class);

    private final OAuthServerSettings settings;
    private final OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private final OAuthPruneService pruneService;
    private final ReapGate reapGate;

    public OAuthPruner(
        OAuthServerSettings settings,
        OAuthServerSettings.RuntimePolicyHolder policyHolder,
        OAuthPruneService pruneService,
        ReapGate reapGate
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.policyHolder = Objects.requireNonNull(policyHolder, "policyHolder");
        this.pruneService = Objects.requireNonNull(pruneService, "pruneService");
        this.reapGate = Objects.requireNonNull(reapGate, "reapGate");
    }

    @Scheduled(fixedDelayString = "${opermand.oauth.prune-interval-ms:300000}", initialDelayString = "${opermand.oauth.prune-initial-delay-ms:60000}")
    public void runScheduled() {
        if (!settings.anyOAuthEnabled()) {
            return;
        }
        if (!(reapGate.permission() instanceof ReapPermission.Allowed)) {
            return;
        }
        OAuthPruneService.PruneSummary summary = pruneService.pruneOnce(policyHolder.current());
        if (summary.retiredKeys() > 0 || summary.deletedRefreshTokens() > 0 || summary.deletedTokenFamilies() > 0
            || summary.deletedAuthCodes() > 0 || summary.deletedUnusedDcrClients() > 0 || summary.revokedUnusedDcrClients() > 0) {
            LOG.info("OAuth prune completed: retiredKeys={}, refreshTokens={}, tokenFamilies={}, authCodes={}, dcrClients={}, unusedDcrRevoked={}",
                summary.retiredKeys(), summary.deletedRefreshTokens(), summary.deletedTokenFamilies(),
                summary.deletedAuthCodes(), summary.deletedUnusedDcrClients(), summary.revokedUnusedDcrClients());
        }
    }
}
