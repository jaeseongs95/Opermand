package io.github.jaeseongs95.opermand.store.journal;

import java.util.List;

import org.springframework.data.repository.CrudRepository;

/** Spring Data JDBC repository of append-only {@code operation_execution_timeline} rows (composite key). */
public interface OperationExecutionTimelineRowRepository extends CrudRepository<OperationExecutionTimelineRow, String> {

    List<OperationExecutionTimelineRow> findByOperationId(String operationId);
}
