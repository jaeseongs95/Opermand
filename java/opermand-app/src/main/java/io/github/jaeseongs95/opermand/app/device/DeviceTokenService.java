package io.github.jaeseongs95.opermand.app.device;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSecretDigest;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.domain.device.IssuedDeviceToken;
import io.github.jaeseongs95.opermand.domain.id.Digester;

/**
 * Use cases for scoped device tokens ({@code pdt1.<id>.<secret>}): issuing, listing, idempotent revoking, and constant-time verification
 * (stage 4 design B-2, S4-DT-01..09). Owns all transaction boundaries above {@link DeviceTokenStore} (Principles 4.4).
 */
@Service
public class DeviceTokenService {

    public static final String PREFIX = "pdt1.";
    private static final int ID_BYTES = 16;
    private static final int SECRET_BYTES = 32;
    private static final Pattern SECRET_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{43}$");
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();

    private final DeviceTokenStore store;
    private final AuditLog auditLog;
    private final Digester digester;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public DeviceTokenService(DeviceTokenStore store, AuditLog auditLog, Digester digester, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        this.digester = Objects.requireNonNull(digester, "digester");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Issues a new device token, persists only its SHA-256 digest, and appends {@code DEVICE_TOKEN_ISSUED} in one transaction. */
    @Transactional
    public IssuedDeviceToken issue(String name, String createdBy) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(createdBy, "createdBy");
        Instant now = clock.instant();
        DeviceTokenId id = new DeviceTokenId(randomBase64Url(ID_BYTES));
        String secret = randomBase64Url(SECRET_BYTES);
        String rawToken = PREFIX + id.value() + "." + secret;
        DeviceTokenSecretDigest digest = digestOf(secret);
        DeviceToken token = new DeviceToken(id, name, digest, now, createdBy, null, null);
        store.insert(token);
        auditLog.append(new AuditEvent(
            AuditAction.DEVICE_TOKEN_ISSUED,
            new AuditSubject.DeviceSubject(id.value()),
            AuditActorKind.OWNER,
            null,
            "Issued device token: " + token.name()
        ));
        return new IssuedDeviceToken(id, token.name(), now, rawToken);
    }

    /** Lists all device tokens without raw secrets or digests. */
    @Transactional(readOnly = true)
    public List<DeviceTokenSummary> list() {
        return store.listAll();
    }

    /**
     * Revokes a device token idempotently (S4-DT-05): if already revoked, returns the first revocation timestamp without creating a duplicate row or audit entry.
     */
    @Transactional
    public DeviceTokenRevocationResult revoke(DeviceTokenId id, String revokedBy) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(revokedBy, "revokedBy");
        Optional<DeviceToken> found = store.findById(id);
        if (found.isEmpty()) {
            return new DeviceTokenRevocationResult.NotFound(id);
        }
        DeviceToken existing = found.orElseThrow();
        if (existing.isRevoked()) {
            return new DeviceTokenRevocationResult.Revoked(id, existing.revokedAt(), true);
        }
        Instant now = clock.instant();
        boolean inserted = store.appendRevocationIfAbsent(id, now, revokedBy);
        if (inserted) {
            auditLog.append(new AuditEvent(
                AuditAction.DEVICE_TOKEN_REVOKED,
                new AuditSubject.DeviceSubject(id.value()),
                AuditActorKind.OWNER,
                null,
                "Revoked device token: " + existing.name()
            ));
            return new DeviceTokenRevocationResult.Revoked(id, now, false);
        }
        DeviceToken refreshed = store.findById(id).orElse(existing);
        Instant effectiveRevokedAt = refreshed.revokedAt() != null ? refreshed.revokedAt() : now;
        return new DeviceTokenRevocationResult.Revoked(id, effectiveRevokedAt, true);
    }

    /** Whether {@code presented} starts with the {@code pdt1.} device token prefix. */
    public boolean looksLikeDeviceToken(String presented) {
        return presented != null && presented.startsWith(PREFIX);
    }

    /**
     * Verifies a presented {@code pdt1.<id>.<secret>} token with constant-time digest comparison and zero caching so revocations take effect immediately.
     * Digest verification runs before checking revocation state to prevent unauthenticated revocation probing.
     */
    @Transactional(readOnly = true)
    public DeviceTokenVerification verify(String presented) {
        if (presented == null || !presented.startsWith(PREFIX)) {
            return new DeviceTokenVerification.InvalidFormat();
        }
        String rest = presented.substring(PREFIX.length());
        int dot = rest.indexOf('.');
        if (dot <= 0 || dot != rest.lastIndexOf('.')) {
            return new DeviceTokenVerification.InvalidFormat();
        }
        String rawId = rest.substring(0, dot);
        String rawSecret = rest.substring(dot + 1);
        if (!DeviceTokenId.PATTERN.matcher(rawId).matches() || !SECRET_PATTERN.matcher(rawSecret).matches()) {
            return new DeviceTokenVerification.InvalidFormat();
        }
        DeviceTokenId id = new DeviceTokenId(rawId);
        Optional<DeviceToken> found = store.findById(id);
        if (found.isEmpty()) {
            return new DeviceTokenVerification.NotFound();
        }
        DeviceToken stored = found.orElseThrow();
        DeviceTokenSecretDigest presentedDigest = digestOf(rawSecret);
        if (!stored.secretSha256().matches(presentedDigest)) {
            return new DeviceTokenVerification.SecretMismatch(id);
        }
        if (stored.isRevoked()) {
            return new DeviceTokenVerification.Revoked(id);
        }
        return new DeviceTokenVerification.Valid(id, stored.name());
    }

    private DeviceTokenSecretDigest digestOf(String secret) {
        return new DeviceTokenSecretDigest(digester.digestUtf8(secret).hex());
    }

    private String randomBase64Url(int byteCount) {
        byte[] bytes = new byte[byteCount];
        random.nextBytes(bytes);
        return BASE64_URL.encodeToString(bytes);
    }
}
