package io.github.jaeseongs95.opermand.store.artifact;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.QuarantineNotice;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.domain.id.ArtifactIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.attachment.ChunkedAeadCodec;
import io.github.jaeseongs95.opermand.store.storage.StorageBudgetRowRepository;

/** Explicit bean registrations for artifact storage adapters. */
@Configuration(proxyBeanMethods = false)
public class ArtifactStoreConfiguration {

    @Bean
    public ArtifactMapper artifactMapper() {
        return new ArtifactMapper();
    }

    @Bean
    public FileArtifactPayloadStore fileArtifactPayloadStore(StorageRoots roots, PrivateStorages storages, ChunkedAeadCodec codec) {
        return new FileArtifactPayloadStore(roots, storages, codec);
    }

    @Bean
    public JdbcArtifactRegistry jdbcArtifactRegistry(
        ArtifactRowRepository artifacts,
        ArtifactChunkRowRepository chunks,
        StagedActionRowRepository actions,
        StagedRemoveRowRepository stagedRemoves,
        StorageBudgetRowRepository budgets,
        JdbcAggregateOperations aggregates,
        ArtifactMapper mapper,
        RetainedPayloads retained,
        ArtifactIdGenerator ids,
        ArtifactLimits limits
    ) {
        return new JdbcArtifactRegistry(artifacts, chunks, actions, stagedRemoves, budgets, aggregates, mapper, retained, ids, limits);
    }

    @Bean
    public JdbcStagedRemoveStore jdbcStagedRemoveStore(StagedRemoveRowRepository rows) {
        return new JdbcStagedRemoveStore(rows);
    }

    @Bean
    public ArtifactStartupCheck artifactStartupCheck(
        ArtifactRegistry registry,
        ArtifactPayloadStore payloads,
        Digester digester,
        QuarantineNotice quarantine
    ) {
        return new ArtifactStartupCheck(registry, payloads, digester, quarantine);
    }
}
