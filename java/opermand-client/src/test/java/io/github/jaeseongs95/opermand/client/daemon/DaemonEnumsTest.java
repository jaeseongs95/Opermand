package io.github.jaeseongs95.opermand.client.daemon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.client.watch.BatchWatchItemStatus;
import io.github.jaeseongs95.opermand.client.watch.OperationObserver;
import io.github.jaeseongs95.opermand.client.watch.WakeOutcome;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class DaemonEnumsTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3903")
    @Test
    @DisplayName("WakeState round-trips wire values, enforces reportability, and maps bi-directionally with WakeOutcome")
    void wakeStateRoundTripsAndMappings() {
        assertThat(WakeState.values()).containsExactly(
            WakeState.PENDING,
            WakeState.DISPATCHING,
            WakeState.REQUESTED,
            WakeState.DEFERRED,
            WakeState.UNAVAILABLE,
            WakeState.FAILED
        );
        for (WakeState state : WakeState.values()) {
            assertThat(WakeState.fromWireValue(state.wireValue())).contains(state);
        }
        assertThat(WakeState.fromWireValue(null)).isEmpty();
        assertThat(WakeState.fromWireValue("")).isEmpty();
        assertThat(WakeState.fromWireValue("pending")).isEmpty();
        assertThat(WakeState.fromWireValue("BOGUS")).isEmpty();

        assertThat(WakeState.PENDING.isReportable()).isFalse();
        assertThat(WakeState.DISPATCHING.isReportable()).isFalse();
        assertThat(WakeState.REQUESTED.isReportable()).isTrue();
        assertThat(WakeState.DEFERRED.isReportable()).isTrue();
        assertThat(WakeState.UNAVAILABLE.isReportable()).isTrue();
        assertThat(WakeState.FAILED.isReportable()).isTrue();

        for (WakeState reportable : new WakeState[]{WakeState.REQUESTED, WakeState.DEFERRED, WakeState.UNAVAILABLE, WakeState.FAILED}) {
            assertThat(WakeState.requireReportableWireValue(reportable.wireValue())).isEqualTo(reportable);
        }
        assertThatThrownBy(() -> WakeState.requireReportableWireValue("PENDING"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unsupported wakeState");
        assertThatThrownBy(() -> WakeState.requireReportableWireValue("DISPATCHING"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unsupported wakeState");
        assertThatThrownBy(() -> WakeState.requireReportableWireValue("BOGUS"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unsupported wakeState");
        assertThatThrownBy(() -> WakeState.requireReportableWireValue(null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unsupported wakeState");

        assertThat(WakeState.REQUESTED.toWakeOutcome()).isEqualTo(WakeOutcome.REQUESTED);
        assertThat(WakeState.DEFERRED.toWakeOutcome()).isEqualTo(WakeOutcome.DEFERRED);
        assertThat(WakeState.UNAVAILABLE.toWakeOutcome()).isEqualTo(WakeOutcome.UNAVAILABLE);
        assertThat(WakeState.PENDING.toWakeOutcome()).isEqualTo(WakeOutcome.UNKNOWN);
        assertThat(WakeState.DISPATCHING.toWakeOutcome()).isEqualTo(WakeOutcome.UNKNOWN);
        assertThat(WakeState.FAILED.toWakeOutcome()).isEqualTo(WakeOutcome.UNKNOWN);

        assertThat(WakeState.fromDispatchOutcome(WakeOutcome.REQUESTED)).isEqualTo(WakeState.REQUESTED);
        assertThat(WakeState.fromDispatchOutcome(WakeOutcome.DEFERRED)).isEqualTo(WakeState.DEFERRED);
        assertThat(WakeState.fromDispatchOutcome(WakeOutcome.UNAVAILABLE)).isEqualTo(WakeState.UNAVAILABLE);
        assertThat(WakeState.fromDispatchOutcome(WakeOutcome.UNKNOWN)).isEqualTo(WakeState.FAILED);
        assertThatThrownBy(() -> WakeState.fromDispatchOutcome(null))
            .isInstanceOf(NullPointerException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3904")
    @Test
    @DisplayName("WatchState round-trips all wire values and rejects invalid values")
    void watchStateRoundTripsAndValidates() {
        assertThat(WatchState.values()).containsExactly(
            WatchState.ACTIVE,
            WatchState.EXPIRED,
            WatchState.ABANDONED,
            WatchState.TERMINAL_RECORDED
        );
        for (WatchState state : WatchState.values()) {
            assertThat(WatchState.fromWireValue(state.wireValue())).contains(state);
            assertThat(WatchState.requireWireValue(state.wireValue())).isEqualTo(state);
        }
        assertThat(WatchState.fromWireValue(null)).isEmpty();
        assertThat(WatchState.fromWireValue("")).isEmpty();
        assertThat(WatchState.fromWireValue("active")).isEmpty();
        assertThat(WatchState.fromWireValue("UNKNOWN")).isEmpty();

        assertThatThrownBy(() -> WatchState.requireWireValue("UNKNOWN"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unsupported watch status: UNKNOWN");
        assertThatThrownBy(() -> WatchState.requireWireValue(null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unsupported watch status: null");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3905")
    @Test
    @DisplayName("DaemonIpcCommand round-trips all 11 wire values and rejects unknown or null commands")
    void daemonIpcCommandRoundTripsAndValidates() {
        assertThat(DaemonIpcCommand.values()).containsExactly(
            DaemonIpcCommand.STATUS,
            DaemonIpcCommand.REGISTER_WATCH,
            DaemonIpcCommand.LIST_PENDING,
            DaemonIpcCommand.WAIT_NEXT,
            DaemonIpcCommand.HAS_ACTIVE_WATCHES,
            DaemonIpcCommand.ACK,
            DaemonIpcCommand.CLAIM_WAKE,
            DaemonIpcCommand.RELEASE_WAKE,
            DaemonIpcCommand.REPORT_WAKE,
            DaemonIpcCommand.SIDECAR_HEARTBEAT,
            DaemonIpcCommand.SHUTDOWN
        );
        for (DaemonIpcCommand cmd : DaemonIpcCommand.values()) {
            assertThat(DaemonIpcCommand.fromWireValue(cmd.wireValue())).contains(cmd);
            assertThat(DaemonIpcCommand.requireWireValue(cmd.wireValue())).isEqualTo(cmd);
        }
        assertThat(DaemonIpcCommand.STATUS.wireValue()).isEqualTo("status");
        assertThat(DaemonIpcCommand.REGISTER_WATCH.wireValue()).isEqualTo("register_watch");
        assertThat(DaemonIpcCommand.LIST_PENDING.wireValue()).isEqualTo("list_pending");
        assertThat(DaemonIpcCommand.WAIT_NEXT.wireValue()).isEqualTo("wait_next");
        assertThat(DaemonIpcCommand.HAS_ACTIVE_WATCHES.wireValue()).isEqualTo("has_active_watches");
        assertThat(DaemonIpcCommand.ACK.wireValue()).isEqualTo("ack");
        assertThat(DaemonIpcCommand.CLAIM_WAKE.wireValue()).isEqualTo("claim_wake");
        assertThat(DaemonIpcCommand.RELEASE_WAKE.wireValue()).isEqualTo("release_wake");
        assertThat(DaemonIpcCommand.REPORT_WAKE.wireValue()).isEqualTo("report_wake");
        assertThat(DaemonIpcCommand.SIDECAR_HEARTBEAT.wireValue()).isEqualTo("sidecar_heartbeat");
        assertThat(DaemonIpcCommand.SHUTDOWN.wireValue()).isEqualTo("shutdown");

        assertThat(DaemonIpcCommand.fromWireValue(null)).isEmpty();
        assertThat(DaemonIpcCommand.fromWireValue("")).isEmpty();
        assertThat(DaemonIpcCommand.fromWireValue("STATUS")).isEmpty();
        assertThat(DaemonIpcCommand.fromWireValue("unknown_cmd")).isEmpty();

        assertThatThrownBy(() -> DaemonIpcCommand.requireWireValue("unknown_cmd"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unknown IPC command: unknown_cmd");
        assertThatThrownBy(() -> DaemonIpcCommand.requireWireValue(null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unknown IPC command: null");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3906")
    @Test
    @DisplayName("DaemonIpcTransport, DaemonWalOp, and BatchWatchItemStatus round-trip wire values and reject unknown inputs")
    void closedSetEnumsRoundTripAndRejectUnknownValues() {
        assertThat(DaemonIpcTransport.values()).containsExactly(
            DaemonIpcTransport.UNIX,
            DaemonIpcTransport.LOOPBACK
        );
        for (DaemonIpcTransport transport : DaemonIpcTransport.values()) {
            assertThat(DaemonIpcTransport.fromWireValue(transport.wireValue())).contains(transport);
        }
        assertThat(DaemonIpcTransport.fromWireValue(null)).isEmpty();
        assertThat(DaemonIpcTransport.fromWireValue("")).isEmpty();
        assertThat(DaemonIpcTransport.fromWireValue("tcp")).isEmpty();

        assertThat(DaemonWalOp.values()).containsExactly(
            DaemonWalOp.UPSERT_WATCH,
            DaemonWalOp.UPSERT_NOTICE
        );
        for (DaemonWalOp op : DaemonWalOp.values()) {
            assertThat(DaemonWalOp.fromWireValue(op.wireValue())).contains(op);
        }
        assertThat(DaemonWalOp.fromWireValue(null)).isEmpty();
        assertThat(DaemonWalOp.fromWireValue("")).isEmpty();
        assertThat(DaemonWalOp.fromWireValue("DELETE_ALL")).isEmpty();

        assertThat(BatchWatchItemStatus.values()).containsExactly(
            BatchWatchItemStatus.CHANGED,
            BatchWatchItemStatus.UNCHANGED,
            BatchWatchItemStatus.UNKNOWN
        );
        for (BatchWatchItemStatus status : BatchWatchItemStatus.values()) {
            assertThat(BatchWatchItemStatus.fromWireValue(status.wireValue())).contains(status);
            assertThat(BatchWatchItemStatus.fromWireValueOrUnknown(status.wireValue())).isEqualTo(status);
        }
        assertThat(BatchWatchItemStatus.fromWireValue(null)).isEmpty();
        assertThat(BatchWatchItemStatus.fromWireValue("")).isEmpty();
        assertThat(BatchWatchItemStatus.fromWireValue("NOT_FOUND")).isEmpty();
        assertThat(BatchWatchItemStatus.fromWireValueOrUnknown(null)).isEqualTo(BatchWatchItemStatus.UNKNOWN);
        assertThat(BatchWatchItemStatus.fromWireValueOrUnknown("NOT_FOUND")).isEqualTo(BatchWatchItemStatus.UNKNOWN);

        var defaulted = new OperationObserver.BatchWatchItemResult("a".repeat(48), null, null, 1L, null);
        assertThat(defaulted.status()).isEqualTo(BatchWatchItemStatus.UNKNOWN);
    }
}
