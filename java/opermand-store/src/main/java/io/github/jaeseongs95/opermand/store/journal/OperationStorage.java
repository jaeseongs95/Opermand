package io.github.jaeseongs95.opermand.store.journal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;

import io.github.jaeseongs95.opermand.app.attachment.AttachmentMetadata;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentStore;
import io.github.jaeseongs95.opermand.app.attachment.AttachmentUnreadableException;
import io.github.jaeseongs95.opermand.app.attachment.OperationAttachmentPreparer;
import io.github.jaeseongs95.opermand.app.attachment.PreparedAttachment;
import io.github.jaeseongs95.opermand.app.attachment.PreparedOperationAttachments;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentId;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentRole;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.DecisionRecord;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationInput;
import io.github.jaeseongs95.opermand.domain.operation.OperationSnapshot;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.ReconciledAs;
import io.github.jaeseongs95.opermand.domain.operation.RecordedResult;
import io.github.jaeseongs95.opermand.domain.operation.Settlement;
import io.github.jaeseongs95.opermand.domain.operation.SourceInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import tools.jackson.core.JacksonException;

/**
 * The reading and writing of one operation across the tables of the journal and its encrypted body attachments (stage 4 design B-15).
 *
 * <p>Reading splits cleanly into two stages so callers can keep database transactions free of file/crypto I/O (Principles 4.4):
 * <ol>
 *   <li>{@link #fetchRaw(OperationRow)} reads only SQL rows (including {@code attachment} metadata) inside the caller's read-only transaction.</li>
 *   <li>{@link #hydrate(LoadedOperation)} (strict, fail-closed) or {@link #hydrateForHistory(LoadedOperation)} (per-row masked fallback on unreadable bodies) runs
 *       file reads and AES-GCM decryption outside the transaction.</li>
 * </ol>
 *
 * <p>Writing accepts {@link PreparedOperationAttachments} already encrypted and {@code fsync}ed outside the write transaction; inside the transaction only
 * {@code attachment} metadata and journal rows are inserted.
 */
class OperationStorage {

    private static final Logger LOG = LoggerFactory.getLogger(OperationStorage.class);
    private static final int BATCH_CHUNK_SIZE = 500;

    /** Masked sentinel shown in read-only history views when an attachment file is missing, corrupted, or undecryptable (stage 4 design B-15). */
    static final String MASKED_BODY = "본문을 읽을 수 없음";
    static final String MASKED_ARGV_JSON = "[\"본문을 읽을 수 없음\"]";
    static final List<String> MASKED_RESULT_TEXTS = List.of(MASKED_BODY);

    /** The states that hold concurrency slots: derived from the domain's {@code isActive()} so that the two cannot drift apart. */
    static final Set<OperationState> ACTIVE_STATES = Arrays.stream(OperationState.values()).filter(OperationState::isActive)
        .collect(Collectors.toCollection(() -> EnumSet.noneOf(OperationState.class)));

    private final OperationRowRepository operations;
    private final OperationCommandRowRepository commands;
    private final OperationSourceRowRepository sources;
    private final OperationUploadRowRepository uploads;
    private final OperationDownloadRowRepository downloads;
    private final OperationDecisionRowRepository decisions;
    private final OperationResultRowRepository results;
    private final OperationReconciliationRowRepository reconciliations;
    private final OperationSlotRowRepository slots;
    private final OperationFenceRowRepository fences;
    private final JdbcAggregateOperations aggregates;
    private final OperationMapper mapper;
    private final AttachmentStore attachments;
    private final OperationAttachmentPreparer preparer;

    OperationStorage(OperationRowRepository operations, OperationCommandRowRepository commands, OperationSourceRowRepository sources,
                     OperationUploadRowRepository uploads, OperationDownloadRowRepository downloads, OperationDecisionRowRepository decisions,
                     OperationResultRowRepository results, OperationReconciliationRowRepository reconciliations, OperationSlotRowRepository slots,
                     OperationFenceRowRepository fences, JdbcAggregateOperations aggregates, OperationMapper mapper, AttachmentStore attachments,
                     OperationAttachmentPreparer preparer) {
        this.operations = operations;
        this.commands = commands;
        this.sources = sources;
        this.uploads = uploads;
        this.downloads = downloads;
        this.decisions = decisions;
        this.results = results;
        this.reconciliations = reconciliations;
        this.slots = slots;
        this.fences = fences;
        this.aggregates = aggregates;
        this.mapper = mapper;
        this.attachments = attachments;
        this.preparer = preparer;
    }

    /** DB-only snapshot of an operation and its attachment metadata rows; contains zero decrypted file contents. */
    record LoadedOperation(OperationRow row, OperationCommandRow command, OperationSourceRow source, OperationUploadRow upload, OperationDownloadRow download,
                           OperationDecisionRow decision, OperationResultRow result, OperationReconciliationRow reconciliation,
                           Map<AttachmentId, AttachmentMetadata> metadata) {
    }

    /** Reads only SQL rows and attachment metadata inside the caller's transaction (zero file/crypto I/O). */
    LoadedOperation fetchRaw(OperationRow row) {
        String id = row.id();
        OperationCommandRow command = null;
        OperationSourceRow source = null;
        OperationUploadRow upload = null;
        OperationDownloadRow download = null;
        List<AttachmentId> attachmentIds = new ArrayList<>(5);
        switch (row.kind()) {
            case COMMAND -> {
                command = commands.findById(id).orElseThrow(OperationStorage::brokenRecord);
                addAttachmentId(attachmentIds, command.commandTextAttachmentId());
                addAttachmentId(attachmentIds, command.callerContextAttachmentId());
                addAttachmentId(attachmentIds, command.displayContextAttachmentId());
            }
            case SOURCE -> {
                source = sources.findById(id).orElseThrow(OperationStorage::brokenRecord);
                addAttachmentId(attachmentIds, source.launcherCommandAttachmentId());
                addAttachmentId(attachmentIds, source.argvJsonAttachmentId());
                addAttachmentId(attachmentIds, source.callerContextAttachmentId());
                addAttachmentId(attachmentIds, source.displayContextAttachmentId());
            }
            case UPLOAD -> upload = uploads.findById(id).orElseThrow(OperationStorage::brokenRecord);
            case DOWNLOAD -> {
                download = downloads.findById(id).orElseThrow(OperationStorage::brokenRecord);
                addAttachmentId(attachmentIds, download.callerContextAttachmentId());
                addAttachmentId(attachmentIds, download.displayContextAttachmentId());
            }
        }
        OperationDecisionRow decision = decisions.findById(id).orElse(null);
        OperationResultRow result = row.outcomeCertainty() == null ? null : results.findById(id).orElse(null);
        if (result != null) {
            addAttachmentId(attachmentIds, result.resultTextsAttachmentId());
        }
        OperationReconciliationRow reconciliation = reconciliations.findById(id).orElse(null);
        Map<AttachmentId, AttachmentMetadata> metadata = attachments.findMetadata(attachmentIds);
        return new LoadedOperation(row, command, source, upload, download, decision, result, reconciliation, metadata);
    }

    /** Reads only SQL rows and attachment metadata for a batch of operations in constant query count (zero file/crypto I/O). */
    List<LoadedOperation> fetchRawBatch(List<OperationRow> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<String> allIds = new ArrayList<>(rows.size());
        List<String> cmdIds = new ArrayList<>();
        List<String> srcIds = new ArrayList<>();
        List<String> upIds = new ArrayList<>();
        List<String> dlIds = new ArrayList<>();
        List<String> settledIds = new ArrayList<>();
        for (OperationRow row : rows) {
            String id = row.id();
            allIds.add(id);
            switch (row.kind()) {
                case COMMAND -> cmdIds.add(id);
                case SOURCE -> srcIds.add(id);
                case UPLOAD -> upIds.add(id);
                case DOWNLOAD -> dlIds.add(id);
            }
            if (row.outcomeCertainty() != null) {
                settledIds.add(id);
            }
        }
        Map<String, OperationCommandRow> cmdMap = findMap(cmdIds, commands::findAllById, OperationCommandRow::operationId);
        Map<String, OperationSourceRow> srcMap = findMap(srcIds, sources::findAllById, OperationSourceRow::operationId);
        Map<String, OperationUploadRow> upMap = findMap(upIds, uploads::findAllById, OperationUploadRow::operationId);
        Map<String, OperationDownloadRow> dlMap = findMap(dlIds, downloads::findAllById, OperationDownloadRow::operationId);
        Map<String, OperationDecisionRow> decisionMap = findMap(allIds, decisions::findAllById, OperationDecisionRow::operationId);
        Map<String, OperationResultRow> resultMap = findMap(settledIds, results::findAllById, OperationResultRow::operationId);
        Map<String, OperationReconciliationRow> reconciliationMap = findMap(allIds, reconciliations::findAllById, OperationReconciliationRow::operationId);

        List<AttachmentId> attachmentIds = new ArrayList<>(rows.size() * 4);
        for (OperationRow row : rows) {
            String id = row.id();
            switch (row.kind()) {
                case COMMAND -> {
                    OperationCommandRow c = requireChild(cmdMap.get(id));
                    addAttachmentId(attachmentIds, c.commandTextAttachmentId());
                    addAttachmentId(attachmentIds, c.callerContextAttachmentId());
                    addAttachmentId(attachmentIds, c.displayContextAttachmentId());
                }
                case SOURCE -> {
                    OperationSourceRow s = requireChild(srcMap.get(id));
                    addAttachmentId(attachmentIds, s.launcherCommandAttachmentId());
                    addAttachmentId(attachmentIds, s.argvJsonAttachmentId());
                    addAttachmentId(attachmentIds, s.callerContextAttachmentId());
                    addAttachmentId(attachmentIds, s.displayContextAttachmentId());
                }
                case UPLOAD -> requireChild(upMap.get(id));
                case DOWNLOAD -> {
                    OperationDownloadRow d = requireChild(dlMap.get(id));
                    addAttachmentId(attachmentIds, d.callerContextAttachmentId());
                    addAttachmentId(attachmentIds, d.displayContextAttachmentId());
                }
            }
            OperationResultRow res = resultMap.get(id);
            if (res != null) {
                addAttachmentId(attachmentIds, res.resultTextsAttachmentId());
            }
        }
        Map<AttachmentId, AttachmentMetadata> metadata = attachments.findMetadata(attachmentIds);
        List<LoadedOperation> loaded = new ArrayList<>(rows.size());
        for (OperationRow row : rows) {
            String id = row.id();
            loaded.add(new LoadedOperation(
                row,
                cmdMap.get(id),
                srcMap.get(id),
                upMap.get(id),
                dlMap.get(id),
                decisionMap.get(id),
                resultMap.get(id),
                reconciliationMap.get(id),
                metadata
            ));
        }
        return loaded;
    }

    private static <T> T requireChild(T value) {
        if (value == null) {
            throw brokenRecord();
        }
        return value;
    }

    private static <T> Map<String, T> findMap(List<String> ids, Function<List<String>, Iterable<T>> fetcher, Function<T, String> keyFn) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<String, T> map = new HashMap<>(ids.size() * 2);
        for (int start = 0; start < ids.size(); start += BATCH_CHUNK_SIZE) {
            List<String> slice = ids.subList(start, Math.min(start + BATCH_CHUNK_SIZE, ids.size()));
            for (T item : fetcher.apply(slice)) {
                map.put(keyFn.apply(item), item);
            }
        }
        return map;
    }

    /** Advances a queued operation to {@code STARTING} in SQL only without hydrating encrypted body attachments. */
    OperationRow persistClaim(OperationRow before, Instant effective, long expectedVersion) {
        if (before.state() != OperationState.QUEUED) {
            throw new IllegalStateException("Operation " + before.id() + " cannot claim from state " + before.state());
        }
        long nextVersion = expectedVersion + 1;
        if (operations.bumpVersion(before.id(), expectedVersion, nextVersion) != 1) {
            throw new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT);
        }
        OperationRow updated = new OperationRow(
            before.id(), before.requestKey(), before.ownerId(), before.targetId(), before.targetRevision(),
            before.kind(), OperationState.STARTING, nextVersion, before.approvalMode(), before.profile(),
            before.inputDigest(), before.contractDigest(), before.conflictKey(), before.readySequence(),
            before.createdAt(), effective, before.expiresAt(), before.readyAt(), effective,
            before.finishedAt(), before.cancellationRequestedAt(), before.outcomeCertainty(),
            before.reconciliation(), before.recoveryReason(), before.auditFailure()
        );
        aggregates.update(updated);
        aggregates.insert(new OperationEventRow(before.id(), nextVersion, OperationState.STARTING, effective));
        return updated;
    }

    /** Decrypts and verifies all body attachments (fail-closed) outside any DB transaction. */
    Operation hydrate(LoadedOperation raw) {
        return hydrate(raw, false);
    }

    /** Decrypts body attachments for read-only history views, masking any unreadable body per row without failing the whole page. */
    Operation hydrateForHistory(LoadedOperation raw) {
        return hydrate(raw, true);
    }

    /** Convenience strict load combining {@link #fetchRaw} and {@link #hydrate}. */
    Operation load(OperationRow row) {
        return hydrate(fetchRaw(row), false);
    }

    /** Convenience history load combining {@link #fetchRaw} and {@link #hydrateForHistory}. */
    Operation loadForHistory(OperationRow row) {
        return hydrate(fetchRaw(row), true);
    }

    private Operation hydrate(LoadedOperation raw, boolean maskUnreadable) {
        OperationRow row = raw.row();
        OperationInput input = switch (row.kind()) {
            case COMMAND -> {
                OperationCommandRow c = raw.command();
                String cmd = readBody(c.commandTextAttachmentId(), AttachmentRole.COMMAND_TEXT, raw.metadata(), maskUnreadable, MASKED_BODY);
                String caller = readBody(c.callerContextAttachmentId(), AttachmentRole.CALLER_CONTEXT, raw.metadata(), maskUnreadable, MASKED_BODY);
                String display = readBody(c.displayContextAttachmentId(), AttachmentRole.DISPLAY_CONTEXT, raw.metadata(), maskUnreadable, MASKED_BODY);
                yield mapper.commandInput(cmd, caller, display);
            }
            case SOURCE -> {
                OperationSourceRow s = raw.source();
                String launcher = readBody(s.launcherCommandAttachmentId(), AttachmentRole.LAUNCHER_COMMAND, raw.metadata(), maskUnreadable, MASKED_BODY);
                String argv = readBody(s.argvJsonAttachmentId(), AttachmentRole.ARGV_JSON, raw.metadata(), maskUnreadable, MASKED_ARGV_JSON);
                String caller = readBody(s.callerContextAttachmentId(), AttachmentRole.CALLER_CONTEXT, raw.metadata(), maskUnreadable, MASKED_BODY);
                String display = readBody(s.displayContextAttachmentId(), AttachmentRole.DISPLAY_CONTEXT, raw.metadata(), maskUnreadable, MASKED_BODY);
                yield mapper.sourceInput(s, launcher, argv, caller, display);
            }
            case UPLOAD -> mapper.uploadInput(raw.upload());
            case DOWNLOAD -> {
                OperationDownloadRow d = raw.download();
                String caller = readBody(d.callerContextAttachmentId(), AttachmentRole.CALLER_CONTEXT, raw.metadata(), maskUnreadable, MASKED_BODY);
                String display = readBody(d.displayContextAttachmentId(), AttachmentRole.DISPLAY_CONTEXT, raw.metadata(), maskUnreadable, MASKED_BODY);
                yield mapper.downloadInput(d, caller, display);
            }
        };
        DecisionRecord decision = raw.decision() == null ? new DecisionRecord.NoDecision() : mapper.decision(raw.decision());
        RecordedResult result = raw.result() == null ? new RecordedResult.NoResult() : readResult(raw.result(), raw.metadata(), maskUnreadable);
        return Operation.restore(mapper.snapshot(row, input, decision, result, raw.reconciliation()));
    }

    private RecordedResult readResult(OperationResultRow row, Map<AttachmentId, AttachmentMetadata> metadata, boolean maskUnreadable) {
        if (row.resultKind() == OperationResultRow.ResultKind.REFUSED) {
            return mapper.result(row, List.of());
        }
        String rawJson = readBody(row.resultTextsAttachmentId(), AttachmentRole.RESULT_TEXTS, metadata, maskUnreadable, null);
        if (rawJson == null) {
            return mapper.result(row, MASKED_RESULT_TEXTS);
        }
        List<String> parsedTexts;
        try {
            parsedTexts = mapper.parseResultTexts(rawJson);
        } catch (JacksonException e) {
            if (maskUnreadable) {
                LOG.warn("History read masked malformed RESULT_TEXTS JSON for attachment {}", row.resultTextsAttachmentId(), e);
                return mapper.result(row, MASKED_RESULT_TEXTS);
            }
            throw new AttachmentUnreadableException(new AttachmentId(row.resultTextsAttachmentId()), AttachmentRole.RESULT_TEXTS,
                AttachmentUnreadableException.Reason.CORRUPTED_ENVELOPE, "Result texts JSON could not be parsed", e);
        }
        if (parsedTexts == null) {
            if (maskUnreadable) {
                LOG.warn("History read masked null RESULT_TEXTS JSON for attachment {}", row.resultTextsAttachmentId());
                return mapper.result(row, MASKED_RESULT_TEXTS);
            }
            throw new AttachmentUnreadableException(new AttachmentId(row.resultTextsAttachmentId()), AttachmentRole.RESULT_TEXTS,
                AttachmentUnreadableException.Reason.CORRUPTED_ENVELOPE, "Result texts JSON decoded to null");
        }
        return mapper.result(row, parsedTexts);
    }

    private String readBody(String rawId, AttachmentRole role, Map<AttachmentId, AttachmentMetadata> metadata, boolean maskUnreadable, String maskedFallback) {
        AttachmentId id = new AttachmentId(rawId);
        AttachmentMetadata meta = metadata.get(id);
        if (meta == null) {
            if (maskUnreadable) {
                LOG.warn("History read masked attachment {} ({}): metadata row is missing", id.value(), role);
                return maskedFallback;
            }
            throw new AttachmentUnreadableException(id, role, AttachmentUnreadableException.Reason.MISSING_METADATA,
                "Attachment metadata row is missing: " + id.value());
        }
        try {
            return attachments.readUtf8(meta, role);
        } catch (AttachmentUnreadableException e) {
            if (maskUnreadable) {
                LOG.warn("History read masked unreadable attachment {} ({}): {}", id.value(), role, e.reason(), e);
                return maskedFallback;
            }
            throw e;
        }
    }

    private static void addAttachmentId(List<AttachmentId> target, String rawId) {
        if (rawId != null) {
            target.add(new AttachmentId(rawId));
        }
    }

    PreparedOperationAttachments prepareInput(OperationInput input) {
        return preparer.prepareInput(input);
    }

    PreparedOperationAttachments prepareResult(RecordedResult result) {
        return preparer.prepareResult(result);
    }

    void discardPrepared(PreparedOperationAttachments prepared) {
        preparer.discard(prepared);
    }

    /**
     * Inserts a new operation in the state its admission decided. When {@code supplied} is non-null (service-layer path), zero file or crypto I/O runs here; when
     * {@code supplied} is null (direct store-slice tests), attachments are prepared on the spot and discarded if the insert throws.
     */
    void insertNew(Operation operation, Long readySequence, PreparedOperationAttachments supplied) {
        OperationSnapshot s = operation.snapshot();
        boolean queued = s.state() == OperationState.QUEUED;
        boolean hasReadySequence = readySequence != null;
        if (queued != hasReadySequence) {
            throw new IllegalArgumentException("A queued operation takes a place in the ready order and no other does");
        }
        boolean preparedLocally = supplied == null;
        PreparedOperationAttachments prepared = preparedLocally ? preparer.prepareInput(s.input()) : supplied;
        try {
            for (PreparedAttachment attachment : prepared.all()) {
                attachments.recordMetadata(attachment.metadata());
            }
            prepared.markConsumed();
            aggregates.insert(mapper.operationRow(s, readySequence, queued ? s.updatedAt() : null, null));
            switch (s.input()) {
                case CommandInput _ -> aggregates.insert(mapper.commandRow(s.id(), prepared));
                case SourceInput source -> aggregates.insert(mapper.sourceRow(s.id(), source, prepared));
                case UploadInput upload -> aggregates.insert(mapper.uploadRow(s.id(), upload));
                case DownloadInput download -> aggregates.insert(mapper.downloadRow(s.id(), download, prepared));
            }
            writeDecision(s);
            aggregates.insert(new OperationEventRow(s.id().value(), s.version(), s.state(), s.updatedAt()));
        } catch (RuntimeException e) {
            if (preparedLocally) {
                preparer.discard(prepared);
            }
            throw e;
        }
    }

    Operation persist(OperationRow before, Operation next, long expectedVersion) {
        return persist(before, next, expectedVersion, null, null);
    }

    Operation persist(OperationRow before, Operation next, long expectedVersion, Long place, PreparedOperationAttachments supplied) {
        OperationSnapshot s = next.snapshot();
        if (s.version() != expectedVersion + 1) {
            throw new IllegalArgumentException("The next version must be " + (expectedVersion + 1) + " but is " + s.version());
        }
        if (operations.bumpVersion(before.id(), expectedVersion, s.version()) != 1) {
            throw new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT);
        }
        Long readySequence = before.readySequence();
        Instant readyAt = before.readyAt();
        Instant startedAt = before.startedAt();
        switch (s.state()) {
            case QUEUED -> {
                readySequence = place != null ? place : operations.maxReadySequence() + 1;
                readyAt = s.updatedAt();
            }
            case STARTING -> startedAt = s.updatedAt();
            case PENDING, RUNNING, TERMINATING, COMPLETED, FAILED, CANCELLED, DENIED, EXPIRED, UNKNOWN -> {
                // The ready position and the start belong to the transitions into QUEUED and STARTING only.
            }
        }
        aggregates.update(mapper.operationRow(s, readySequence, readyAt, startedAt));
        writeDecision(s);
        writeResult(s, supplied);
        writeReconciliation(s);
        aggregates.insert(new OperationEventRow(s.id().value(), s.version(), s.state(), s.updatedAt()));
        if (before.state().isActive() && !s.state().isActive()) {
            slots.deleteByOperation(before.id());
        }
        if (s.state().isFinal()) {
            fences.deleteByOperation(before.id());
        }
        return next;
    }

    private void writeDecision(OperationSnapshot s) {
        if (!(s.decision() instanceof DecisionRecord.Decided decided)) {
            return;
        }
        OperationDecisionRow row = mapper.decisionRow(s.id(), decided);
        Optional<OperationDecisionRow> stored = decisions.findById(s.id().value());
        if (stored.isPresent()) {
            if (stored.orElseThrow().equals(row)) {
                return;
            }
            throw brokenRecord();
        }
        aggregates.insert(row);
    }

    private void writeResult(OperationSnapshot s, PreparedOperationAttachments supplied) {
        if (!(s.settlement() instanceof Settlement.Settled settled)) {
            return;
        }
        Function<AttachmentId, OperationResultRow> rowFactory = switch (settled.result()) {
            case RecordedResult.NoResult ignored -> null;
            case RecordedResult.Executed executed -> id -> mapper.resultRow(s.id(), executed, id);
            case RecordedResult.Refused refused -> id -> mapper.resultRow(s.id(), refused, id);
        };
        if (rowFactory == null) {
            return;
        }
        Optional<OperationResultRow> stored = results.findById(s.id().value());
        AttachmentId attachmentId;
        PreparedOperationAttachments locallyPrepared = null;
        if (stored.isPresent()) {
            // Operation results are write-once (reconciliation / audit-failure updates keep the existing result_texts attachment untouched).
            attachmentId = new AttachmentId(stored.orElseThrow().resultTextsAttachmentId());
        } else {
            PreparedOperationAttachments source;
            if (supplied != null && supplied.has(AttachmentRole.RESULT_TEXTS)) {
                source = supplied;
            } else {
                locallyPrepared = preparer.prepareResult(settled.result());
                source = locallyPrepared;
            }
            PreparedAttachment prepared = source.require(AttachmentRole.RESULT_TEXTS);
            try {
                attachments.recordMetadata(prepared.metadata());
                source.markConsumed();
                attachmentId = prepared.metadata().id();
            } catch (RuntimeException e) {
                if (locallyPrepared != null) {
                    preparer.discard(locallyPrepared);
                }
                throw e;
            }
        }
        OperationResultRow row = rowFactory.apply(attachmentId);
        // The timeline of the execution is written after the outcome (ExecutionTimelineStore) and is not part of it: a result stored again keeps the instants it has.
        OperationResultRow candidate = stored.map(old -> row.withTimeline(old.execConnectedAt(), old.execDispatchedAt(), old.execClosedAt())).orElse(row);
        if (stored.isPresent()) {
            if (stored.orElseThrow().equals(candidate)) {
                return;
            }
            throw brokenRecord();
        }
        try {
            aggregates.insert(candidate);
        } catch (RuntimeException e) {
            if (locallyPrepared != null) {
                preparer.discard(locallyPrepared);
            }
            throw e;
        }
    }

    private void writeReconciliation(OperationSnapshot s) {
        ReconciledAs reconciled = s.reconciledAs();
        if (reconciled == null) {
            return;
        }
        OperationReconciliationRow row = mapper.reconciliationRow(s.id(), reconciled);
        Optional<OperationReconciliationRow> stored = reconciliations.findById(s.id().value());
        if (stored.isPresent()) {
            if (stored.orElseThrow().equals(row)) {
                return;
            }
            throw brokenRecord();
        }
        aggregates.insert(row);
    }

    private static RequestRefusedException brokenRecord() {
        return new RequestRefusedException(OperationErrorCode.INVALID_OPERATION_RECORD);
    }
}
