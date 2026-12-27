package io.github.jaeseongs95.opermand.store.artifact;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

/** Spring Data JDBC repository of the chunk rows (composite key: rows are inserted with {@code JdbcAggregateOperations}, removed by statement). */
public interface ArtifactChunkRowRepository extends CrudRepository<ArtifactChunkRow, String> {

    List<ArtifactChunkRow> findByArtifactIdOrderByChunkNo(String artifactId);

    @Query("SELECT artifact_id, chunk_no, size_bytes, sha256 FROM artifact_chunk WHERE artifact_id = :artifactId AND chunk_no = :chunkNo")
    Optional<ArtifactChunkRow> findOne(@Param("artifactId") String artifactId, @Param("chunkNo") int chunkNo);

    @Modifying
    @Query("DELETE FROM artifact_chunk WHERE artifact_id = :id")
    void deleteAllOf(@Param("id") String id);
}
