package io.github.jaeseongs95.opermand.web.security;

import java.time.Clock;
import java.util.Objects;


import io.github.jaeseongs95.opermand.app.audit.RefusalStreakKind;
import io.github.jaeseongs95.opermand.app.audit.RefusalStreakLog;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;

/**
 * Records aggregated login and revoked-device-token refusals into {@link RefusalStreakLog} ({@code audit_refusal_streak})
 * without polluting {@code audit_record} on unauthenticated requests (stage 4 design B-4a, B-12, U-2).
 */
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
        String prefix = "OWNER_MISMATCH:";
        int issuerBudget = MAX_SUBJECT_CHARS - prefix.length();
        String safeIssuer = sanitizeAuditComponent(issuer, issuerBudget);
        int subjectBudget = Math.max(0, issuerBudget - safeIssuer.length() - 1);
        String safeSubject = sanitizeAuditComponent(subject, subjectBudget);
        String key = truncate(prefix + safeIssuer + "|" + safeSubject);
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

    private static String sanitizeAuditComponent(String value, int maxChars) {
        if (value == null || value.isEmpty() || maxChars <= 0) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(value.length(), maxChars));
        for (int i = 0; i < value.length() && out.length() < maxChars; i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                    if (out.length() + 2 > maxChars) {
                        break;
                    }
                    out.append(c).append(value.charAt(i + 1));
                    i++;
                } else {
                    out.append('?');
                }
            } else if (Character.isLowSurrogate(c) || c == '\0' || Character.isISOControl(c)) {
                out.append('?');
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String truncate(String value) {
        if (value.length() <= MAX_SUBJECT_CHARS) {
            return value;
        }
        int end = MAX_SUBJECT_CHARS;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end);
    }
}
