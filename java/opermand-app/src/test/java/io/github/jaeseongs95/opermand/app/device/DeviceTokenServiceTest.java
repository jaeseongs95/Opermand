package io.github.jaeseongs95.opermand.app.device;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.domain.device.IssuedDeviceToken;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * verifies {@link DeviceTokenService} token issuance, constant-time secret verification,
 * idempotent revocation, audit emission, and secret redaction.
 */
@VeridgerKind("SEC")
class DeviceTokenServiceTest {

    private static final Instant START = Instant.parse("2026-11-30T00:00:00Z");

    private final List<AuditEvent> auditEvents = new ArrayList<>();
    private final InMemoryDeviceTokenStore store = new InMemoryDeviceTokenStore();
    private final Digester digester = data -> {
        try {
            return Digest.of(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    };

    private DeviceTokenService service() {
        AuditLog audit = auditEvents::add;
        return new DeviceTokenService(store, audit, digester, Clock.fixed(START, ZoneOffset.UTC), new SecureRandom());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0405")
    @Test
    @DisplayName("issues pdt1.<id>.<secret>, verifies valid token, rejects 1-char tampered secret")
    void issuesAndVerifiesWithConstantTimeDigestMatch() {
        DeviceTokenService svc = service();
        IssuedDeviceToken issued = svc.issue("my-desktop", "owner");

        assertThat(issued.token()).startsWith("pdt1." + issued.id().value() + ".");
        assertThat(issued.toString()).doesNotContain(issued.token());
        assertThat(svc.looksLikeDeviceToken(issued.token())).isTrue();
        assertThat(svc.looksLikeDeviceToken("admin-secret")).isFalse();

        assertThat(auditEvents).hasSize(1);
        assertThat(auditEvents.getFirst().action()).isEqualTo(AuditAction.DEVICE_TOKEN_ISSUED);
        assertThat(auditEvents.getFirst().subject().subjectId()).isEqualTo(issued.id().value());

        assertThat(svc.verify(issued.token())).isEqualTo(new DeviceTokenVerification.Valid(issued.id(), "my-desktop"));

        // Flip a single character in the secret segment
        String raw = issued.token();
        char last = raw.charAt(raw.length() - 1);
        char flipped = last == 'A' ? 'B' : 'A';
        String tampered = raw.substring(0, raw.length() - 1) + flipped;
        assertThat(svc.verify(tampered)).isEqualTo(new DeviceTokenVerification.SecretMismatch(issued.id()));

        // Listing returns no secret or digest
        List<DeviceTokenSummary> listed = svc.list();
        assertThat(listed).hasSize(1);
        assertThat(listed.getFirst().id()).isEqualTo(issued.id());
        assertThat(listed.getFirst().isRevoked()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0406")
    @Test
    @DisplayName("double revoke is idempotent with one audit entry; revoked token is refused; malformed/unknown return typed failures")
    void revokesIdempotentlyAndRejectsMalformedOrUnknown() {
        DeviceTokenService svc = service();
        IssuedDeviceToken issued = svc.issue("dev-pc", "owner");

        DeviceTokenRevocationResult first = svc.revoke(issued.id(), "owner");
        DeviceTokenRevocationResult second = svc.revoke(issued.id(), "owner");
        assertThat(first).isInstanceOf(DeviceTokenRevocationResult.Revoked.class);
        assertThat(((DeviceTokenRevocationResult.Revoked) first).alreadyRevoked()).isFalse();
        assertThat(second).isInstanceOf(DeviceTokenRevocationResult.Revoked.class);
        assertThat(((DeviceTokenRevocationResult.Revoked) second).alreadyRevoked()).isTrue();
        assertThat(((DeviceTokenRevocationResult.Revoked) second).revokedAt()).isEqualTo(((DeviceTokenRevocationResult.Revoked) first).revokedAt());

        long revokeAudits = auditEvents.stream().filter(e -> e.action() == AuditAction.DEVICE_TOKEN_REVOKED).count();
        assertThat(revokeAudits).isEqualTo(1);

        assertThat(svc.verify(issued.token())).isEqualTo(new DeviceTokenVerification.Revoked(issued.id()));
        assertThat(svc.verify("pdt1.short.secret")).isInstanceOf(DeviceTokenVerification.InvalidFormat.class);
        assertThat(svc.verify("not-a-device-token")).isInstanceOf(DeviceTokenVerification.InvalidFormat.class);
        assertThat(svc.verify("pdt1." + "A".repeat(22) + "." + "B".repeat(43))).isInstanceOf(DeviceTokenVerification.NotFound.class);
        assertThat(svc.revoke(new DeviceTokenId("A".repeat(22)), "owner")).isInstanceOf(DeviceTokenRevocationResult.NotFound.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0407")
    @Test
    @DisplayName("handles null/malformed token formats and concurrent revocation races cleanly")
    void handlesMalformedTokensAndConcurrentRevocationRace() {
        DeviceTokenService svc = service();

        assertThat(svc.looksLikeDeviceToken(null)).isFalse();
        assertThat(svc.verify(null)).isInstanceOf(DeviceTokenVerification.InvalidFormat.class);
        assertThat(svc.verify("pdt1.nodot")).isInstanceOf(DeviceTokenVerification.InvalidFormat.class);
        assertThat(svc.verify("pdt1..secret")).isInstanceOf(DeviceTokenVerification.InvalidFormat.class);
        assertThat(svc.verify("pdt1.a.b.c")).isInstanceOf(DeviceTokenVerification.InvalidFormat.class);
        assertThat(svc.verify("pdt1." + "A".repeat(22) + ".short")).isInstanceOf(DeviceTokenVerification.InvalidFormat.class);

        DeviceTokenId id = new DeviceTokenId("C".repeat(22));
        Instant earlier = START.minusSeconds(30);
        DeviceToken unrevoked = new DeviceToken(id, "raced", new io.github.jaeseongs95.opermand.domain.device.DeviceTokenSecretDigest("a".repeat(64)),
            START.minusSeconds(60), "owner", null, null);
        DeviceToken revokedElsewhere = new DeviceToken(id, "raced", unrevoked.secretSha256(),
            START.minusSeconds(60), "owner", earlier, "other-owner");

        DeviceTokenStore racedWithTimestamp = new DeviceTokenStore() {
            private int lookups;

            @Override
            public void insert(DeviceToken token) {
            }

            @Override
            public Optional<DeviceToken> findById(DeviceTokenId tokenId) {
                return Optional.of(++lookups == 1 ? unrevoked : revokedElsewhere);
            }

            @Override
            public List<DeviceTokenSummary> listAll() {
                return List.of();
            }

            @Override
            public boolean appendRevocationIfAbsent(DeviceTokenId tokenId, Instant revokedAt, String revokedBy) {
                return false;
            }
        };
        DeviceTokenService racedSvc = new DeviceTokenService(racedWithTimestamp, auditEvents::add, digester, Clock.fixed(START, ZoneOffset.UTC), new SecureRandom());
        assertThat(racedSvc.revoke(id, "owner")).isEqualTo(new DeviceTokenRevocationResult.Revoked(id, earlier, true));

        DeviceTokenStore racedFallbackNow = new DeviceTokenStore() {
            @Override
            public void insert(DeviceToken token) {
            }

            @Override
            public Optional<DeviceToken> findById(DeviceTokenId tokenId) {
                return Optional.of(unrevoked);
            }

            @Override
            public List<DeviceTokenSummary> listAll() {
                return List.of();
            }

            @Override
            public boolean appendRevocationIfAbsent(DeviceTokenId tokenId, Instant revokedAt, String revokedBy) {
                return false;
            }
        };
        DeviceTokenService fallbackSvc = new DeviceTokenService(racedFallbackNow, auditEvents::add, digester, Clock.fixed(START, ZoneOffset.UTC), new SecureRandom());
        assertThat(fallbackSvc.revoke(id, "owner")).isEqualTo(new DeviceTokenRevocationResult.Revoked(id, START, true));
    }

    private static final class InMemoryDeviceTokenStore implements DeviceTokenStore {
        private final Map<DeviceTokenId, DeviceToken> tokens = new LinkedHashMap<>();

        @Override
        public void insert(DeviceToken token) {
            tokens.put(token.id(), token);
        }

        @Override
        public Optional<DeviceToken> findById(DeviceTokenId id) {
            return Optional.ofNullable(tokens.get(id));
        }

        @Override
        public List<DeviceTokenSummary> listAll() {
            return tokens.values().stream().map(DeviceToken::summary).toList();
        }

        @Override
        public boolean appendRevocationIfAbsent(DeviceTokenId id, Instant revokedAt, String revokedBy) {
            DeviceToken current = tokens.get(id);
            if (current == null || current.isRevoked()) {
                return false;
            }
            tokens.put(id, new DeviceToken(current.id(), current.name(), current.secretSha256(), current.createdAt(), current.createdBy(), revokedAt, revokedBy));
            return true;
        }
    }
}
