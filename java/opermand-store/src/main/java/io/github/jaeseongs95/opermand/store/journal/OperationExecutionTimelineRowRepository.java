package io.github.jaeseongs95.opermand.store.journal;

import java.time.Instant;
import java.util.List;

import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

/** Spring Data JDBC repository of append-only {@code operation_execution_timeline} rows (composite key). */
public interface OperationExecutionTimelineRowRepository extends CrudRepository<OperationExecutionTimelineRow, String> {

    List<OperationExecutionTimelineRow> findByOperationId(String operationId);

    @Modifying
    @Query("INSERT INTO operation_execution_timeline (operation_id, phase, occurred_at) VALUES (:operationId, :phase, :occurredAt)")
    void insertPhase(@Param("operationId") String operationId, @Param("phase") String phase, @Param("occurredAt") Instant occurredAt);
}
