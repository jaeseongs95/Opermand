package io.github.jaeseongs95.opermand.app.file;

import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/** One approved download that the dispatcher hands over to run: the stored input, the target as configured now, the revision the operation was approved for, and optional operation id. */
public record DownloadJob(ResolvedTarget target, TargetRevision approvedRevision, DownloadInput input, OperationId operationId) {

    public DownloadJob(ResolvedTarget target, TargetRevision approvedRevision, DownloadInput input) {
        this(target, approvedRevision, input, null);
    }

    public DownloadJob {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(approvedRevision, "approvedRevision");
        Objects.requireNonNull(input, "input");
    }
}
