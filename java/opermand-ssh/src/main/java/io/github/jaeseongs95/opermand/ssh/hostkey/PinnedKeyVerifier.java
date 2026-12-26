package io.github.jaeseongs95.opermand.ssh.hostkey;

import java.net.SocketAddress;
import java.security.PublicKey;

import org.apache.sshd.client.keyverifier.ServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;

import io.github.jaeseongs95.opermand.domain.target.Setting;

/**
 * Checks the host key of a profile that pins one: only the pinned key is accepted, whatever the mode is (CR-19). In {@code tofu} mode, an accepted pinned key is
 * recorded in known hosts when the host is not present yet. Later profiles without a pin then find the host known. A key that is not the pin is refused
 * with {@link HostKeyRefusal.Reason#PIN_MISMATCH}, in every mode, and nothing is recorded.
 */
final class PinnedKeyVerifier implements ServerKeyVerifier {

    private final PinnedFingerprintVerifier pin;
    private final RecordedKeyVerifier recorded;

    PinnedKeyVerifier(PinnedFingerprintVerifier pin, RecordedKeyVerifier recorded) {
        this.pin = pin;
        this.recorded = recorded;
    }

    @Override
    public boolean verifyServerKey(ClientSession session, SocketAddress remoteAddress, PublicKey serverKey) {
        if (!pin.matches(serverKey)) {
            ServerKeyPolicy.logRefusal(HostKeyRefusal.at(HostKeyRefusal.Reason.PIN_MISMATCH, remoteAddress, HostKeyFingerprint.of(serverKey), Setting.given(pin.pin())));
            return false;
        }
        recorded.recordFirstUse(session, remoteAddress, serverKey);
        return true;
    }
}
