package io.github.jaeseongs95.opermand.app.audit;

/** The kind of subject an {@link AuditEvent} refers to (stage 4 design B-12). */
public enum AuditSubjectKind {
    OPERATION,
    DEVICE,
    TARGET,
    OAUTH,
    NONE
}
