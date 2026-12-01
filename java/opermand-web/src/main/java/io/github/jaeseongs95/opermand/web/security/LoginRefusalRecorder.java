package io.github.jaeseongs95.opermand.web.security;

import java.time.Clock;
import java.util.Objects;

import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind;
import io.github.jaeseongs95.opermand.app.audit.RefusalStreakLog;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;

/**
 * Records aggregated login and revoked-device-token refusals into {@link RefusalStreakLog} ({@code audit_refusal_streak})
 * without polluting {@code audit_record} on unauthenticated requests (stage 4 design B-4a, B-12, U-2).
 */
@Component
public class LoginRefusalRecorder {

    private static final int MAX_SUBJECT_CHARS = 255;

    private final RefusalStreakLog streakLog;
    private final Clock clock;

    public LoginRefusalRecorder(RefusalStreakLog streakLog, Clock clock) {
        this.streakLog = Objects.requireNonNull(streakLog, "streakLog");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public void recordTokenMismatch(SourceAddressKey source) {
        Objects.requireNonNull(source, "source");
        streakLog.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, source.value(), "TOKEN_MISMATCH", clock.instant());
    }

    public void recordOwnerMismatch(SourceAddressKey source, String issuer, String subject) {
        Objects.requireNonNull(source, "source");
        String safeIssuer = issuer == null ? "" : issuer;
        String safeSubject = subject == null ? "" : subject;
        String key = truncate("OWNER_MISMATCH:" + safeIssuer + "|" + safeSubject);
        streakLog.record(RefusalStreakKind.ADMIN_LOGIN_REFUSED, source.value(), key, clock.instant());
    }

    public void recordDeviceTokenRevoked(SourceAddressKey source, DeviceTokenId tokenId) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(tokenId, "tokenId");
        streakLog.record(RefusalStreakKind.DEVICE_TOKEN_REFUSED, source.value(), "DEVICE_TOKEN_REVOKED:" + tokenId.value(), clock.instant());
    }

    public void recordLoginSuccess(SourceAddressKey source) {
        Objects.requireNonNull(source, "source");
        streakLog.closeOpen(RefusalStreakKind.ADMIN_LOGIN_REFUSED, source.value(), clock.instant());
    }

    private String truncate(String value) {
        return value.length() <= MAX_SUBJECT_CHARS ? value : value.substring(0, MAX_SUBJECT_CHARS);
    }
}
