package io.github.jaeseongs95.opermand.app.session;

import java.time.Instant;
import java.util.Objects;

/**
 * Runtime session expiration policy for administrator browser sessions (15 minutes to 30 days, default 1 day).
 */
public record AdminSessionPolicy(
    int ttlMinutes,
    String updatedBy,
    Instant updatedAt
) {

    public static final int DEFAULT_TTL_MINUTES = 1440;
    public static final int MIN_TTL_MINUTES = 15;
    public static final int MAX_TTL_MINUTES = 43_200;
    public static final long MIN_TIMEOUT_SECONDS = MIN_TTL_MINUTES * 60L;
    public static final long MAX_TIMEOUT_SECONDS = MAX_TTL_MINUTES * 60L;
    public static final long DEFAULT_IDLE_SECONDS = DEFAULT_TTL_MINUTES * 60L;
    public static final long DEFAULT_MAX_SECONDS = DEFAULT_TTL_MINUTES * 60L;

    public AdminSessionPolicy {
        validateTtlMinutes(ttlMinutes);
        Objects.requireNonNull(updatedAt, "updatedAt");
    }

    public static void validateTtlMinutes(int ttlMinutes) {
        if (ttlMinutes < MIN_TTL_MINUTES || ttlMinutes > MAX_TTL_MINUTES) {
            throw new IllegalArgumentException(
                "ttlMinutes must be between " + MIN_TTL_MINUTES + " and " + MAX_TTL_MINUTES
            );
        }
    }

    public static void validateTimeouts(long idleTimeoutSeconds, long maxLifetimeSeconds) {
        if (idleTimeoutSeconds < MIN_TIMEOUT_SECONDS || idleTimeoutSeconds > MAX_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException("idleTimeoutSeconds must be between " + MIN_TIMEOUT_SECONDS + " and " + MAX_TIMEOUT_SECONDS);
        }
        if (maxLifetimeSeconds < MIN_TIMEOUT_SECONDS || maxLifetimeSeconds > MAX_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException("maxLifetimeSeconds must be between " + MIN_TIMEOUT_SECONDS + " and " + MAX_TIMEOUT_SECONDS);
        }
        if (idleTimeoutSeconds > maxLifetimeSeconds) {
            throw new IllegalArgumentException("idleTimeoutSeconds must not exceed maxLifetimeSeconds");
        }
    }

    public long ttlSeconds() {
        return ttlMinutes * 60L;
    }
}
