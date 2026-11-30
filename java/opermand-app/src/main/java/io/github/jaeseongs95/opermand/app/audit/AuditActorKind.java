package io.github.jaeseongs95.opermand.app.audit;

/** Who caused an {@link AuditEvent} (stage 4 design B-12). */
public enum AuditActorKind {
    OWNER,
    DEVICE,
    SYSTEM
}
