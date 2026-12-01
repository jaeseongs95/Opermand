package io.github.jaeseongs95.opermand.app.artifact;

import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;

/**
 * A refused reservation as the owner sees it: the error code and the {@link ArtifactReservation.Failure} numbers behind it (defect D-0012).
 *
 * @param code {@code ARTIFACT_QUOTA}, {@code ARTIFACT_STORAGE_FULL} or {@code FILE_TOO_LARGE}
 * @param detail the reservation failure numbers
 */
public record ArtifactRefusal(ErrorCode code, ArtifactReservation.Failure detail) {

    public ArtifactRefusal {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(detail, "detail");
    }

    /** Converts a non-reserved {@link ArtifactReservation} into a refusal carrying its code and numeric failure details. */
    public static ArtifactRefusal of(ArtifactReservation reservation) {
        return switch (Objects.requireNonNull(reservation, "reservation")) {
            case ArtifactReservation.Reserved reserved -> throw new IllegalArgumentException("A reserved artifact is not a refusal");
            case ArtifactReservation.BudgetExceeded budget -> new ArtifactRefusal(ExecutionErrorCode.ARTIFACT_QUOTA, budget);
            case ArtifactReservation.DiskSpaceInsufficient disk -> new ArtifactRefusal(ExecutionErrorCode.ARTIFACT_STORAGE_FULL, disk);
            case ArtifactReservation.FileTooLarge large -> new ArtifactRefusal(ArtifactErrorCode.FILE_TOO_LARGE, large);
        };
    }
}
