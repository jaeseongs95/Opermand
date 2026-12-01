package io.github.jaeseongs95.opermand.app.audit;

/** Pre-auth or token refusal event kinds aggregated in {@code audit_refusal_streak} (stage 4 design B-4a, B-12, user decision U-2). */
public enum RefusalStreakKind {
    ADMIN_LOGIN_REFUSED,
    DEVICE_TOKEN_REFUSED
}
