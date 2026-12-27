package io.github.jaeseongs95.opermand.store.maintenance;

import java.time.Instant;

import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

/** Spring Data JDBC repository of the single-row {@code maintenance_reservation} table. */
public interface MaintenanceReservationRowRepository extends CrudRepository<MaintenanceReservationRow, Integer> {

    @Modifying
    @Query("UPDATE maintenance_reservation SET baseline_captured_at = :capturedAt, baseline_counts_json = :countsJson WHERE id = 1 AND (owner_id IS NULL OR owner_id = :ownerId)")
    int saveBaseline(@Param("ownerId") String ownerId, @Param("capturedAt") Instant capturedAt, @Param("countsJson") String countsJson);

    @Modifying
    @Query("DELETE FROM maintenance_reservation WHERE id = 1")
    int deleteActive();

    @Modifying
    @Query("DELETE FROM maintenance_reservation WHERE id = 1 AND (owner_id IS NULL OR owner_id = :ownerId)")
    int deleteOwned(@Param("ownerId") String ownerId);
}
