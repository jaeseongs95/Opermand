package io.github.jaeseongs95.opermand.store.maintenance;

import java.time.Instant;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;

/** Table {@code maintenance_reservation}: single active reservation row (id 1) with owner and baseline state. */
@Table("maintenance_reservation")
public record MaintenanceReservationRow(
    @Id int id,
    Instant reservedAt,
    String ownerId,
    Instant baselineCapturedAt,
    String baselineCountsJson
) {
}
