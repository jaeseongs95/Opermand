package io.github.jaeseongs95.opermand.app.oauth;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** Static bootstrap-time OAuth 2.1 configuration (security-boundary settings that require restart to change). */
public record OAuthServerSettings(
    boolean mcpOAuthEnabled,
    boolean adminOAuthEnabled,
    String publicUrl,
    String authorizationUrl,
    String adminMcpResourceUrl,
    Path keyDirectory
) {

    public static OAuthServerSettings disabled() {
        return new OAuthServerSettings(false, false, "", "", "", null);
    }

    public boolean anyOAuthEnabled() {
        return mcpOAuthEnabled || adminOAuthEnabled;
    }

    /** Parent-context shared holder for admin-configurable OAuth runtime policy (TTLs, DCR limits, prune retention). */
    public static final class RuntimePolicyHolder {
        private final AtomicReference<OAuthRuntimePolicy> ref;

        public RuntimePolicyHolder(OAuthRuntimePolicy initial) {
            this.ref = new AtomicReference<>(Objects.requireNonNull(initial, "initial"));
        }

        public OAuthRuntimePolicy current() {
            return ref.get();
        }

        public void update(OAuthRuntimePolicy next) {
            ref.set(Objects.requireNonNull(next, "next"));
        }
    }

    /** Parent-context shared holder for the active/verify-only Ed25519 signing key ring. */
    public static final class KeyRingHolder {
        private final AtomicReference<OAuthKeyRingSnapshot> ref = new AtomicReference<>(OAuthKeyRingSnapshot.EMPTY);

        public OAuthKeyRingSnapshot current() {
            return ref.get();
        }

        public void publish(OAuthKeyRingSnapshot next) {
            ref.set(Objects.requireNonNull(next, "next"));
        }
    }
}
