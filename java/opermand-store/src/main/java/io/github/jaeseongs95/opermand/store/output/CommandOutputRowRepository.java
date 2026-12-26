package io.github.jaeseongs95.opermand.store.output;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

import io.github.jaeseongs95.opermand.app.output.OutputState;

/**
 * Spring Data JDBC repository of the output manifests. The statements are ANSI SQL. Rows are inserted and updated with {@code JdbcAggregateOperations}, not saved
 * (the id is made by the application); the version is raised first by {@link #bumpVersion}, a compare-and-set that tells two racing writers apart.
 */
public interface CommandOutputRowRepository extends CrudRepository<CommandOutputRow, String> {

    /** Moves the version from {@code expected} to {@code next}; returns the number of rows changed (1, or 0 when another writer was first). */
    @Modifying
    @Query("UPDATE command_output SET version = :next WHERE id = :id AND version = :expected")
    int bumpVersion(@Param("id") String id, @Param("expected") long expected, @Param("next") long next);

    /**
     * The outputs in any of {@code states} whose expiry is not after {@code now}. The cleaner asks it with {@code READY} and {@code UNAVAILABLE}: an output that is still
     * being written ({@code PENDING}) is not the cleaner's; its expiry is set again when it is ready or given up. The index {@code ix_command_output_expiry} is on (state, expires_at).
     */
    List<CommandOutputRow> findByStateInAndExpiresAtLessThanEqual(Collection<OutputState> states, Instant now);

    List<CommandOutputRow> findByState(OutputState state);

    @Query("SELECT id FROM command_output WHERE id IN (:ids)")
    List<String> findExistingIds(@Param("ids") Collection<String> ids);

    Optional<CommandOutputRow> findByExecutionId(String executionId);

    @Modifying
    @Query("DELETE FROM command_output WHERE id = :id")
    int removeById(@Param("id") String id);
}
