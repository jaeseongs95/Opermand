package io.github.jaeseongs95.opermand.web.security;

import java.time.Clock;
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
        WindowBucket existing = buckets.computeIfPresent(key, (_, cur) -> advanceOrReset(cur, windowStart));
        if (existing != null) {
            return existing.count.get() > maxRequestsPerWindow ? retryAfterSeconds(windowStart, nowSec) : 0L;
        }
        synchronized (capacityLock) {
            if (!buckets.containsKey(key) && buckets.size() >= MAX_ENTRIES) {
                evictExpired(windowStart);
                if (buckets.size() >= MAX_ENTRIES) {
                    return retryAfterSeconds(windowStart, nowSec);
                }
            }
            WindowBucket bucket = buckets.compute(
                key,
                (_, cur) -> cur == null ? new WindowBucket(windowStart, new AtomicInteger(1)) : advanceOrReset(cur, windowStart)
            );
            return bucket.count.get() > maxRequestsPerWindow ? retryAfterSeconds(windowStart, nowSec) : 0L;
        }
    }

    private static WindowBucket advanceOrReset(WindowBucket cur, long windowStart) {
        if (cur.windowStart != windowStart) {
            return new WindowBucket(windowStart, new AtomicInteger(1));
        }
        cur.count.updateAndGet(c -> c < Integer.MAX_VALUE ? c + 1 : Integer.MAX_VALUE);
        return cur;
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
