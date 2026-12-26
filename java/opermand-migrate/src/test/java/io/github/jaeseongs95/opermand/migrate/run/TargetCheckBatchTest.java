package io.github.jaeseongs95.opermand.migrate.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.migrate.plan.LegacyTranslator;
import io.github.jaeseongs95.opermand.migrate.report.MigrationReport;
import io.github.jaeseongs95.opermand.migrate.source.LegacyDirectory;
import io.github.jaeseongs95.opermand.migrate.target.ExistingHistory;
import io.github.jaeseongs95.opermand.store.journal.OperationMetadataLookup;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class TargetCheckBatchTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3585")
    @Test
    @DisplayName("TargetCheck uses batched byRequestKeys and byIds queries instead of per-row N+1 lookups")
    void targetCheckUsesBatchedLookupsInsteadOfPerRowQueries(@TempDir Path tempDir) {
        int totalRows = 600;
        Digest contract = new Digest("a".repeat(64));
        Digest otherContract = new Digest("b".repeat(64));
        List<PlannedRow> planned = new ArrayList<>(totalRows);
        for (int i = 0; i < totalRows; i++) {
            OperationId id = new OperationId(String.format("%048x", i + 1));
            RequestKey key = new RequestKey(String.format("planned-req-key-%06d", i));
            planned.add(new PlannedRow("operations.sqlite#" + i, id, key, contract, OperationState.COMPLETED));
        }

        // Row 0: already moved (same id + same contract)
        // Row 1: request key conflict (same key, different contract)
        // Row 2: id conflict (unmatched key, existing id)
        Map<RequestKey, OperationMetadataLookup.Entry> storedByKey = Map.of(
            planned.getFirst().key(), new OperationMetadataLookup.Entry(planned.getFirst().id(), contract),
            planned.get(1).key(), new OperationMetadataLookup.Entry(planned.get(1).id(), otherContract)
        );
        Map<OperationId, OperationMetadataLookup.Entry> storedById = Map.of(
            planned.get(2).id(), new OperationMetadataLookup.Entry(planned.get(2).id(), otherContract)
        );

        AtomicInteger singleKeyCalls = new AtomicInteger();
        AtomicInteger singleIdCalls = new AtomicInteger();
        AtomicInteger batchKeyCalls = new AtomicInteger();
        AtomicInteger batchIdCalls = new AtomicInteger();

        ExistingHistory countingHistory = new ExistingHistory() {
            @Override
            public Optional<OperationMetadataLookup.Entry> byRequestKey(RequestKey key) {
                singleKeyCalls.incrementAndGet();
                return Optional.ofNullable(storedByKey.get(key));
            }

            @Override
            public Optional<OperationMetadataLookup.Entry> byId(OperationId id) {
                singleIdCalls.incrementAndGet();
                return Optional.ofNullable(storedById.get(id));
            }

            @Override
            public Map<RequestKey, OperationMetadataLookup.Entry> byRequestKeys(Collection<RequestKey> keys) {
                batchKeyCalls.incrementAndGet();
                Map<RequestKey, OperationMetadataLookup.Entry> result = new HashMap<>();
                for (RequestKey key : keys) {
                    OperationMetadataLookup.Entry entry = storedByKey.get(key);
                    if (entry != null) {
                        result.put(key, entry);
                    }
                }
                return result;
            }

            @Override
            public Map<OperationId, OperationMetadataLookup.Entry> byIds(Collection<OperationId> ids) {
                batchIdCalls.incrementAndGet();
                Map<OperationId, OperationMetadataLookup.Entry> result = new HashMap<>();
                for (OperationId id : ids) {
                    OperationMetadataLookup.Entry entry = storedById.get(id);
                    if (entry != null) {
                        result.put(id, entry);
                    }
                }
                return result;
            }

            @Override
            public int unknownOperations() {
                return 0;
            }
        };

        MigrationReport report = new MigrationReport(MigrationReport.Mode.DRY_RUN);
        LegacyDirectory directory = new LegacyDirectory(tempDir);
        LegacyTranslator translator = new LegacyTranslator(org.springframework.boot.json.JsonParserFactory.getJsonParser(), new Sha256Digester());
        MigrationInput input = new MigrationInput(directory, List.of(), translator, planned, Map.of(), 32, report);

        Set<String> alreadyMoved = new TargetCheck(countingHistory, report).check(input);

        assertThat(singleKeyCalls.get()).isZero();
        assertThat(singleIdCalls.get()).isZero();
        assertThat(batchKeyCalls.get()).isEqualTo(1);
        assertThat(batchIdCalls.get()).isEqualTo(1);
        assertThat(alreadyMoved).containsExactly(planned.getFirst().id().value());
        assertThat(report.issues()).hasSize(2);
        assertThat(report.issues()).anyMatch(issue -> "REQUEST_KEY_IN_TARGET".equals(issue.code()));
        assertThat(report.issues()).anyMatch(issue -> "ID_IN_TARGET".equals(issue.code()));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3586")
    @Test
    @DisplayName("ExistingHistory default batch methods delegate to single-row lookups and omit missing entries")
    void existingHistoryDefaultBatchMethodsDelegateCleanly() {
        Digest contract = new Digest("c".repeat(64));
        OperationId foundId = new OperationId(String.format("%048x", 10));
        OperationId missingId = new OperationId(String.format("%048x", 11));
        RequestKey foundKey = new RequestKey("default-batch-found-key");
        RequestKey missingKey = new RequestKey("default-batch-missing-key");
        OperationMetadataLookup.Entry entry = new OperationMetadataLookup.Entry(foundId, contract);

        ExistingHistory singleOnlyHistory = new ExistingHistory() {
            @Override
            public Optional<OperationMetadataLookup.Entry> byRequestKey(RequestKey key) {
                return foundKey.equals(key) ? Optional.of(entry) : Optional.empty();
            }

            @Override
            public Optional<OperationMetadataLookup.Entry> byId(OperationId id) {
                return foundId.equals(id) ? Optional.of(entry) : Optional.empty();
            }

            @Override
            public int unknownOperations() {
                return 0;
            }
        };

        assertThat(singleOnlyHistory.byRequestKeys(List.of())).isEmpty();
        assertThat(singleOnlyHistory.byRequestKeys(List.of(foundKey, missingKey)))
            .containsExactlyEntriesOf(Map.of(foundKey, entry));
        assertThat(singleOnlyHistory.byIds(List.of())).isEmpty();
        assertThat(singleOnlyHistory.byIds(List.of(foundId, missingId)))
            .containsExactlyEntriesOf(Map.of(foundId, entry));
    }
}
