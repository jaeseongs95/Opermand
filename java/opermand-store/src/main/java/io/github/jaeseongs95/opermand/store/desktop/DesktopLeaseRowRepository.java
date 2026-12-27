package io.github.jaeseongs95.opermand.store.desktop;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;

/** Spring Data JDBC repository for {@code desktop_lease}. */
public interface DesktopLeaseRowRepository extends CrudRepository<DesktopLeaseRow, String> {

    Optional<DesktopLeaseRow> findByOperationKey(String operationKey);

    List<DesktopLeaseRow> findByStateOrderByOpenedAtAsc(DesktopLeaseState state);

    long countByState(DesktopLeaseState state);

    long countByTargetIdAndState(String targetId, DesktopLeaseState state);

    @Modifying
    @Query("UPDATE desktop_lease SET state = :nextState, closed_at = :closedAt, version = version + 1 "
        + "WHERE session_id = :sessionId AND state = 'OPEN' AND version = :expectedVersion")
    int transitionFromOpen(@Param("sessionId") String sessionId, @Param("expectedVersion") long expectedVersion,
                           @Param("nextState") String nextState, @Param("closedAt") Instant closedAt);

    @Modifying
    @Query("UPDATE desktop_lease SET state = 'EXPIRED', closed_at = :expiredAt, version = version + 1 WHERE state = 'OPEN'")
    int expireAllOpen(@Param("expiredAt") Instant expiredAt);
}
