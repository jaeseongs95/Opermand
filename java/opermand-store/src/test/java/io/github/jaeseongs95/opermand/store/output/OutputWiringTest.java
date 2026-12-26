package io.github.jaeseongs95.opermand.store.output;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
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

import io.github.jaeseongs95.opermand.app.output.OutputLookup;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.output.OutputReservation;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** The adapters as the product wires them: scanned stereotypes with constructor injection and the limits bean of {@link OutputConfiguration}. */
@VeridgerKind("INT")
@StoreTest
@Import({OutputWiringTest.OutputTestConfig.class, OutputWiringBeans.class})
class OutputWiringTest {

    @TestConfiguration(proxyBeanMethods = false)
    @Import(OutputConfiguration.class)
    static class OutputTestConfig {
        @Bean
        OutputFiles outputFiles(StorageRoots roots, PrivateStorages storages) {
            return new OutputFiles(roots, storages);
        }

        @Bean
        FileOutputPayloadStore fileOutputPayloadStore(OutputFiles files, Digester digester, OutputLimits limits, ChunkedAeadCodec codec) {
            return new FileOutputPayloadStore(files, digester, limits, codec);
        }

        @Bean
        JdbcOutputManifestStore jdbcOutputManifestStore(
            CommandOutputRowRepository outputs,
            CommandOutputFormatRowRepository formats,
            CommandOutputPageRowRepository pages,
            StorageBudgetRowRepository budgets,
            JdbcAggregateOperations aggregates,
            OperationIdGenerator ids,
            OutputLimits limits,
            Clock clock
        ) {
            return new JdbcOutputManifestStore(outputs, formats, pages, budgets, aggregates, new OutputMapper(), ids, limits, clock);
        }

        @Bean
        OutputStartupCheck outputStartupCheck(OutputManifestStore manifests, OutputPayloadStore payloads) {
            return new OutputStartupCheck(manifests, payloads);
        }
    }

    private static final Instant T0 = Clock.fixed(Instant.parse("2026-11-12T00:00:00Z"), ZoneOffset.UTC).instant();

    private final OutputManifestStore manifests;
    private final OutputPayloadStore payloads;
    private final OutputStartupCheck startup;
    private final OutputFixture fixture;

    OutputWiringTest(OutputManifestStore manifests, OutputPayloadStore payloads, OutputStartupCheck startup, DataSource dataSource) {
        this.manifests = manifests;
        this.payloads = payloads;
        this.startup = startup;
        this.fixture = new OutputFixture(dataSource);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0748")
    @Test
    @DisplayName("S2-OUT-06: the output adapters wire into one Spring context and work through the ports: reserve, find, start-up check")
    void theAdaptersWorkThroughThePorts() {
        OutputReservation reservation = manifests.reserve(fixture.unbound(), 100, T0, payloads.usable());

        assertThat(reservation).isInstanceOf(OutputReservation.Reserved.class);
        OutputReservation.Reserved reserved = (OutputReservation.Reserved) reservation;
        assertThat(manifests.find(reserved.id(), T0)).isInstanceOf(OutputLookup.Pending.class);
        assertThat(payloads.usable().usableBytes()).isPositive();

        startup.reconcile(T0);

        assertThat(manifests.find(reserved.id(), T0)).isInstanceOf(OutputLookup.Unavailable.class);
        assertThat(manifests.budget().count()).isEqualTo(1);
    }
}
