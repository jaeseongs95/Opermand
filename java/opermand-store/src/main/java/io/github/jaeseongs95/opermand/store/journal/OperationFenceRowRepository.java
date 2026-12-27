package io.github.jaeseongs95.opermand.store.journal;

import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

/** Spring Data JDBC repository of {@code operation_fence}. */
public interface OperationFenceRowRepository extends CrudRepository<OperationFenceRow, String> {

    @Modifying
    @Query("DELETE FROM operation_fence WHERE operation_id = :operationId")
    void deleteByOperation(@Param("operationId") String operationId);
}
