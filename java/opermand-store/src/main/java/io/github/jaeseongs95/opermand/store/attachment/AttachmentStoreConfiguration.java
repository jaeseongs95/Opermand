package io.github.jaeseongs95.opermand.store.attachment;

import java.security.SecureRandom;
import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;

import io.github.jaeseongs95.opermand.app.attachment.AttachmentLimits;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.store.StorageRoots;

/** Explicit bean registrations for encrypted attachment storage and AEAD helpers. */
@Configuration(proxyBeanMethods = false)
public class AttachmentStoreConfiguration {

    @Bean
    public AttachmentFiles attachmentFiles(StorageRoots roots, PrivateStorages storages, SecureRandom random) {
        return new AttachmentFiles(roots, storages, random);
    }

    @Bean
    public AttachmentKeyring attachmentKeyring(
        StorageRoots roots,
        PrivateStorages storages,
        SecureRandom random,
        Clock clock,
        ObjectProvider<AttachmentKeyLocation> overrideLocation
    ) {
        return new AttachmentKeyring(roots, storages, random, clock, overrideLocation);
    }

    @Bean
    public Pat1Envelope pat1Envelope(AttachmentKeyring keyring, SecureRandom random) {
        return new Pat1Envelope(keyring, random);
    }

    @Bean
    public ChunkedAeadCodec chunkedAeadCodec(AttachmentKeyring keyring, SecureRandom random) {
        return new ChunkedAeadCodec(keyring, random);
    }

    @Bean
    public JdbcAttachmentStore jdbcAttachmentStore(
        AttachmentRowRepository rows,
        JdbcAggregateOperations aggregates,
        AttachmentFiles files,
        Pat1Envelope envelope,
        AttachmentIdGenerator ids,
        Digester digester,
        Clock clock,
        ObjectProvider<AttachmentLimits> limits
    ) {
        return new JdbcAttachmentStore(rows, aggregates, files, envelope, ids, digester, clock, limits);
    }
}
