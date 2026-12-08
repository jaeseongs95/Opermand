package io.github.jaeseongs95.opermand.app.maintenance;

import java.time.Instant;
import java.util.Optional;

/**
 * The maintenance reservation, one row for the single-owner installation. It is stored with its reservation timestamp so it survives a restart.
 */
public interface MaintenanceStore {

    /** Durable snapshot of the active maintenance reservation. */
    record Reservation(Instant reservedAt, String ownerId, Instant baselineCapturedAt, String baselineCountsJson) {
    }

    /** True while a maintenance reservation is active. */
    boolean occupied();

    /** When the active maintenance reservation was taken, or empty when no reservation is active. */
    Optional<Instant> reservedAt();

    /** Reads the active maintenance reservation including durable owner and preservation baseline, if any. */
    default Optional<Reservation> reservation() {
        return reservedAt().map(at -> new Reservation(at, null, null, null));
    }

    /**
     * Takes the maintenance reservation at {@code reservedAt}. If a reservation is already active, throws {@code RequestRefusedException(MAINTENANCE_ACTIVE)}.
     */
    void reserve(Instant reservedAt);

    /**
     * Takes the maintenance reservation owned by {@code ownerId} at {@code reservedAt}.
     * If a reservation is already active, throws {@code RequestRefusedException(MAINTENANCE_ACTIVE)}.
     */
    default void reserve(Instant reservedAt, String ownerId) {
        reserve(reservedAt);
    }

    /** Persists the preservation baseline for the active reservation held by {@code ownerId}. */
    default void saveBaseline(String ownerId, Instant capturedAt, String countsJson) {
        throw new IllegalStateException("saveBaseline must be implemented for durable preservation");
    }

    /** Releases the active maintenance reservation. If no reservation is active, throws {@code RequestRefusedException(REQUEST_REFUSED)}. */
    void release();

    /** Releases the active maintenance reservation if it is unowned or held by {@code ownerId}. */
    default void release(String ownerId) {
        release();
    }
}
