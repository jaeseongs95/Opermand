package io.github.jaeseongs95.opermand.store.artifact;

import java.time.Instant;
import java.util.Optional;

import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

/** Spring Data JDBC repository for {@code staged_remove} (composite PK). */
public interface StagedRemoveRowRepository extends CrudRepository<StagedRemoveRow, String> {

    @Query("SELECT artifact_id, operation_key, input_digest, state, settled_at FROM staged_remove WHERE artifact_id = :artifactId AND operation_key = :key")
    Optional<StagedRemoveRow> findOne(@Param("artifactId") String artifactId, @Param("key") String key);

    @Modifying
    @Query("INSERT INTO staged_remove (artifact_id, operation_key, input_digest, state, settled_at) VALUES (:artifactId, :key, :digest, :state, :settledAt)")
    void insertRow(@Param("artifactId") String artifactId, @Param("key") String key, @Param("digest") String digest, @Param("state") String state,
                   @Param("settledAt") Instant settledAt);

    @Modifying
    @Query("UPDATE staged_remove SET state = 'SETTLED', settled_at = :settledAt WHERE artifact_id = :artifactId AND operation_key = :key AND state = 'RESERVED'")
    void markSettled(@Param("artifactId") String artifactId, @Param("key") String key, @Param("settledAt") Instant settledAt);

    @Modifying
    @Query("DELETE FROM staged_remove WHERE artifact_id = :id")
    void deleteAllOf(@Param("id") String id);
}
