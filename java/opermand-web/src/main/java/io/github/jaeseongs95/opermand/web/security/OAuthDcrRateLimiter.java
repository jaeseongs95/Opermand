package io.github.jaeseongs95.opermand.web.security;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fixed-window per-source rate limiter for OAuth 2.1 Dynamic Client Registration ({@code POST /oauth/register})
 * and unauthenticated {@code GET /oauth/authorize} entry. Counts all requests (including successes) to prevent
 * client table exhaustion.
 */
public final class OAuthDcrRateLimiter {

    public static final int MAX_ENTRIES = 4_096;

    private final Clock clock;
    private final int maxRequestsPerWindow;
    private final long windowSeconds;
    private final ConcurrentHashMap<SourceAddressKey, WindowBucket> buckets = new ConcurrentHashMap<>();
    private final Object capacityLock = new Object();

    public OAuthDcrRateLimiter(Clock clock, int maxRequestsPerWindow, long windowSeconds) {
        this.clock = Objects.requireNonNull(clock, "clock");
        if (maxRequestsPerWindow <= 0 || windowSeconds <= 0L) {
            throw new IllegalArgumentException("Rate limiter parameters must be positive");
        }
        this.maxRequestsPerWindow = maxRequestsPerWindow;
        this.windowSeconds = windowSeconds;
    }

    /** Returns {@code 0} when permitted, or positive {@code Retry-After} seconds when rate-limited. */
    public long tryAcquire(SourceAddressKey key) {
        Objects.requireNonNull(key, "key");
        long nowSec = clock.instant().getEpochSecond();
        long windowStart = (nowSec / windowSeconds) * windowSeconds;
        if (!buckets.containsKey(key)) {
            synchronized (capacityLock) {
                if (!buckets.containsKey(key)) {
                    if (buckets.size() >= MAX_ENTRIES) {
                        evictExpired(windowStart);
                        if (buckets.size() >= MAX_ENTRIES) {
                            return retryAfterSeconds(windowStart, nowSec);
                        }
                    }
                    buckets.putIfAbsent(key, new WindowBucket(windowStart, new AtomicInteger(0)));
                }
            }
        }
        WindowBucket bucket = buckets.compute(key, (k, existing) -> {
            if (existing == null) {
                return null;
            }
            if (existing.windowStart != windowStart) {
                return new WindowBucket(windowStart, new AtomicInteger(1));
            }
            existing.count.incrementAndGet();
            return existing;
        });
        if (bucket == null || bucket.count.get() > maxRequestsPerWindow) {
            return retryAfterSeconds(windowStart, nowSec);
        }
        return 0L;
    }

    /** Number of tracked per-source buckets currently held in memory (always {@code <= MAX_ENTRIES}). */
    public int trackedEntryCount() {
        return buckets.size();
    }

    private long retryAfterSeconds(long windowStart, long nowSec) {
        long retryAfter = (windowStart + windowSeconds) - nowSec;
        return Math.max(1L, retryAfter);
    }

    private void evictExpired(long currentWindowStart) {
        buckets.entrySet().removeIf(e -> e.getValue().windowStart < currentWindowStart);
    }

    private record WindowBucket(long windowStart, AtomicInteger count) {
    }
}
