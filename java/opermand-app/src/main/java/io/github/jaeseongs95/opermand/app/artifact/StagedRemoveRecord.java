package io.github.jaeseongs95.opermand.app.artifact;

import java.time.Instant;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Digest;

/** Idempotent {@code files remove} ledger record (V13, stage 4 design B-14). */
public record StagedRemoveRecord(ArtifactId artifactId, String operationKey, Digest inputDigest, StagedRemoveState state, Instant settledAt) {

    public StagedRemoveRecord {
        Objects.requireNonNull(artifactId, "artifactId");
        Objects.requireNonNull(operationKey, "operationKey");
        Objects.requireNonNull(inputDigest, "inputDigest");
        Objects.requireNonNull(state, "state");
    }
}
