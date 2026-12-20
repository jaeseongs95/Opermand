package io.github.jaeseongs95.opermand.store.journal;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.app.attachment.AttachmentStore;
import io.github.jaeseongs95.opermand.app.attachment.OperationAttachmentPreparer;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import tools.jackson.databind.json.JsonMapper;

/** Explicit bean registrations for writable journal storage adapters while keeping internal helpers package-private. */
@Configuration(proxyBeanMethods = false)
@Import(JournalReadOnlyConfiguration.class)
public class JournalStoreConfiguration {

    @Bean
    OperationMapper operationMapper(JsonMapper mapper) {
        return new OperationMapper(mapper);
    }

    @Bean
    OperationStorage operationStorage(
        OperationRowRepository operations,
        OperationEventRowRepository events,
        OperationCommandRowRepository commands,
        OperationSourceRowRepository sources,
        OperationUploadRowRepository uploads,
        OperationDownloadRowRepository downloads,
        OperationDecisionRowRepository decisions,
        OperationResultRowRepository results,
        OperationReconciliationRowRepository reconciliations,
        OperationSlotRowRepository slots,
        OperationFenceRowRepository fences,
        JdbcAggregateOperations aggregates,
        OperationMapper mapper,
        AttachmentStore attachments,
        OperationAttachmentPreparer preparer
    ) {
        return new OperationStorage(
            operations, events, commands, sources, uploads, downloads, decisions,
            results, reconciliations, slots, fences, aggregates, mapper, attachments, preparer
        );
    }

    @Bean
    public JdbcOperationJournal jdbcOperationJournal(
        OperationRowRepository operations,
        OperationEventRowRepository events,
        OperationStorage storage,
        OperationIdGenerator ids,
        Clock clock
    ) {
        return new JdbcOperationJournal(operations, events, storage, ids, clock);
    }

    @Bean
    public JdbcClaimStore jdbcClaimStore(
        OperationRowRepository operations,
        OperationSlotRowRepository slots,
        OperationStorage storage,
        JdbcAggregateOperations aggregates,
        Digester digester
    ) {
        return new JdbcClaimStore(operations, slots, storage, aggregates, digester);
    }

    @Bean
    public JdbcExecutionTimelineStore jdbcExecutionTimelineStore(
        OperationResultRowRepository results,
        OperationExecutionTimelineRowRepository timelines
    ) {
        return new JdbcExecutionTimelineStore(results, timelines);
    }

    @Bean
    public JdbcHistoryQuery jdbcHistoryQuery(OperationRowRepository operations, OperationStorage storage) {
        return new JdbcHistoryQuery(operations, storage);
    }

    @Bean
    public JdbcOperationQueueView jdbcOperationQueueView(
        OperationRowRepository operations,
        OperationStorage storage,
        Digester digester,
        JdbcClient jdbc
    ) {
        return new JdbcOperationQueueView(operations, storage, digester, jdbc);
    }

    @Bean
    public JdbcRestartRecovery jdbcRestartRecovery(OperationRowRepository operations, OperationStorage storage) {
        return new JdbcRestartRecovery(operations, storage);
    }
}
