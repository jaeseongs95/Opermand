package io.github.jaeseongs95.opermand.desktop.model;

import java.time.Duration;
import java.time.Instant;

import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;

/**
 * Port isolating the RFB (VNC) protocol library behind domain/desktop abstractions (stage 4 design C.1).
 * No third-party RFB types appear in this interface.
 */
public interface RfbClientPort extends AutoCloseable {

    DesktopFrame observe(Duration timeout);

    void sendInput(DesktopActions actions);

    boolean releaseHeldInputs();

    DesktopReadiness readState(Instant observedAt);

    boolean isClosed();

    @Override
    void close();
}
