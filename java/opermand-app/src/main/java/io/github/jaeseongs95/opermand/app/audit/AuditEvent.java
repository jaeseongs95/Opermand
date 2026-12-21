package io.github.jaeseongs95.opermand.app.audit;

import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.id.OperationId;

/**
 * One audit fact stored in the append-only {@code audit_record} table (stage 4 design B-12). Only allow-listed metadata is stored: the action, its typed subject,
 * actor kind, optional correlation key, and a short note that the caller has already redacted. The timestamp is assigned by the audit store from the injected {@code Clock}.
 */
public record AuditEvent(AuditAction action, AuditSubject subject, AuditActorKind actor, String correlationKey, String note) {

    public static final int MAX_NOTE_CHARS = 512;
    public static final int MAX_CORRELATION_KEY_CHARS = 128;

    public AuditEvent {
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(note, "note");
        if (action.subjectKind() != subject.kind()) {
            throw new IllegalArgumentException("Audit action " + action + " requires subject kind " + action.subjectKind() + " but got " + subject.kind());
        }
        if (correlationKey != null && (correlationKey.isEmpty() || correlationKey.length() > MAX_CORRELATION_KEY_CHARS)) {
            throw new IllegalArgumentException("correlationKey must be 1.." + MAX_CORRELATION_KEY_CHARS + " characters when present");
        }
        if (note.length() > MAX_NOTE_CHARS) {
            throw new IllegalArgumentException("note is longer than " + MAX_NOTE_CHARS + " characters");
        }
    }

    /** Convenience constructor for operation-scoped events without a correlation key. */
    public AuditEvent(AuditAction action, OperationId operationId, String note) {
        this(action, new AuditSubject.OperationSubject(operationId), AuditActorKind.SYSTEM, null, note);
    }

    /** Convenience accessor for operation-scoped events; throws {@link IllegalStateException} when the subject is not an operation. */
    public OperationId operationId() {
        if (subject instanceof AuditSubject.OperationSubject(OperationId operationId)) {
            return operationId;
        }
        throw new IllegalStateException("AuditEvent " + action + " has subject kind " + subject.kind() + ", not OPERATION");
    }

    /** Bounds {@code note} to {@link #MAX_NOTE_CHARS} UTF-16 code units without splitting a surrogate pair. */
    public static String truncateNote(String note) {
        return truncateNote(note, MAX_NOTE_CHARS);
    }

    /** Bounds {@code note} to {@code maxChars} UTF-16 code units without splitting a surrogate pair. */
    public static String truncateNote(String note, int maxChars) {
        Objects.requireNonNull(note, "note");
        if (maxChars < 0) {
            throw new IllegalArgumentException("maxChars must not be negative");
        }
        if (note.length() <= maxChars) {
            return note;
        }
        int end = maxChars;
        if (end > 0 && Character.isHighSurrogate(note.charAt(end - 1))) {
            end--;
        }
        return note.substring(0, end);
    }
}
