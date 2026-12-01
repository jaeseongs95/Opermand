package io.github.jaeseongs95.opermand.app.secret;

import java.io.Serial;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.target.SecretReference;

/**
 * Thrown when a {@link SecretReference} cannot be resolved from its configured {@link SecretProvider}.
 * Messages carry only the reference identifier and sanitized failure reason, never secret material.
 */
public final class SecretResolutionException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient SecretReference reference;

    public SecretResolutionException(SecretReference reference, String reason) {
        super(formatMessage(reference, reason));
        this.reference = Objects.requireNonNull(reference, "reference");
    }

    public SecretResolutionException(SecretReference reference, String reason, Throwable cause) {
        super(formatMessage(reference, reason), cause);
        this.reference = Objects.requireNonNull(reference, "reference");
    }

    public SecretReference reference() {
        return reference;
    }

    private static String formatMessage(SecretReference reference, String reason) {
        Objects.requireNonNull(reference, "reference");
        Objects.requireNonNull(reason, "reason");
        return "Failed to resolve " + reference.text() + ": " + reason;
    }
}
