package io.github.jaeseongs95.opermand.app.audit;

/** The durable append-only audit port (stage 4 design B-12). {@link #append} persists a row into {@code audit_record} and never updates or deletes existing rows. */
public interface AuditLog {

    /** @throws AuditFailedException when the record could not be persisted; the caller must not proceed with the gated action */
    void append(AuditEvent event);
}
