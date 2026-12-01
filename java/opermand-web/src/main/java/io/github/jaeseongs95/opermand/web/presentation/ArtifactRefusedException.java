package io.github.jaeseongs95.opermand.web.presentation;

import java.io.Serial;
import java.util.Objects;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactRefusal;

/**
 * Unchecked wrapper carrying a typed {@link ArtifactRefusal} across web controller boundaries to {@link AdminExceptionHandler}
 * so the owner sees the structured numeric budget/disk/size-limit detail in {@code ProblemDetail} (stage 4 design B-7, S4-ER-03).
 */
public final class ArtifactRefusedException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient ArtifactRefusal refusal;

    public ArtifactRefusedException(ArtifactRefusal refusal) {
        super("Artifact refused: " + Objects.requireNonNull(refusal, "refusal").code().name());
        this.refusal = refusal;
    }

    public ArtifactRefusal refusal() {
        return refusal;
    }
}
