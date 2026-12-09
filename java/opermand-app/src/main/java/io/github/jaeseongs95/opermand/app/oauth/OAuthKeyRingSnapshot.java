package io.github.jaeseongs95.opermand.app.oauth;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;

/**
 * Immutable key-ring snapshot shared across MCP and Admin web contexts via a parent-context {@code AtomicReference}.
 * Holds one optional {@code ACTIVE} signing key and all {@code ACTIVE}/{@code VERIFY_ONLY} public verification keys.
 */
public final class OAuthKeyRingSnapshot {

    public static final OAuthKeyRingSnapshot EMPTY = new OAuthKeyRingSnapshot(null, Map.of());

    private final LoadedSigningKey activeKey;
    private final Map<String, LoadedSigningKey> verificationKeys;

    public OAuthKeyRingSnapshot(LoadedSigningKey activeKey, Map<String, LoadedSigningKey> verificationKeys) {
        this.activeKey = activeKey;
        Map<String, LoadedSigningKey> copy = new LinkedHashMap<>();
        if (verificationKeys != null) {
            copy.putAll(verificationKeys);
        }
        if (activeKey != null) {
            copy.putIfAbsent(activeKey.keyId().value(), activeKey);
        }
        this.verificationKeys = Collections.unmodifiableMap(copy);
    }

    public Optional<LoadedSigningKey> activeKey() {
        return Optional.ofNullable(activeKey);
    }

    public Optional<LoadedSigningKey> verificationKey(String kid) {
        if (kid == null || kid.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(verificationKeys.get(kid));
    }

    public List<LoadedSigningKey> jwksKeys() {
        return List.copyOf(verificationKeys.values());
    }

    public boolean containsKey(OAuthKeyId keyId) {
        Objects.requireNonNull(keyId, "keyId");
        return verificationKeys.containsKey(keyId.value());
    }
}
