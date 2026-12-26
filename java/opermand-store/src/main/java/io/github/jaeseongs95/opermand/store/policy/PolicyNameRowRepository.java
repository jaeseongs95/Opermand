package io.github.jaeseongs95.opermand.store.policy;

import java.util.List;

import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

/** Spring Data JDBC repository of the command names (composite key: only the statements below are used). */
public interface PolicyNameRowRepository extends CrudRepository<PolicyNameRow, String> {

    /** Every name, ordered by the key so that the lists keep their positions. */
    @Query("SELECT * FROM command_policy_name ORDER BY target_id, list_kind, position")
    List<PolicyNameRow> findAllOrdered();

    /** The names of one target, ordered by list kind and position. */
    @Query("SELECT * FROM command_policy_name WHERE target_id = :targetId ORDER BY list_kind, position")
    List<PolicyNameRow> findByTargetIdOrdered(@Param("targetId") String targetId);

    /** Deletes every name. */
    @Modifying
    @Query("DELETE FROM command_policy_name")
    void deleteAllNames();
}
