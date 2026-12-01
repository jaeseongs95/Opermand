package io.github.jaeseongs95.opermand.store.artifact;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;

import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveRecord;
import io.github.jaeseongs95.opermand.app.artifact.StagedRemoveStore;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.Digest;

/** JDBC adapter for {@link StagedRemoveStore} (V13, stage 4 design B-14). Declares no transactions. */
@Repository
public class JdbcStagedRemoveStore implements StagedRemoveStore {

    private final StagedRemoveRowRepository rows;

    public JdbcStagedRemoveStore(StagedRemoveRowRepository rows) {
        this.rows = rows;
    }

    @Override
    public Optional<StagedRemoveRecord> find(ArtifactId artifactId, String operationKey) {
        Objects.requireNonNull(artifactId, "artifactId");
        Objects.requireNonNull(operationKey, "operationKey");
        return rows.findOne(artifactId.value(), operationKey)
            .map(row -> new StagedRemoveRecord(new ArtifactId(row.artifactId()), row.operationKey(), new Digest(row.inputDigest()), row.state(), row.settledAt()));
    }

    @Override
    public void reserve(StagedRemoveRecord record) {
        Objects.requireNonNull(record, "record");
        try {
            rows.insertRow(record.artifactId().value(), record.operationKey(), record.inputDigest().hex(), record.state().name(), record.settledAt());
        } catch (DuplicateKeyException e) {
            throw new RequestRefusedException(RequestErrorCode.OPERATION_KEY_CONFLICT, e);
        }
    }

    @Override
    public void markSettled(ArtifactId artifactId, String operationKey, Instant settledAt) {
        Objects.requireNonNull(artifactId, "artifactId");
        Objects.requireNonNull(operationKey, "operationKey");
        Objects.requireNonNull(settledAt, "settledAt");
        rows.markSettled(artifactId.value(), operationKey, settledAt);
    }
}
