package io.github.jaeseongs95.opermand.store.artifact;

import java.time.Instant;

import org.springframework.data.relational.core.mapping.Table;

import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveState;

/** Spring Data JDBC persistence row for {@code staged_remove} (V13). */
@Table("staged_remove")
public record StagedRemoveRow(String artifactId, String operationKey, String inputDigest, StagedRemoveState state, Instant settledAt) {
}
