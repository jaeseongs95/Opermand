package io.github.jaeseongs95.opermand.store.output;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.output.OutputFormats;
import io.github.jaeseongs95.opermand.app.output.OutputId;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.output.OutputReservation;
import io.github.jaeseongs95.opermand.app.output.OutputState;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.store.H2LockWaits;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Two writers of one output at the same time, through the Spring-wired (transactional) store and each in its own committed transactions. The test is not wrapped in
 * a transaction, so it removes its rows itself. The version column decides: one writer wins and the other is refused, whichever of the two reads the row first.
 */
@VeridgerKind("INT")
@StoreTest
@Import({OutputWiringTest.OutputTestConfig.class, OutputWiringBeans.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@org.junit.jupiter.api.parallel.ResourceLock("store-db")
class OutputConcurrencyTest {

    private static final Instant T0 = Clock.fixed(Instant.parse("2026-11-12T00:00:00Z"), ZoneOffset.UTC).instant();

    private final JdbcOutputManifestStore manifests;
    private final OutputPayloadStore payloads;
    private final CommandOutputRowRepository rows;
    private final CommandOutputFormatRowRepository formats;
    private final OutputFixture fixture;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    OutputConcurrencyTest(JdbcOutputManifestStore manifests, OutputPayloadStore payloads, CommandOutputRowRepository rows, CommandOutputFormatRowRepository formats,
                          DataSource dataSource, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.manifests = manifests;
        this.payloads = payloads;
        this.rows = rows;
        this.formats = formats;
        this.fixture = new OutputFixture(dataSource);
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0747")
    @Test
    @DisplayName("S2-OUT-05: two writers that make the same pending output ready at once: the second blocks on the DB lock, then is refused, and the row is ready at version 2")
    void exactlyOneWriterWins() throws Exception {
        try {
            OutputReservation reservation = tx.execute(status -> manifests.reserve(fixture.unbound(), 1000, T0, payloads.usable()));
            OutputId id = ((OutputReservation.Reserved) reservation).id();
            OutputFormats finished = payloads.finish(id, "{}".getBytes(StandardCharsets.UTF_8), "text".getBytes(StandardCharsets.UTF_8));
            CountDownLatch holderReady = new CountDownLatch(1);
            CountDownLatch releaseHolder = new CountDownLatch(1);
            AtomicLong holderSession = new AtomicLong(-1L);

            try (ExecutorService writers = Executors.newFixedThreadPool(2)) {
                try {
                    Future<Boolean> first = writers.submit(() -> tx.execute(status -> {
                        manifests.markReady(id, finished, 6);
                        holderSession.set(H2LockWaits.currentSessionId(jdbc));
                        holderReady.countDown();
                        H2LockWaits.awaitRelease(releaseHolder);
                        return true;
                    }));
                    assertThat(holderReady.await(H2LockWaits.DEADLINE.toSeconds(), TimeUnit.SECONDS)).isTrue();

                    Future<Boolean> second = writers.submit(() -> {
                        try {
                            tx.execute(status -> manifests.markReady(id, finished, 6));
                            return true;
                        } catch (RequestRefusedException refused) {
                            assertThat(refused.code()).isIn(OperationErrorCode.OUTPUT_VERSION_CONFLICT, ExecutionErrorCode.OUTPUT_CAPTURE_FAILED);
                            return false;
                        }
                    });

                    H2LockWaits.awaitWaiting(jdbc, holderSession.get(), "command_output", 1, second);
                    releaseHolder.countDown();

                    List<Boolean> outcomes = List.of(
                        first.get(H2LockWaits.DEADLINE.toSeconds(), TimeUnit.SECONDS),
                        second.get(H2LockWaits.DEADLINE.toSeconds(), TimeUnit.SECONDS)
                    );
                    assertThat(outcomes).containsExactlyInAnyOrder(true, false);
                } finally {
                    releaseHolder.countDown();
                    writers.shutdownNow();
                }
            }

            CommandOutputRow row = rows.findById(id.value()).orElseThrow();
            assertThat(row.state()).isEqualTo(OutputState.READY);
            assertThat(row.version()).isEqualTo(2L);
            assertThat(formats.findByOutputId(id.value())).hasSize(2);
        } finally {
            fixture.clean();
        }
    }
}
