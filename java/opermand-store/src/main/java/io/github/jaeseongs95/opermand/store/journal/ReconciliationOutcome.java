package io.github.jaeseongs95.opermand.store.journal;

/**
 * Stored outcome values for {@code operation_reconciliation.outcome}, matching the
 * {@code V11__operation_reconciliation.sql} CHECK constraint ({@code COMPLETED}, {@code FAILED}, {@code NEVER_RAN}).
 */
public enum ReconciliationOutcome {
    COMPLETED("COMPLETED"),
    FAILED("FAILED"),
    NEVER_RAN("NEVER_RAN");

    private final String wireValue;

    ReconciliationOutcome(String wireValue) {
        this.wireValue = wireValue;
    }

    /** Returns the persisted wire/column value for this outcome. */
    public String wireValue() {
        return wireValue;
    }

    /** Resolves a persisted wire/column value into its {@link ReconciliationOutcome}, rejecting null or unknown values. */
    public static ReconciliationOutcome fromWireValue(String value) {
        if (value == null) {
            throw new IllegalArgumentException("Reconciliation outcome must not be null");
        }
        return switch (value) {
            case "COMPLETED" -> COMPLETED;
            case "FAILED" -> FAILED;
            case "NEVER_RAN" -> NEVER_RAN;
            default -> throw new IllegalArgumentException("Unknown reconciliation outcome: " + value);
        };
    }
}
