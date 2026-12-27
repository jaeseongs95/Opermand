package io.github.jaeseongs95.opermand.store.journal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.domain.attachment.AttachmentIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.TestStorage;
import tools.jackson.databind.json.JsonMapper;

/** The helper beans the journal and attachment adapters need, with a fixed {@link Clock} so that every time in a test is a value the test chose. */
@TestConfiguration(proxyBeanMethods = false)
class JournalTestBeans {

    static final Instant NOW = Instant.parse("2026-11-12T00:00:00Z");

    @Bean
    Clock clock() {
        return Clock.fixed(NOW, ZoneOffset.UTC);
    }

    @Bean
    SecureRandom secureRandom() {
        return new SecureRandom();
    }

    @Bean
    Digester digester() {
        return new Sha256Digester();
    }

    @Bean
    OperationIdGenerator operationIdGenerator(SecureRandom random) {
        return new OperationIdGenerator(random);
    }

    @Bean
    AttachmentIdGenerator attachmentIdGenerator(SecureRandom random) {
        return new AttachmentIdGenerator(random);
    }

    @Bean
    JsonMapper jsonMapper() {
        return JsonMapper.builder().build();
    }

    @Bean
    PrivateStorages privateStorages() {
        return TestStorage.rules();
    }

    @Bean
    TempRoot tempRoot() throws IOException {
        return new TempRoot(Files.createTempDirectory("portal-journal-test"));
    }

    @Bean
    StorageRoots storageRoots(TempRoot tempRoot) {
        return new StorageRoots(tempRoot.root.resolve("artifacts"), tempRoot.root.resolve("outputs"));
    }

    static final class TempRoot implements org.springframework.beans.factory.DisposableBean {
        private final Path root;

        TempRoot(Path root) {
            this.root = root;
        }

        @Override
        public void destroy() throws IOException {
            org.springframework.util.FileSystemUtils.deleteRecursively(root);
        }
    }
}
