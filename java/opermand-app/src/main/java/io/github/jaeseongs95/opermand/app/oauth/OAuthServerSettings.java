package io.github.jaeseongs95.opermand.app.oauth;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * OAuth 2.1 operating state and addresses.
 *
 * <p>The switches and the three addresses live in one atomic {@link Snapshot}, so the admin page can change them at
 * runtime and every filter, controller and service sees one consistent view on its next read. The key directory and
 * the terminal-only force-off flag are fixed at startup.
 */
public final class OAuthServerSettings {

    /** One consistent view of the switches and addresses. */
    public record Snapshot(
        boolean mcpOAuthEnabled,
        boolean adminOAuthEnabled,
        boolean paused,
        String publicUrl,
        String authorizationUrl,
        String adminMcpResourceUrl
    ) {
        public Snapshot {
            publicUrl = cleanAddress(publicUrl, "publicUrl");
            authorizationUrl = cleanAddress(authorizationUrl, "authorizationUrl");
            adminMcpResourceUrl = cleanAddress(adminMcpResourceUrl, "adminMcpResourceUrl");
        }

        private static String cleanAddress(String raw, String field) {
            if (raw == null || raw.isEmpty()) {
                return "";
            }
            if (Utf8Text.hasInvalidOrHiddenCharacters(raw)) {
                throw new IllegalArgumentException(field + " must not contain control, format, or invalid Unicode characters");
            }
            if (new Utf8Text(raw).hasOuterWhitespace()) {
                throw new IllegalArgumentException(field + " must not have leading or trailing whitespace");
            }
            return raw;
        }

        public OAuthOperatingMode mode() {
            return OAuthOperatingMode.of(mcpOAuthEnabled, adminOAuthEnabled, paused);
        }

        /** Same addresses with the switches set for {@code target}; {@link OAuthOperatingMode#MIXED} is not a target. */
        public Snapshot withMode(OAuthOperatingMode target) {
            return switch (Objects.requireNonNull(target, "target")) {
                case OFF -> new Snapshot(false, false, false, publicUrl, authorizationUrl, adminMcpResourceUrl);
                case PAUSED -> new Snapshot(true, true, true, publicUrl, authorizationUrl, adminMcpResourceUrl);
                case ON -> new Snapshot(true, true, false, publicUrl, authorizationUrl, adminMcpResourceUrl);
                case MIXED -> throw new IllegalArgumentException("MIXED is not a selectable operating mode");
            };
        }

        public Snapshot withUrls(String nextPublicUrl, String nextAuthorizationUrl, String nextAdminMcpResourceUrl) {
            return new Snapshot(mcpOAuthEnabled, adminOAuthEnabled, paused, nextPublicUrl, nextAuthorizationUrl, nextAdminMcpResourceUrl);
        }
    }

    private final AtomicReference<Snapshot> ref;
    private final Path keyDirectory;
    private final boolean forceOff;

    public OAuthServerSettings(
        boolean mcpOAuthEnabled,
        boolean adminOAuthEnabled,
        String publicUrl,
        String authorizationUrl,
        String adminMcpResourceUrl,
        Path keyDirectory
    ) {
        this(new Snapshot(mcpOAuthEnabled, adminOAuthEnabled, false, publicUrl, authorizationUrl, adminMcpResourceUrl), keyDirectory, false);
    }

    /**
     * @param initial  the stored state; ignored for the switches when {@code forceOff} is true
     * @param forceOff {@code BRIDGE_OAUTH_FORCE_OFF}: start OFF and refuse ON/PAUSED until the next restart
     */
    public OAuthServerSettings(Snapshot initial, Path keyDirectory, boolean forceOff) {
        Objects.requireNonNull(initial, "initial");
        this.ref = new AtomicReference<>(forceOff ? initial.withMode(OAuthOperatingMode.OFF) : initial);
        this.keyDirectory = keyDirectory;
        this.forceOff = forceOff;
    }

    public static OAuthServerSettings disabled() {
        return new OAuthServerSettings(false, false, "", "", "", null);
    }

    public Snapshot snapshot() {
        return ref.get();
    }

    /**
     * Publishes a new state. Callers outside {@link OAuthControlService} only use this in tests; the control service
     * validates addresses and the signing key ring before it publishes.
     */
    public void publish(Snapshot next) {
        Objects.requireNonNull(next, "next");
        if (forceOff && next.mode() != OAuthOperatingMode.OFF) {
            throw new IllegalStateException("BRIDGE_OAUTH_FORCE_OFF is set; OAuth stays off until restart without it");
        }
        ref.set(next);
    }

    public boolean mcpOAuthEnabled() {
        return ref.get().mcpOAuthEnabled();
    }

    public boolean adminOAuthEnabled() {
        return ref.get().adminOAuthEnabled();
    }

    /** True while new authorizations, DCR and authorization_code exchanges are refused (PAUSED). */
    public boolean paused() {
        Snapshot s = ref.get();
        return s.paused() && (s.mcpOAuthEnabled() || s.adminOAuthEnabled());
    }

    public String publicUrl() {
        return ref.get().publicUrl();
    }

    public String authorizationUrl() {
        return ref.get().authorizationUrl();
    }

    public String adminMcpResourceUrl() {
        return ref.get().adminMcpResourceUrl();
    }

    public Path keyDirectory() {
        return keyDirectory;
    }

    public boolean forceOff() {
        return forceOff;
    }

    public OAuthOperatingMode mode() {
        return ref.get().mode();
    }

    public boolean anyOAuthEnabled() {
        Snapshot s = ref.get();
        return s.mcpOAuthEnabled() || s.adminOAuthEnabled();
    }

    @Override
    public String toString() {
        return "OAuthServerSettings[" + ref.get() + ", keyDirectory=" + keyDirectory + ", forceOff=" + forceOff + "]";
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
