package io.github.jaeseongs95.opermand.store.journal;

import java.util.Objects;

import io.github.jaeseongs95.opermand.app.attachment.PreparedOperationAttachments;

/**
 * Opaque handle for encrypted operation attachments prepared outside a database transaction by {@link JdbcOperationJournal},
 * allowing modules such as {@code opermand-migrate} to keep file I/O outside transactions without referencing {@code opermand-app}.
 */
public final class PreparedImportAttachments {

    private final PreparedOperationAttachments delegate;

    PreparedImportAttachments(PreparedOperationAttachments delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    public static PreparedImportAttachments empty() {
        return new PreparedImportAttachments(PreparedOperationAttachments.empty());
    }

    public boolean isConsumed() {
        return delegate.isConsumed();
    }

    public boolean isEmpty() {
        return delegate.isEmpty();
    }

    PreparedOperationAttachments unwrap() {
        return delegate;
    }
}
