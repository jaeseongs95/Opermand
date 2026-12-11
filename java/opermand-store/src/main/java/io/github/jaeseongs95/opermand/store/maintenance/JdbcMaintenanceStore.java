package io.github.jaeseongs95.opermand.store.maintenance;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.stereotype.Repository;

import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;

/**
 * {@link MaintenanceStore} over the single-row table {@code maintenance_reservation}.
 * The row id is always 1: the primary key and CHECK constraint guarantee at most one active reservation.
 */
@Repository
public class JdbcMaintenanceStore implements MaintenanceStore {

    private static final int THE_ROW = 1;

    private final MaintenanceReservationRowRepository reservations;
    private final JdbcAggregateOperations aggregates;

    public JdbcMaintenanceStore(MaintenanceReservationRowRepository reservations, JdbcAggregateOperations aggregates) {
        this.reservations = reservations;
        this.aggregates = aggregates;
    }

    @Override
    public boolean occupied() {
        return reservations.existsById(THE_ROW);
    }

    @Override
    public Optional<Instant> reservedAt() {
        return reservations.findById(THE_ROW).map(MaintenanceReservationRow::reservedAt);
    }

    @Override
    public Optional<Reservation> reservation() {
        return reservations.findById(THE_ROW)
            .map(r -> new Reservation(r.reservedAt(), r.ownerId(), r.baselineCapturedAt(), r.baselineCountsJson()));
    }

    @Override
    public void reserve(Instant reservedAt) {
        reserve(reservedAt, null);
    }

    @Override
    public void reserve(Instant reservedAt, String ownerId) {
        Objects.requireNonNull(reservedAt, "reservedAt");
        try {
            aggregates.insert(new MaintenanceReservationRow(THE_ROW, reservedAt, ownerId, null, null));
        } catch (DuplicateKeyException e) {
            throw new RequestRefusedException(RequestErrorCode.MAINTENANCE_ACTIVE, e);
        }
    }

    @Override
    public void saveBaseline(String ownerId, Instant capturedAt, String countsJson) {
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(capturedAt, "capturedAt");
        Objects.requireNonNull(countsJson, "countsJson");
        if (reservations.saveBaseline(ownerId, capturedAt, countsJson) != 1) {
            throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
        }
    }

    @Override
    public void release() {
        if (reservations.deleteActive() == 0) {
            throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
        }
    }

    @Override
    public void release(String ownerId) {
        Objects.requireNonNull(ownerId, "ownerId");
        if (reservations.deleteOwned(ownerId) == 0) {
            throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
        }
    }
}
