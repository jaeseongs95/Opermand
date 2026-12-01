package io.github.jaeseongs95.opermand.app.artifact;

import java.time.Instant;
import java.util.Optional;

import io.github.jaeseongs95.opermand.domain.id.ArtifactId;

/** Storage port for {@code staged_remove} (V13, stage 4 design B-14). Implementations declare no transaction boundary. */
public interface StagedRemoveStore {

    Optional<StagedRemoveRecord> find(ArtifactId artifactId, String operationKey);

    void reserve(StagedRemoveRecord record);

    void markSettled(ArtifactId artifactId, String operationKey, Instant settledAt);
}
