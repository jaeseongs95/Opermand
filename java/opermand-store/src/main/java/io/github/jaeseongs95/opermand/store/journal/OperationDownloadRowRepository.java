package io.github.jaeseongs95.opermand.store.journal;

import org.springframework.data.repository.CrudRepository;

/** Spring Data JDBC repository of {@code operation_download}. */
public interface OperationDownloadRowRepository extends CrudRepository<OperationDownloadRow, String> {
}
