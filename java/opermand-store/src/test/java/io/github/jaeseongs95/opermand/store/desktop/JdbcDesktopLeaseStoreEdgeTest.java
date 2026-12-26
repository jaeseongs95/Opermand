package io.github.jaeseongs95.opermand.store.desktop;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Edge-case unit tests for {@link JdbcDesktopLeaseStore} covering {@code expireIfOpen}, {@code closeIfOpen}, and {@code listOpen}.
 */
@VeridgerKind("UNIT")
class JdbcDesktopLeaseStoreEdgeTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant T1 = T0.plusSeconds(60);
    private static final String HEX = "0".repeat(64);

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4137")
    @Test
    @DisplayName("Handles expireIfOpen, closeIfOpen conflict returns, and listOpen record mapping")
    void handlesExpireCloseAndListOpen() {
        DesktopLeaseRowRepository rows = Mockito.mock(DesktopLeaseRowRepository.class);
        JdbcAggregateOperations aggregates = Mockito.mock(JdbcAggregateOperations.class);
        JdbcDesktopLeaseStore store = new JdbcDesktopLeaseStore(rows, aggregates);

        Mockito.when(rows.transitionFromOpen("sess-1", 1L, DesktopLeaseState.EXPIRED.name(), T1)).thenReturn(1);
        Mockito.when(rows.transitionFromOpen("sess-1", 2L, DesktopLeaseState.EXPIRED.name(), T1)).thenReturn(0);
        Mockito.when(rows.transitionFromOpen("sess-1", 2L, DesktopLeaseState.CLOSED.name(), T1)).thenReturn(0);

        assertThat(store.expireIfOpen("sess-1", 1L, T1)).isTrue();
        assertThat(store.expireIfOpen("sess-1", 2L, T1)).isFalse();
        assertThat(store.closeIfOpen("sess-1", 2L, T1)).isFalse();

        DesktopLeaseRow openRow = new DesktopLeaseRow("sess-1", "op-key-1234567890", "owner-1", HEX, "target-1", HEX,
                DesktopLeaseBackend.XVNC, 1L, DesktopLeaseState.OPEN, T0, T1, null, 1L);
        Mockito.when(rows.findByStateOrderByOpenedAtAsc(DesktopLeaseState.OPEN)).thenReturn(List.of(openRow));

        List<DesktopLeaseRecord> open = store.listOpen();
        assertThat(open).hasSize(1);
        assertThat(open.getFirst().sessionId()).isEqualTo("sess-1");
        assertThat(open.getFirst().state()).isEqualTo(DesktopLeaseState.OPEN);
    }
}
