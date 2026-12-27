package io.github.jaeseongs95.opermand.store.output;

import java.util.Collection;
import java.util.List;

import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

/** Spring Data JDBC repository of the page digests of an output; the key is composite, so rows are read by output and removed by statement. */
public interface CommandOutputPageRowRepository extends CrudRepository<CommandOutputPageRow, String> {

    List<CommandOutputPageRow> findByOutputIdOrderByFormatAscPageNoAsc(String outputId);

    List<CommandOutputPageRow> findByOutputIdInOrderByOutputIdAscFormatAscPageNoAsc(Collection<String> outputIds);

    @Modifying
    @Query("DELETE FROM command_output_page WHERE output_id = :outputId")
    void removeByOutputId(@Param("outputId") String outputId);
}
