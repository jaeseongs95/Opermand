package io.github.jaeseongs95.opermand.desktop.session;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

import io.github.jaeseongs95.opermand.desktop.preflight.X11PreflightCheck;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;

/**
 * Runtime bounds and timeouts for managed desktop sessions.
 */
public record DesktopRuntimeSettings(
    Duration leaseTtl,
    Duration idleTtl,
    Duration connectTimeout,
    Duration observeTimeout,
    Duration stopGrace,
    int maxSessions,
    int maxPerOwner,
    int maxPixels,
    boolean allowAttachedRfbNoneSecurity,
    Path preflightTmpDir
) {

    public static final Duration DEFAULT_LEASE_TTL = Duration.ofMinutes(15);
    public static final Duration DEFAULT_IDLE_TTL = Duration.ofMinutes(2);
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_OBSERVE_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_STOP_GRACE = Duration.ofSeconds(5);

    public DesktopRuntimeSettings {
        Objects.requireNonNull(leaseTtl, "leaseTtl");
        Objects.requireNonNull(idleTtl, "idleTtl");
        Objects.requireNonNull(connectTimeout, "connectTimeout");
        Objects.requireNonNull(observeTimeout, "observeTimeout");
        Objects.requireNonNull(stopGrace, "stopGrace");
        Objects.requireNonNull(preflightTmpDir, "preflightTmpDir");
        if (leaseTtl.isNegative() || leaseTtl.isZero() || idleTtl.isNegative() || idleTtl.isZero()
            || connectTimeout.isNegative() || connectTimeout.isZero()
            || observeTimeout.isNegative() || observeTimeout.isZero()
            || stopGrace.isNegative() || stopGrace.isZero()) {
            throw new IllegalArgumentException("All desktop durations must be positive");
        }
        if (maxSessions < 1 || maxPerOwner < 1 || maxPerOwner > maxSessions) {
            throw new IllegalArgumentException("Invalid desktop session capacity bounds");
        }
        if (maxPixels < 1 || maxPixels > DesktopGeometry.MAX_PIXELS) {
            throw new IllegalArgumentException("Invalid maxPixels");
        }
    }

    public static DesktopRuntimeSettings defaults() {
        return new DesktopRuntimeSettings(
            DEFAULT_LEASE_TTL,
            DEFAULT_IDLE_TTL,
            DEFAULT_CONNECT_TIMEOUT,
            DEFAULT_OBSERVE_TIMEOUT,
            DEFAULT_STOP_GRACE,
            2,
            1,
            DesktopGeometry.MAX_PIXELS,
            true,
            X11PreflightCheck.systemX11TmpRoot()
        );
    }
}
