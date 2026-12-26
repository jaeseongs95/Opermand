package io.github.jaeseongs95.opermand.store.journal;

import org.springframework.data.repository.CrudRepository;

/** Spring Data JDBC repository of {@code operation_source}. */
public interface OperationSourceRowRepository extends CrudRepository<OperationSourceRow, String> {
}
