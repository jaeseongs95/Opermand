package io.github.jaeseongs95.opermand.web.desktop;

import java.util.Arrays;
import java.util.Objects;

import org.jspecify.annotations.NonNull;

import io.github.jaeseongs95.opermand.domain.contract.CloseData;
import io.github.jaeseongs95.opermand.domain.contract.FrameData;
import io.github.jaeseongs95.opermand.domain.contract.InputReceipt;
import io.github.jaeseongs95.opermand.domain.contract.SessionData;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/**
 * Optional runtime bridge port connecting public MCP {@code desktop-*} tools to the live
 * desktop session coordinator without coupling {@code opermand-web} to {@code opermand-desktop}.
 */
public interface DesktopMcpPort {

    SessionData open(OwnerId owner, TargetId targetId, TargetRevision expectedRevision, RequestKey operationKey);

    SessionData status(OwnerId owner, String sessionId, long epoch);

    ObservedFrame observe(OwnerId owner, String sessionId, long epoch);

    InputReceipt input(
        OwnerId owner,
        String sessionId,
        long epoch,
        String frameId,
        long geometryRevision,
        long sequence,
        String requestKey,
        DesktopActions actions
    );

    CloseData close(OwnerId owner, String sessionId, long epoch);

    /**
     * Captured framebuffer metadata paired with raw PNG image bytes for MCP {@code content[1]}.
     */
    record ObservedFrame(FrameData frame, byte[] pngBytes) {

        public ObservedFrame {
            Objects.requireNonNull(frame, "frame");
            Objects.requireNonNull(pngBytes, "pngBytes");
            if (pngBytes.length == 0) {
                throw new IllegalArgumentException("pngBytes must not be empty");
            }
            pngBytes = pngBytes.clone();
        }

        @Override
        public byte[] pngBytes() {
            return pngBytes.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof ObservedFrame o && frame.equals(o.frame) && Arrays.equals(pngBytes, o.pngBytes);
        }

        @Override
        public int hashCode() {
            return 31 * frame.hashCode() + Arrays.hashCode(pngBytes);
        }

        @Override
        public @NonNull String toString() {
            return "ObservedFrame[frame=" + frame + ", pngBytes=" + pngBytes.length + "]";
        }
    }
}
