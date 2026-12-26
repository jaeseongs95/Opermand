package io.github.jaeseongs95.opermand.store.desktop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** Store-backed tests for {@link JdbcDesktopLeaseStore} and {@link DesktopLeaseService} (V12, stage 4 design B-13). */
@VeridgerKind("INT")
@StoreTest
@Import(JdbcDesktopLeaseStore.class)
class JdbcDesktopLeaseStoreTest {

    private final JdbcDesktopLeaseStore store;

    JdbcDesktopLeaseStoreTest(JdbcDesktopLeaseStore store) {
        this.store = store;
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0653")
    @Test
    @DisplayName("desktop_lease enforces key idempotency, input conflict, closed/expired non-reopen, and startup expiration")
    void desktopLeaseLifecycleAcrossRestart() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-30T00:00:00Z"));
        Clock clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        DesktopLeaseService service = new DesktopLeaseService(store, new Sha256Digester(), clock);
        RequestKey key1 = new RequestKey("desktop-open-key-0001");
        RequestKey key2 = new RequestKey("desktop-open-key-0002");
        TargetId target = new TargetId("alpha");
        TargetRevision rev = TargetRevision.of("a".repeat(64));

        DesktopLeaseRecord first = service.open(key1, target, rev, DesktopLeaseBackend.RFB, Duration.ofMinutes(10));
        DesktopLeaseRecord replayed = service.open(key1, target, rev, DesktopLeaseBackend.RFB, Duration.ofMinutes(10));
        assertThat(replayed.sessionId()).isEqualTo(first.sessionId());
        assertThat(replayed.epoch()).isEqualTo(1L);

        assertThatThrownBy(() -> service.open(key1, new TargetId("beta"), rev, DesktopLeaseBackend.RFB))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_INPUT_CONFLICT));

        DesktopLeaseRecord closed = service.close(first.sessionId(), first.epoch());
        assertThat(closed.state()).isEqualTo(DesktopLeaseState.CLOSED);
        assertThatThrownBy(() -> service.open(key1, target, rev, DesktopLeaseBackend.RFB))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_LEASE));

        service.open(key2, target, rev, DesktopLeaseBackend.XVNC, Duration.ofMinutes(10));
        assertThat(service.countOpen()).isEqualTo(1L);

        now.set(now.get().plusSeconds(30));
        assertThat(service.expireAllOpenOnStartup()).isEqualTo(1);
        assertThat(service.countOpen()).isZero();
        assertThatThrownBy(() -> service.open(key2, target, rev, DesktopLeaseBackend.XVNC))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));
    }
}
