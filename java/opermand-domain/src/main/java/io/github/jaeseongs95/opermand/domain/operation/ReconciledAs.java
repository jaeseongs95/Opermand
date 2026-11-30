package io.github.jaeseongs95.opermand.domain.operation;

import java.time.Instant;
import java.util.Objects;

/**
 * The owner's reconciliation record stored alongside an operation settled out of {@code UNKNOWN} (stage 4 design B-10a).
 *
 * @param evidence the evidence established by the owner
 * @param at when the reconciliation was confirmed
 */
public record ReconciledAs(ReconciliationEvidence evidence, Instant at) {

    public ReconciledAs {
        Objects.requireNonNull(evidence, "evidence");
        Objects.requireNonNull(at, "at");
    }
}
