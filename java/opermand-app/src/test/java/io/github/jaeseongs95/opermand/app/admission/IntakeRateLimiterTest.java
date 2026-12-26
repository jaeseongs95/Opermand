package io.github.jaeseongs95.opermand.app.admission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class IntakeRateLimiterTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3931")
    @Test
    @DisplayName("rejects submissions exceeding the sliding window bound and recovers once the window elapses")
    void enforcesSlidingWindowAndRecovers() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneId.of("UTC");
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };

        AtomicLong nanos = new AtomicLong(1_000_000_000L);
        IntakeRateLimiter limiter = new IntakeRateLimiter(clock, nanos::get, 2, Duration.ofSeconds(1));
        assertThatCode(limiter::acquire).doesNotThrowAnyException();
        assertThatCode(limiter::acquire).doesNotThrowAnyException();

        assertThatThrownBy(limiter::acquire).isInstanceOfSatisfying(RequestRefusedException.class, e -> {
            assertThat(e.code()).isEqualTo(CapacityErrorCode.REQUEST_CAPACITY_EXCEEDED);
            assertThat(e.retryable()).isTrue();
            assertThat(e.attempt()).isEqualTo(ExecutionAttempt.NOT_ATTEMPTED);
        });

        // Jumping wall clock backward must not affect the monotonic window.
        now.set(now.get().minusSeconds(60));
        assertThatThrownBy(limiter::acquire).isInstanceOfSatisfying(RequestRefusedException.class, e ->
            assertThat(e.code()).isEqualTo(CapacityErrorCode.REQUEST_CAPACITY_EXCEEDED));

        nanos.addAndGet(Duration.ofSeconds(1).toNanos());
        assertThatCode(limiter::acquire).doesNotThrowAnyException();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3932")
    @Test
    @DisplayName("unlimited limiter and default Spring bean constructor behave cleanly and reject invalid parameters")
    void defaultsAndValidation() {
        IntakeRateLimiter unlimited = IntakeRateLimiter.unlimited(Clock.systemUTC());
        for (int i = 0; i < 50; i++) {
            unlimited.acquire();
        }

        IntakeRateLimiter defaultBean = new IntakeRateLimiter(Clock.systemUTC());
        defaultBean.acquire();

        assertThatThrownBy(() -> new IntakeRateLimiter(Clock.systemUTC(), -1, Duration.ofSeconds(1)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IntakeRateLimiter(Clock.systemUTC(), 1, Duration.ofMillis(-1)))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
