package io.github.jaeseongs95.opermand.web.presentation;

import java.util.Objects;
import java.util.Optional;

import io.github.jaeseongs95.opermand.domain.operation.ReconciliationEvidence;

/**
 * Canonical wire values for owner reconciliation outcomes shared across
 * admin reconciliation endpoints and operation view presentation.
 */
public enum ReconciliationOutcomeWire {
    COMPLETED("completed"),
    FAILED("failed"),
    NEVER_RAN("never_ran");

    private final String wire;

    ReconciliationOutcomeWire(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    public static Optional<ReconciliationOutcomeWire> fromWire(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        for (ReconciliationOutcomeWire candidate : values()) {
            if (candidate.wire.equals(raw)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    public static ReconciliationOutcomeWire fromEvidence(ReconciliationEvidence evidence) {
        Objects.requireNonNull(evidence, "evidence");
        return switch (evidence) {
            case ReconciliationEvidence.Completed ignored -> COMPLETED;
            case ReconciliationEvidence.Failed ignored -> FAILED;
            case ReconciliationEvidence.NeverRan ignored -> NEVER_RAN;
        };
    }
}
