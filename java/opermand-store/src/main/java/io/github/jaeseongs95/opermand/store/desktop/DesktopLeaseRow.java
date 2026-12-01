package io.github.jaeseongs95.opermand.store.desktop;

import java.time.Instant;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;

/** Spring Data JDBC persistence row for {@code desktop_lease} (V12). */
@Table("desktop_lease")
public record DesktopLeaseRow(@Id String sessionId, String operationKey, String ownerId, String inputDigest, String targetId, String targetRevision,
                              DesktopLeaseBackend backend, long epoch, DesktopLeaseState state, Instant openedAt, Instant expiresAt,
                              Instant closedAt, long version) {
}
