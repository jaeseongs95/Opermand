package io.github.jaeseongs95.opermand.web.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;


/**
 * Per-source exponential backoff throttle for admin login attempts.
 * After 5 consecutive failures from the same source key, subsequent attempts are blocked with {@code 429 LOGIN_THROTTLED}
 * and a {@code Retry-After} delay that doubles on each additional failure up to 15 minutes.
 * A successful login clears the source's failure record.
 */
public class LoginThrottle {

    public static final int FAILURE_THRESHOLD = 5;
    public static final Duration INITIAL_BACKOFF = Duration.ofSeconds(15);
    public static final Duration MAX_BACKOFF = Duration.ofMinutes(15);
    static final int MAX_TRACKED_SOURCES = 4096;

    private final Clock clock;
    private final Object bucketsLock = new Object();
    private final Map<String, Bucket> buckets = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Bucket> eldest) {
            return size() > MAX_TRACKED_SOURCES;
        }
    };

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
        synchronized (bucketsLock) {
            Bucket bucket = buckets.get(source.value());
            if (bucket == null) {
                return 0L;
            }
            if (bucket.blockedUntil != null && now.isBefore(bucket.blockedUntil)) {
                return Math.max(1L, Duration.between(now, bucket.blockedUntil).toSeconds() + 1L);
            }
            return 0L;
        }
    }

    /**
     * Records a failed credential verification attempt from {@code source} and returns the resulting
     * {@code Retry-After} seconds if the failure threshold has been reached (or {@code 0} when still below
     * the threshold). Callers must not invoke this method for requests already rejected by
     * {@link #checkRetryAfterSeconds(SourceAddressKey)} before credential verification, otherwise periodic retries
     * would renew the active lockout indefinitely.
     */
    public long recordFailure(SourceAddressKey source) {
        Objects.requireNonNull(source, "source");
        Instant now = clock.instant();
        synchronized (bucketsLock) {
            Bucket bucket = buckets.computeIfAbsent(source.value(), ignored -> new Bucket(now));
            if (Duration.between(bucket.lastAttemptAt, now).compareTo(MAX_BACKOFF) >= 0) {
                bucket.failures = 0;
                bucket.blockedUntil = null;
            }
            if (bucket.failures < Integer.MAX_VALUE) {
                bucket.failures++;
            }
            bucket.lastAttemptAt = now;
            if (bucket.failures >= FAILURE_THRESHOLD) {
                Duration delay = backoffFor(bucket.failures);
                bucket.blockedUntil = now.plus(delay);
                return Math.max(1L, delay.toSeconds());
            }
            return 0L;
        }
    }

    /** Clears throttling state after a successful login from {@code source}. */
    public void recordSuccess(SourceAddressKey source) {
        Objects.requireNonNull(source, "source");
        synchronized (bucketsLock) {
            buckets.remove(source.value());
        }
    }

    int trackedSourceCount() {
        synchronized (bucketsLock) {
            return buckets.size();
        }
    }

    private Duration backoffFor(int failures) {
        int exponent = Math.clamp(failures - FAILURE_THRESHOLD, 0, 10);
        long seconds = INITIAL_BACKOFF.toSeconds() << exponent;
        long capped = Math.min(MAX_BACKOFF.toSeconds(), seconds);
        return Duration.ofSeconds(capped);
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
