package io.github.jaeseongs95.opermand.desktop.model;

import java.time.Duration;
import java.util.Objects;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;

/**
 * Configuration options for opening an RFB client connection.
 */
public record RfbSessionOptions(
    boolean allowNoneSecurity,
    int maxPixels,
    Duration connectTimeout,
    Duration operationTimeout,
    SecretValue vncPassword
) {

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_OPERATION_TIMEOUT = Duration.ofSeconds(10);

    public RfbSessionOptions(
        boolean allowNoneSecurity,
        int maxPixels,
        Duration connectTimeout,
        Duration operationTimeout
    ) {
        this(allowNoneSecurity, maxPixels, connectTimeout, operationTimeout, null);
    }

    public RfbSessionOptions {
        if (maxPixels < 1 || maxPixels > DesktopGeometry.MAX_PIXELS) {
            throw new IllegalArgumentException("maxPixels must be between 1 and " + DesktopGeometry.MAX_PIXELS);
        }
        Objects.requireNonNull(connectTimeout, "connectTimeout");
        Objects.requireNonNull(operationTimeout, "operationTimeout");
        if (connectTimeout.isNegative() || connectTimeout.isZero()) {
            throw new IllegalArgumentException("connectTimeout must be positive");
        }
        if (operationTimeout.isNegative() || operationTimeout.isZero()) {
            throw new IllegalArgumentException("operationTimeout must be positive");
        }
    }

    public boolean hasVncPassword() {
        return vncPassword != null && vncPassword.length() > 0;
    }

    public static RfbSessionOptions defaults(boolean allowNoneSecurity) {
        return new RfbSessionOptions(
            allowNoneSecurity,
            DesktopGeometry.MAX_PIXELS,
            DEFAULT_CONNECT_TIMEOUT,
            DEFAULT_OPERATION_TIMEOUT,
            null
        );
    }
}
