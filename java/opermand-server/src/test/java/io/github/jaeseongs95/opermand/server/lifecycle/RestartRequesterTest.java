package io.github.jaeseongs95.opermand.server.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class RestartRequesterTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4303")
    @Test
    @DisplayName("accepts restart when supervised and idle, invoking shutdown with exit code 75")
    void acceptsRestartWhenSupervisedAndIdle() {
        AtomicInteger exitCode = new AtomicInteger(-1);
        ExitCodeRestartRequester requester = new ExitCodeRestartRequester(
            new RestartGate(List.of()),
            SupervisorKind.SYSTEMD,
            exitCode::set
        );

        RestartOutcome outcome = requester.requestRestart(RestartReason.ENVIRONMENT_CHANGE);
        assertThat(outcome).isEqualTo(new RestartOutcome.Accepted(ExitCodeRestartRequester.RESTART_EXIT_STATUS, RestartReason.ENVIRONMENT_CHANGE));
        assertThat(exitCode.get()).isEqualTo(75);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4304")
    @Test
    @DisplayName("refuses restart when unsupervised (NO_SUPERVISOR) or when blockers are busy (BUSY)")
    void refusesWhenUnsupervisedOrBusy() {
        AtomicInteger exitCode = new AtomicInteger(-1);

        ExitCodeRestartRequester unsupervised = new ExitCodeRestartRequester(
            new RestartGate(List.of()),
            SupervisorKind.NONE,
            exitCode::set
        );
        assertThat(unsupervised.requestRestart(RestartReason.ADMIN_REQUEST))
            .isEqualTo(new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()));
        assertThat(exitCode.get()).isEqualTo(-1);

        RestartBlocker activeOp = new RestartBlocker() {
            @Override
            public String blockerName() {
                return "running-operations";
            }

            @Override
            public boolean isBusy() {
                return true;
            }
        };
        ExitCodeRestartRequester busy = new ExitCodeRestartRequester(
            new RestartGate(List.of(activeOp)),
            SupervisorKind.WINDOWS_SERVICE,
            exitCode::set
        );
        assertThat(busy.requestRestart(RestartReason.RELEASE_UPGRADE))
            .isEqualTo(new RestartOutcome.Refused(RestartRefusalReason.BUSY, List.of("running-operations")));
        assertThat(exitCode.get()).isEqualTo(-1);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4305")
    @Test
    @DisplayName("PortalLifecycle clears pending rollback marker on ApplicationReady and shuts down with code 0 on requestStop")
    void portalLifecycleReadyAndStop(@TempDir Path dir) throws Exception {
        StartupFailureGuard guard = new StartupFailureGuard(dir);
        Path target = Files.writeString(dir.resolve("opermand.env"), "A=1");
        Path backup = Files.writeString(dir.resolve("opermand.env.bak"), "A=0");
        guard.writePending(target, backup);
        assertThat(guard.hasPending()).isTrue();

        AtomicInteger exitCode = new AtomicInteger(-1);
        ExitCodeRestartRequester requester = new ExitCodeRestartRequester(new RestartGate(List.of()), SupervisorKind.SYSTEMD, exitCode::set);
        PortalLifecycle lifecycle = new PortalLifecycle(requester, guard, exitCode::set);

        assertThat(lifecycle.isReady()).isFalse();
        lifecycle.onApplicationReady();
        assertThat(lifecycle.isReady()).isFalse();
        assertThat(guard.hasPending()).isTrue();

        lifecycle.markPortalReady();
        assertThat(lifecycle.isReady()).isTrue();
        assertThat(guard.hasPending()).isFalse();

        lifecycle.requestStop();
        assertThat(lifecycle.isReady()).isFalse();
        assertThat(exitCode.get()).isEqualTo(ExitCodeRestartRequester.STOP_EXIT_STATUS);
    }
}
