package io.github.jaeseongs95.opermand.store.journal;

import org.springframework.data.repository.CrudRepository;

/** Spring Data JDBC repository of {@code operation_reconciliation}. */
public interface OperationReconciliationRowRepository extends CrudRepository<OperationReconciliationRow, String> {
}
