package io.github.jaeseongs95.opermand.app.oauth;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;

/**
 * Transaction and savepoint ({@code PROPAGATION_NESTED}) owner for OAuth 2.1 batch pruning ({@code A-TX-BOUNDARY}).
 * Keeps all transaction boundaries in {@code opermand-app}, never in {@code opermand-store}, and performs key-ring refresh
 * and retired key file deletion strictly outside DB transactions ({@code A-TX-NO-FILE-IO}).
 */
@Service
public final class OAuthPruneService {

    /** How long a never-approved DCR client may stay live. */
    public static final java.time.Duration UNUSED_DCR_GRACE = java.time.Duration.ofHours(24);
    static final String UNUSED_DCR_REVOKED_BY = "system:dcr-unused";

    private static final Logger LOG = LoggerFactory.getLogger(OAuthPruneService.class);
    public static final int BATCH_SIZE = 500;

    private final OAuthRepository repository;
    private final OAuthServerSettings settings;
    private final OAuthSigningKeyStore keyStore;
    private final OAuthKeyBootstrapService bootstrapService;
    private final TransactionTemplate tx;
    private final TransactionTemplate nestedTx;
    private final Clock clock;

    public OAuthPruneService(
        OAuthRepository repository,
        OAuthServerSettings settings,
        OAuthSigningKeyStore keyStore,
        OAuthKeyBootstrapService bootstrapService,
        PlatformTransactionManager txManager,
        Clock clock
    ) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.keyStore = Objects.requireNonNull(keyStore, "keyStore");
        this.bootstrapService = Objects.requireNonNull(bootstrapService, "bootstrapService");
        this.tx = new TransactionTemplate(Objects.requireNonNull(txManager, "txManager"));
        TransactionTemplate nested = new TransactionTemplate(txManager);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.nestedTx = nested;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public record PruneSummary(
        int retiredKeys,
        int deletedRefreshTokens,
        int deletedTokenFamilies,
        int deletedAuthCodes,
        int deletedUnusedDcrClients,
        int revokedUnusedDcrClients
    ) {
    }

    private record KeyRetirementOutcome(List<OAuthKeyId> retiredKeyIds, List<SigningKeyRow> allRows) {
    }

    public PruneSummary pruneOnce(OAuthRuntimePolicy policy) {
        Instant now = clock.instant();
        Instant cutoff = now.minus(policy.pruneRetention());
        Instant keyRetireCutoff = now.minus(policy.accessTokenTtl());

        int retiredKeys = retireEligibleVerifyOnlyKeys(keyRetireCutoff, now);
        int deletedRefresh = deleteRefreshTokenBatches(cutoff);
        int deletedFamilies = deleteTokenFamilyBatches(cutoff);
        int deletedCodes = deleteAuthCodeBatches(cutoff);
        int deletedClients = deleteUnusedDcrClientBatches(cutoff);
        int revokedClients = revokeUnusedDcrClients(now);
        return new PruneSummary(retiredKeys, deletedRefresh, deletedFamilies, deletedCodes, deletedClients, revokedClients);
    }

    /**
     * A dynamically registered client that nobody approved within {@link #UNUSED_DCR_GRACE} is revoked, so
     * unauthenticated registrations stop counting toward the DCR limit after a day instead of after the retention period.
     * The revoked row is deleted later by the ordinary retention prune.
     */
    public int revokeUnusedDcrClients(Instant now) {
        return revokeUnusedDcrClientsCreatedBefore(now.minus(UNUSED_DCR_GRACE), now, UNUSED_DCR_REVOKED_BY);
    }

    /**
     * The owner's cleanup button revokes every dynamically registered client that never received an
     * authorization code or connection and has no live pending consent, whatever its age.
     */
    public int revokeNeverUsedDcrClients(Instant now, String revokedBy) {
        return revokeUnusedDcrClientsCreatedBefore(now, now, Objects.requireNonNull(revokedBy, "revokedBy"));
    }

    private int revokeUnusedDcrClientsCreatedBefore(Instant createdBefore, Instant now, String revokedBy) {
        int total = 0;
        while (true) {
            Integer revoked = tx.execute(status -> {
                int count = 0;
                for (String clientId : repository.findUnusedDcrClientIdsToRevoke(createdBefore, now, BATCH_SIZE)) {
                    count += repository.revokeUnusedDcrClient(new OAuthClientId(clientId), now, revokedBy);
                }
                return count;
            });
            int batch = revoked == null ? 0 : revoked;
            total += batch;
            if (batch < BATCH_SIZE) {
                return total;
            }
        }
    }

    private int retireEligibleVerifyOnlyKeys(Instant retireRequestedBefore, Instant now) {
        KeyRetirementOutcome outcome = tx.execute(status -> {
            List<OAuthKeyId> ready = repository.findVerifyOnlyKeysReadyToRetire(retireRequestedBefore, BATCH_SIZE);
            List<OAuthKeyId> retired = new ArrayList<>();
            for (OAuthKeyId keyId : ready) {
                if (repository.markSigningKeyRetired(keyId, now) == 1) {
                    retired.add(keyId);
                }
            }
            if (retired.isEmpty()) {
                return new KeyRetirementOutcome(List.of(), List.of());
            }
            return new KeyRetirementOutcome(retired, repository.listSigningKeys());
        });
        if (outcome == null || outcome.retiredKeyIds().isEmpty()) {
            return 0;
        }
        refreshKeyRingAndDeleteRetiredFiles(outcome);
        return outcome.retiredKeyIds().size();
    }

    private void refreshKeyRingAndDeleteRetiredFiles(KeyRetirementOutcome outcome) {
        Path keyDir = settings.keyDirectory();
        if (keyDir == null) {
            return;
        }
        Map<String, LoadedSigningKey> onDisk = keyStore.loadAllKeys(keyDir);
        bootstrapService.publishSnapshot(outcome.allRows(), onDisk);
        for (OAuthKeyId retiredKeyId : outcome.retiredKeyIds()) {
            try {
                keyStore.deleteKeyFileIfExists(keyDir, retiredKeyId);
            } catch (UncheckedIOException | UnsafeStorageException e) {
                LOG.warn("Failed to delete retired OAuth signing key file {}", retiredKeyId.value(), e);
            }
        }
    }

    private int deleteRefreshTokenBatches(Instant cutoff) {
        int total = 0;
        while (true) {
            Integer deleted = tx.execute(status -> {
                List<String> hashes = repository.findPrunableRefreshTokenHashes(cutoff, BATCH_SIZE);
                if (hashes.isEmpty()) {
                    return 0;
                }
                return repository.deleteRefreshTokensByHashes(hashes);
            });
            int batch = deleted == null ? 0 : deleted;
            total += batch;
            if (batch < BATCH_SIZE) {
                return total;
            }
        }
    }

    private int deleteTokenFamilyBatches(Instant cutoff) {
        int total = 0;
        while (true) {
            Integer deleted = tx.execute(status -> {
                List<String> ids = repository.findPrunableTokenFamilyIds(cutoff, BATCH_SIZE);
                if (ids.isEmpty()) {
                    return 0;
                }
                return repository.deleteTokenFamiliesByIds(ids);
            });
            int batch = deleted == null ? 0 : deleted;
            total += batch;
            if (batch < BATCH_SIZE) {
                return total;
            }
        }
    }

    private int deleteAuthCodeBatches(Instant cutoff) {
        int total = 0;
        while (true) {
            Integer deleted = tx.execute(status -> {
                List<String> ids = repository.findPrunableAuthCodeIds(cutoff, BATCH_SIZE);
                if (ids.isEmpty()) {
                    return 0;
                }
                return repository.deleteAuthCodesByIds(ids);
            });
            int batch = deleted == null ? 0 : deleted;
            total += batch;
            if (batch < BATCH_SIZE) {
                return total;
            }
        }
    }

    private int deleteUnusedDcrClientBatches(Instant createdBefore) {
        int total = 0;
        while (true) {
            Integer deleted = tx.execute(status -> {
                List<String> ids = repository.findPrunableUnusedDcrClientIds(createdBefore, BATCH_SIZE);
                if (ids.isEmpty()) {
                    return 0;
                }
                return deleteDcrClientIdsIndividually(ids);
            });
            int batch = deleted == null ? 0 : deleted;
            total += batch;
            if (batch < BATCH_SIZE) {
                return total;
            }
        }
    }

    private int deleteDcrClientIdsIndividually(List<String> ids) {
        int removed = 0;
        for (String clientId : ids) {
            try {
                Integer one = nestedTx.execute(nested -> repository.deleteClientById(clientId));
                if (one != null) {
                    removed += one;
                }
            } catch (DataIntegrityViolationException concurrentRef) {
                LOG.debug("Skipped pruning DCR client {} due to concurrent reference", clientId, concurrentRef);
            }
        }
        return removed;
    }
}
