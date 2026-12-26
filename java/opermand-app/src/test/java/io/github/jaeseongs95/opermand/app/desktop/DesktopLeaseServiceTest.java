package io.github.jaeseongs95.opermand.app.desktop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class DesktopLeaseServiceTest {

    private static final TargetId TARGET = new TargetId("alpha");
    private static final TargetRevision REV = TargetRevision.of("a".repeat(64));

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant start) {
            this.current = new AtomicReference<>(start);
        }

        void advance(Duration delta) {
            current.set(current.get().plus(delta));
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private static final class MemoryLeaseStore implements DesktopLeaseStore {
        private final Map<String, DesktopLeaseRecord> bySession = new LinkedHashMap<>();
        private final Map<RequestKey, DesktopLeaseRecord> byKey = new LinkedHashMap<>();
        boolean forceDuplicateOnInsert;
        boolean raceExpireOnClose;
        boolean failExpireCas;

        void setRaceExpireOnClose(boolean value) {
            raceExpireOnClose = value;
        }

        @Override
        public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
            return Optional.ofNullable(byKey.get(operationKey));
        }

        @Override
        public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
            return Optional.ofNullable(bySession.get(sessionId));
        }

        @Override
        public void insert(DesktopLeaseRecord record) {
            if (forceDuplicateOnInsert || byKey.containsKey(record.operationKey())) {
                throw new DuplicateKeyException("duplicate");
            }
            bySession.put(record.sessionId(), record);
            byKey.put(record.operationKey(), record);
        }

        @Override
        public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
            DesktopLeaseRecord cur = bySession.get(sessionId);
            if (cur == null || cur.state() != DesktopLeaseState.OPEN || cur.version() != expectedVersion) {
                return false;
            }
            if (raceExpireOnClose) {
                DesktopLeaseRecord exp = withState(cur, DesktopLeaseState.EXPIRED, closedAt);
                bySession.put(sessionId, exp);
                byKey.put(exp.operationKey(), exp);
                return false;
            }
            DesktopLeaseRecord closed = withState(cur, DesktopLeaseState.CLOSED, closedAt);
            bySession.put(sessionId, closed);
            byKey.put(closed.operationKey(), closed);
            return true;
        }

        @Override
        public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
            if (failExpireCas) {
                return false;
            }
            DesktopLeaseRecord cur = bySession.get(sessionId);
            if (cur == null || cur.state() != DesktopLeaseState.OPEN || cur.version() != expectedVersion) {
                return false;
            }
            DesktopLeaseRecord exp = withState(cur, DesktopLeaseState.EXPIRED, expiredAt);
            bySession.put(sessionId, exp);
            byKey.put(exp.operationKey(), exp);
            return true;
        }

        @Override
        public int expireAllOpen(Instant expiredAt) {
            int count = 0;
            for (DesktopLeaseRecord rec : List.copyOf(bySession.values())) {
                if (rec.state() == DesktopLeaseState.OPEN) {
                    expireIfOpen(rec.sessionId(), rec.version(), expiredAt);
                    count++;
                }
            }
            return count;
        }

        @Override
        public List<DesktopLeaseRecord> listOpen() {
            return bySession.values().stream().filter(r -> r.state() == DesktopLeaseState.OPEN).toList();
        }

        @Override
        public long countOpen() {
            return listOpen().size();
        }

        private static DesktopLeaseRecord withState(DesktopLeaseRecord r, DesktopLeaseState next, Instant closedAt) {
            return new DesktopLeaseRecord(
                r.sessionId(), r.operationKey(), r.inputDigest(), r.targetId(), r.targetRevision(),
                r.backend(), r.epoch(), next, r.openedAt(), r.expiresAt(), closedAt, r.version() + 1, r.owner()
            );
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3960")
    @Test
    @DisplayName("Exercises DesktopLeaseService open/close/expiry/owner isolation/duplicate-insert race and listOpen/expireAllOpen")
    void exercisesDesktopLeaseLifecycleAndEdgeCases() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        MemoryLeaseStore store = new MemoryLeaseStore();
        DesktopLeaseService service = new DesktopLeaseService(store, new Sha256Digester(), clock);

        assertThatThrownBy(() -> service.open(new RequestKey("desk-zero-ttl-0001"), TARGET, REV, DesktopLeaseBackend.XVNC, Duration.ZERO))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.open(new RequestKey("desk-neg-ttl-00001"), TARGET, REV, DesktopLeaseBackend.XVNC, Duration.ofSeconds(-1)))
            .isInstanceOf(IllegalArgumentException.class);

        // Default-owner open, replay, owner mismatch, input mismatch, findOwned, listOpen, countOpen
        RequestKey key1 = new RequestKey("desk-lease-key-001");
        DesktopLeaseRecord lease1 = service.open(key1, TARGET, REV, DesktopLeaseBackend.XVNC);
        assertThat(service.open(key1, TARGET, REV, DesktopLeaseBackend.XVNC)).isEqualTo(lease1);
        assertThat(service.listOpen()).containsExactly(lease1);
        assertThat(service.countOpen()).isEqualTo(1L);
        assertThat(service.findBySessionId(lease1.sessionId())).contains(lease1);
        assertThat(service.findOwned(lease1.sessionId(), new OwnerId("owner"))).contains(lease1);
        assertThat(service.findOwned(lease1.sessionId(), new OwnerId("other"))).isEmpty();

        assertThatThrownBy(() -> service.open(key1, new OwnerId("other"), TARGET, REV, DesktopLeaseBackend.XVNC))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_KEY_CONFLICT));
        assertThatThrownBy(() -> service.open(key1, TARGET, REV, DesktopLeaseBackend.RFB))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_INPUT_CONFLICT));

        // Close refusals: missing session, wrong owner, stale epoch -> valid close -> idempotent re-close -> reopen refused
        assertThatThrownBy(() -> service.close("missing", 1L))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));
        assertThatThrownBy(() -> service.close(lease1.sessionId(), 1L, new OwnerId("other")))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(DesktopErrorCode.DESKTOP_NOT_FOUND));
        assertThatThrownBy(() -> service.close(lease1.sessionId(), 99L))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_LEASE));

        DesktopLeaseRecord closed = service.close(lease1.sessionId(), 1L);
        assertThat(closed.state()).isEqualTo(DesktopLeaseState.CLOSED);
        assertThat(service.close(lease1.sessionId(), 1L)).isEqualTo(closed);
        assertThatThrownBy(() -> service.open(key1, TARGET, REV, DesktopLeaseBackend.XVNC))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(DesktopErrorCode.DESKTOP_STALE_LEASE));

        // Deadline expiry on replay & close of expired lease
        RequestKey key2 = new RequestKey("desk-lease-key-002");
        DesktopLeaseRecord lease2 = service.open(key2, TARGET, REV, DesktopLeaseBackend.RDP, Duration.ofSeconds(10));
        clock.advance(Duration.ofSeconds(15));
        assertThatThrownBy(() -> service.open(key2, TARGET, REV, DesktopLeaseBackend.RDP, Duration.ofSeconds(10)))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));
        assertThatThrownBy(() -> service.close(lease2.sessionId(), 1L))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));

        // Race-expire during close
        RequestKey key3 = new RequestKey("desk-lease-key-003");
        DesktopLeaseRecord lease3 = service.open(key3, TARGET, REV, DesktopLeaseBackend.XVNC);
        store.setRaceExpireOnClose(true);
        assertThatThrownBy(() -> service.close(lease3.sessionId(), 1L))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));
        store.setRaceExpireOnClose(false);

        // expireAllOpenOnStartup
        RequestKey key4 = new RequestKey("desk-lease-key-004");
        service.open(key4, TARGET, REV, DesktopLeaseBackend.XVNC);
        assertThat(service.expireAllOpenOnStartup()).isEqualTo(1);
        assertThat(service.countOpen()).isZero();

        // DuplicateKeyException when no winner is visible propagates
        store.forceDuplicateOnInsert = true;
        assertThatThrownBy(() -> service.open(new RequestKey("desk-lease-dup-001"), TARGET, REV, DesktopLeaseBackend.XVNC))
            .isInstanceOf(DuplicateKeyException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3961")
    @Test
    @DisplayName("expireIfOpen handles null id, missing session, non-open state, active transition, and CAS loss")
    void expireIfOpenHandlesBoundaryAndRaceCases() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        MemoryLeaseStore store = new MemoryLeaseStore();
        DesktopLeaseService service = new DesktopLeaseService(store, new Sha256Digester(), clock);

        assertThatThrownBy(() -> service.expireIfOpen(null)).isInstanceOf(NullPointerException.class);
        assertThat(service.expireIfOpen("missing-session")).isFalse();

        DesktopLeaseRecord closedLease = service.open(new RequestKey("desk-expire-closed-1"), TARGET, REV, DesktopLeaseBackend.XVNC);
        service.close(closedLease.sessionId(), 1L);
        assertThat(service.expireIfOpen(closedLease.sessionId())).isFalse();
        assertThat(service.findBySessionId(closedLease.sessionId())).get()
            .extracting(DesktopLeaseRecord::state).isEqualTo(DesktopLeaseState.CLOSED);

        DesktopLeaseRecord activeLease = service.open(new RequestKey("desk-expire-active-1"), TARGET, REV, DesktopLeaseBackend.XVNC);
        clock.advance(Duration.ofSeconds(30));
        assertThat(service.expireIfOpen(activeLease.sessionId())).isTrue();
        assertThat(service.findBySessionId(activeLease.sessionId())).get().satisfies(rec -> {
            assertThat(rec.state()).isEqualTo(DesktopLeaseState.EXPIRED);
            assertThat(rec.closedAt()).isEqualTo(clock.instant());
        });
        assertThat(service.countOpen()).isZero();
        assertThat(service.expireIfOpen(activeLease.sessionId())).isFalse();

        DesktopLeaseRecord raceLease = service.open(new RequestKey("desk-expire-race-001"), TARGET, REV, DesktopLeaseBackend.XVNC);
        store.failExpireCas = true;
        assertThat(service.expireIfOpen(raceLease.sessionId())).isFalse();
        assertThat(service.findBySessionId(raceLease.sessionId())).get()
            .extracting(DesktopLeaseRecord::state).isEqualTo(DesktopLeaseState.OPEN);
    }
}
