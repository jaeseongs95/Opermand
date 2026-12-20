package io.github.jaeseongs95.opermand.store.output;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;

import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.attachment.ChunkedAeadCodec;
import io.github.jaeseongs95.opermand.store.storage.StorageBudgetRowRepository;

/** Explicit bean registrations for command output storage adapters. */
@Configuration(proxyBeanMethods = false)
@Import(OutputConfiguration.class)
public class OutputStoreConfiguration {

    @Bean
    public OutputMapper outputMapper() {
        return new OutputMapper();
    }

    @Bean
    public OutputFiles outputFiles(StorageRoots roots, PrivateStorages storages) {
        return new OutputFiles(roots, storages);
    }

    @Bean
    public FileOutputPayloadStore fileOutputPayloadStore(
        OutputFiles files,
        Digester digester,
        OutputLimits limits,
        ChunkedAeadCodec codec
    ) {
        return new FileOutputPayloadStore(files, digester, limits, codec);
    }

    @Bean
    public JdbcOutputManifestStore jdbcOutputManifestStore(
        CommandOutputRowRepository outputs,
        CommandOutputFormatRowRepository formats,
        CommandOutputPageRowRepository pages,
        StorageBudgetRowRepository budgets,
        JdbcAggregateOperations aggregates,
        OutputMapper mapper,
        OperationIdGenerator ids,
        OutputLimits limits,
        Clock clock
    ) {
        return new JdbcOutputManifestStore(outputs, formats, pages, budgets, aggregates, mapper, ids, limits, clock);
    }

    @Bean
    public OutputStartupCheck outputStartupCheck(OutputManifestStore manifests, OutputPayloadStore payloads) {
        return new OutputStartupCheck(manifests, payloads);
    }
}
