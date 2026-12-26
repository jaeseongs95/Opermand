package io.github.jaeseongs95.opermand.server.assembly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.jaeseongs95.opermand.app.capacity.CapacityService;
import io.github.jaeseongs95.opermand.app.capacity.CapacityState;
import io.github.jaeseongs95.opermand.app.journal.ClaimResult;
import io.github.jaeseongs95.opermand.app.journal.ClaimStore;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The runtime capacity override on the real stores: the first read stores the installation defaults, a change is one compare-and-set under the
 * revision the administrator saw, and no refusal changes the stored value. Lowering the limits below the work that runs or waits leaves that work as it is.
 */
@VeridgerKind("INT")
@AssemblyTest
class CapacityServiceTest {

    private static final AtomicInteger KEYS = new AtomicInteger();

    private final CapacityService service;
    private final OperationJournal journal;
    private final ClaimStore claims;
    private final MaintenanceStore maintenance;
    private final IntSupplier cpus;
    private final Digester digester;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    CapacityServiceTest(CapacityService service, OperationJournal journal, ClaimStore claims, MaintenanceStore maintenance, IntSupplier availableCpus, Digester digester,
                        JdbcTemplate jdbc, Clock clock) {
        this.service = service;
        this.journal = journal;
        this.claims = claims;
        this.maintenance = maintenance;
        this.cpus = availableCpus;
        this.digester = digester;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM runtime_capacity_target");
        jdbc.update("DELETE FROM runtime_capacity");
        jdbc.update("DELETE FROM maintenance_reservation");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1034")
    @Test
    @DisplayName("S3-UC-08: the first read stores the installation defaults (ten queued requests and one operation per CPU, and the limits of each configured target) at version 1")
    void theFirstReadStoresTheDefaults() {
        CapacityState state = service.current();

        assertThat(state.version()).isEqualTo(1L);
        assertThat(state.queueCapacity()).isEqualTo(new Capacity(cpus.getAsInt() * 10));
        assertThat(state.maxConcurrency()).isEqualTo(new Capacity(cpus.getAsInt()));
        assertThat(state.targets()).extracting(CapacityState.TargetCapacity::targetId).containsExactlyInAnyOrder(FakeTargets.LINUX_ID, FakeTargets.WINDOWS_ID);
        assertThat(service.current()).isEqualTo(state);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1035")
    @Test
    @DisplayName("lowering the limits to 1 and 1 while one operation runs and one waits changes no operation and advances @Version by 1")
    void loweringTheLimitsLeavesTheWorkAlone() {
        Operation running = running();
        Operation queued = queued();
        CapacityState stored = service.current();

        CapacityState next = service.update(stored.version(), new CapacityState(stored.version(), new Capacity(1), new Capacity(1), stored.targets()));

        assertThat(next.version()).isEqualTo(stored.version() + 1L);
        assertThat(next.queueCapacity()).isEqualTo(new Capacity(1));
        assertThat(next.maxConcurrency()).isEqualTo(new Capacity(1));
        assertThat(service.current()).isEqualTo(next);
        assertThat(journal.find(running.id()).orElseThrow().state()).isEqualTo(OperationState.RUNNING);
        assertThat(journal.find(queued.id()).orElseThrow().state()).isEqualTo(OperationState.QUEUED);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1036")
    @Test
    @DisplayName("a stale version, a target that appears twice and a target that is not configured are refused with their own codes, and the stored value is not changed by any of them")
    void aRefusedChangeLeavesTheStoredValueAlone() {
        CapacityState stored = service.current();
        TargetId unknown = new TargetId("not-configured");
        CapacityState.TargetCapacity own = new CapacityState.TargetCapacity(FakeTargets.LINUX_ID, new CapacityOverride.Inherited(), new CapacityOverride.Inherited());

        assertRefused(() -> service.update(stored.version() + 99L, stored), CapacityErrorCode.CAPACITY_REVISION_CONFLICT);
        assertRefused(() -> service.update(stored.version(), new CapacityState(stored.version(), new Capacity(1), new Capacity(1), List.of(own, own))),
            CapacityErrorCode.INVALID_CAPACITY_TARGETS);
        assertRefused(() -> service.update(stored.version(), new CapacityState(stored.version(), new Capacity(1), new Capacity(1), List.of(
            new CapacityState.TargetCapacity(unknown, new CapacityOverride.Inherited(), new CapacityOverride.Inherited())))), CapacityErrorCode.UNKNOWN_CAPACITY_TARGET);

        assertThat(service.current()).isEqualTo(stored);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1037")
    @Test
    @DisplayName("while a maintenance reservation holds the installation the limits cannot be changed (MAINTENANCE_ACTIVE) and the stored value stays; after the release the change goes through")
    void maintenanceRefusesAChange() {
        CapacityState stored = service.current();
        maintenance.reserve(clock.instant());
        try {
            assertRefused(() -> service.update(stored.version(), new CapacityState(stored.version(), new Capacity(1), new Capacity(1), stored.targets())),
                RequestErrorCode.MAINTENANCE_ACTIVE);
            assertThat(service.current()).isEqualTo(stored);
        } finally {
            maintenance.release();
        }

        CapacityState next = service.update(stored.version(), new CapacityState(stored.version(), new Capacity(1), new Capacity(1), stored.targets()));
        assertThat(next.version()).isEqualTo(stored.version() + 1L);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1038")
    @Test
    @DisplayName("a stale version on an uninitialized database is refused without persisting default row v1")
    void staleVersionOnUninitializedDbDoesNotPersistDefaults() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM runtime_capacity", Integer.class)).isZero();
        CapacityState proposed = new CapacityState(99L, new Capacity(2), new Capacity(2), List.of());

        assertRefused(() -> service.update(99L, proposed), CapacityErrorCode.CAPACITY_REVISION_CONFLICT);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM runtime_capacity", Integer.class)).isZero();
    }

    // ---- helpers ----

    private void assertRefused(Runnable call, io.github.jaeseongs95.opermand.domain.error.ErrorCode code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    private Operation queued() {
        RequestKey key = new RequestKey(String.format("capacity-request-%010d", KEYS.incrementAndGet()));
        NewOperation spec = NewOperation.of(digester, key, new OwnerId("owner"), FakeTargets.WINDOWS_ID, new FakeTargets(digester).windows().revision(),
            FakeTargets.LINUX_WRITE, new CommandInput(new CommandText("echo capacity"), new Utf8Text("caller"), new Utf8Text("display")), new ConflictKey.None(), new Deadline.None());
        Operation pending = journal.accept(spec, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L)).operation();
        return journal.save(pending.enqueue(new StartAuthority.Owner(), clock.instant()), pending.version());
    }

    private Operation running() {
        Operation queued = queued();
        ClaimResult claimed = claims.claim(queued.id(), queued.version(), ConcurrencyLimits.defaults(), clock.instant());
        assertThat(claimed).isInstanceOf(ClaimResult.Claimed.class);
        Operation starting = ((ClaimResult.Claimed) claimed).operation();
        return journal.save(starting.markRunning(clock.instant()), starting.version());
    }
}
