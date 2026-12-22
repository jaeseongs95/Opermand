package io.github.jaeseongs95.opermand.app.session;

import java.time.Instant;
import java.util.Objects;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Transaction boundary owner for {@link AdminSessionStore#pruneExpired(Instant)}.
 * Keeps Spring transaction types inside {@code opermand-app} so {@code opermand-web} and
 * {@code opermand-store} remain free of direct transaction boundaries.
 */
public final class AdminSessionPruneService {

    private final AdminSessionStore store;
    private final TransactionTemplate pruneTx;

    public AdminSessionPruneService(AdminSessionStore store, PlatformTransactionManager transactionManager) {
        this.store = Objects.requireNonNull(store, "store");
        this.pruneTx = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
    }

    public void pruneExpired(Instant cutoff) {
        Objects.requireNonNull(cutoff, "cutoff");
        pruneTx.executeWithoutResult(_ -> store.pruneExpired(cutoff));
    }
}
