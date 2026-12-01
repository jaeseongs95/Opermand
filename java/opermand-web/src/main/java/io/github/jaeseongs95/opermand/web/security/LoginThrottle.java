package io.github.jaeseongs95.opermand.web.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * Per-source exponential backoff throttle for admin login attempts (stage 4 design B-4a, S4-SE-15).
 * After 5 consecutive failures from the same source key, subsequent attempts are blocked with {@code 429 LOGIN_THROTTLED}
 * and a {@code Retry-After} delay that doubles on each additional failure up to 15 minutes.
 * A successful login clears the source's failure record.
 */
@Component
public class LoginThrottle {

    public static final int FAILURE_THRESHOLD = 5;
    public static final Duration INITIAL_BACKOFF = Duration.ofSeconds(15);
    public static final Duration MAX_BACKOFF = Duration.ofMinutes(15);
    private static final int MAX_TRACKED_SOURCES = 4096;

    private final Clock clock;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public LoginThrottle(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Checks whether {@code source} is currently throttled.
     *
     * @return remaining wait seconds ({@code >= 1}) if throttled, or {@code 0} if allowed
     */
    public long checkRetryAfterSeconds(SourceAddressKey source) {
        Objects.requireNonNull(source, "source");
        Instant now = clock.instant();
        Bucket bucket = buckets.get(source.value());
        if (bucket == null) {
            return 0L;
        }
        synchronized (bucket) {
            if (bucket.blockedUntil != null && now.isBefore(bucket.blockedUntil)) {
                return Math.max(1L, Duration.between(now, bucket.blockedUntil).toSeconds() + 1L);
            }
            return 0L;
        }
    }

    /**
     * Records a failed login attempt from {@code source} and returns the resulting {@code Retry-After} seconds if
     * the failure threshold has been reached (or {@code 0} when still below the threshold).
     */
    public long recordFailure(SourceAddressKey source) {
        Objects.requireNonNull(source, "source");
        Instant now = clock.instant();
        evictIfNeeded(now);
        Bucket bucket = buckets.computeIfAbsent(source.value(), ignored -> new Bucket(now));
        synchronized (bucket) {
            if (Duration.between(bucket.lastAttemptAt, now).compareTo(MAX_BACKOFF) >= 0) {
                bucket.failures = 0;
                bucket.blockedUntil = null;
            }
            bucket.failures++;
            bucket.lastAttemptAt = now;
            if (bucket.failures >= FAILURE_THRESHOLD) {
                Duration delay = backoffFor(bucket.failures);
                bucket.blockedUntil = now.plus(delay);
                return Math.max(1L, delay.toSeconds());
            }
            return 0L;
        }
    }

    /** Clears throttling state after a successful login from {@code source} (S4-SE-15). */
    public void recordSuccess(SourceAddressKey source) {
        Objects.requireNonNull(source, "source");
        buckets.remove(source.value());
    }

    private Duration backoffFor(int failures) {
        int exponent = Math.min(10, Math.max(0, failures - FAILURE_THRESHOLD));
        long seconds = INITIAL_BACKOFF.toSeconds() << exponent;
        long capped = Math.min(MAX_BACKOFF.toSeconds(), seconds);
        return Duration.ofSeconds(capped);
    }

    private void evictIfNeeded(Instant now) {
        if (buckets.size() < MAX_TRACKED_SOURCES) {
            return;
        }
        Instant cutoff = now.minus(MAX_BACKOFF);
        buckets.entrySet().removeIf(entry -> {
            Bucket bucket = entry.getValue();
            synchronized (bucket) {
                return bucket.lastAttemptAt.isBefore(cutoff);
            }
        });
    }

    private static final class Bucket {
        private int failures;
        private Instant lastAttemptAt;
        private Instant blockedUntil;

        private Bucket(Instant now) {
            this.lastAttemptAt = now;
        }
    }
}
