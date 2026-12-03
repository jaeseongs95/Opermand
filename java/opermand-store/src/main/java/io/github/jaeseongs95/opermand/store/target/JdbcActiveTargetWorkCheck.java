package io.github.jaeseongs95.opermand.store.target;

import java.sql.Types;
import java.util.Objects;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.target.ActiveTargetWorkCheck;
import io.github.jaeseongs95.opermand.domain.id.TargetId;

/**
 * Checks whether a target server has non-terminal operations or open remote desktop leases before allowing detachment.
 */
@Repository
public class JdbcActiveTargetWorkCheck implements ActiveTargetWorkCheck {

    private static final String ACTIVE_OPS_SQL = """
        SELECT COUNT(*)
        FROM operation
        WHERE target_id = :targetId
          AND state IN ('PENDING', 'QUEUED', 'STARTING', 'RUNNING', 'TERMINATING', 'UNKNOWN')
        """;

    private final JdbcClient jdbc;
    private final DesktopLeaseStore desktopLeases;

    public JdbcActiveTargetWorkCheck(JdbcClient jdbc, ObjectProvider<DesktopLeaseStore> desktopLeases) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.desktopLeases = Objects.requireNonNull(desktopLeases, "desktopLeases").getIfAvailable();
    }

    @Override
    public TargetBusyStatus check(TargetId targetId) {
        Objects.requireNonNull(targetId, "targetId");
        Long activeOps = jdbc.sql(ACTIVE_OPS_SQL)
            .param("targetId", targetId.value(), Types.VARCHAR)
            .query(Long.class)
            .single();
        long openLeases = 0L;
        if (desktopLeases != null) {
            for (DesktopLeaseRecord lease : desktopLeases.listOpen()) {
                if (targetId.equals(lease.targetId())) {
                    openLeases++;
                }
            }
        }
        return new TargetBusyStatus(activeOps != null ? activeOps : 0L, openLeases);
    }
}
