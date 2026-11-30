package io.github.jaeseongs95.opermand.desktop.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.desktop.session.DesktopRuntimeSettings;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;

class DesktopFailureClassifierTest {

    private final DesktopFailureClassifier classifier = new DesktopFailureClassifier();

    @Test
    @DisplayName("SSH_PORTAL-D-0022: lease expiration, start timeout, and operation timeout produce distinct codes and messages")
    void separatesLeaseExpirationFromStartAndOperationTimeouts() {
        DesktopFailure expired = classifier.leaseExpired();
        DesktopFailure startTimeout = classifier.startTimeout();
        DesktopFailure opTimeout = classifier.operationTimeout();

        assertThat(expired.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED);
        assertThat(startTimeout.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_START_TIMEOUT);
        assertThat(opTimeout.errorCode()).isEqualTo(DesktopErrorCode.DESKTOP_TIMEOUT);

        assertThat(expired.retryable()).isFalse();
        assertThat(startTimeout.retryable()).isTrue();
        assertThat(opTimeout.retryable()).isTrue();

        assertThat(expired.diagnosticMessage()).contains("(DESKTOP_EXPIRED)").isNotEqualTo(startTimeout.diagnosticMessage());
        assertThat(startTimeout.diagnosticMessage()).contains("(DESKTOP_START_TIMEOUT)").isNotEqualTo(opTimeout.diagnosticMessage());
        assertThat(opTimeout.diagnosticMessage()).contains("(DESKTOP_TIMEOUT)");
    }

    @Test
    @DisplayName("Classifies all desktop error codes cleanly and sanitizes raw stacktrace strings")
    void classifiesAndSanitizesMessages() {
        for (DesktopErrorCode code : DesktopErrorCode.values()) {
            DesktopFailure failure = classifier.classify(code, false, ExecutionAttempt.UNKNOWN, "");
            assertThat(failure.errorCode()).isEqualTo(code);
            assertThat(failure.diagnosticMessage()).contains("(" + code.name() + ")");
        }

        assertThat(classifier.sanitizeDetail(null)).isEmpty();
        assertThat(classifier.sanitizeDetail("   ")).isEmpty();
        assertThat(classifier.sanitizeDetail("java.lang.NullPointerException: boom")).isEmpty();
        assertThat(classifier.sanitizeDetail("com.shinyhut.vernacular.BadError")).isEmpty();
        assertThat(classifier.sanitizeDetail("Safe\u0007 detail\nsecond line")).isEqualTo("Safe detail");
    }

    @Test
    @DisplayName("Validates value invariants on DesktopFrame, RfbSessionOptions, and TeardownReceipt")
    void validatesModelInvariants() {
        byte[] src = new byte[] {1, 2, 3};
        DesktopFrame frame = new DesktopFrame(10, 20, 1L, src);
        src[0] = 99;
        assertThat(frame.pngBytes()).containsExactly(1, 2, 3);

        assertThatThrownBy(() -> new DesktopFrame(0, 10, 1L, new byte[] {1}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DesktopFrame(10, 10, 0L, new byte[] {1}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DesktopFrame(10, 10, 1L, new byte[0]))
            .isInstanceOf(IllegalArgumentException.class);

        RfbSessionOptions defaults = RfbSessionOptions.defaults(true);
        assertThat(defaults.allowNoneSecurity()).isTrue();
        assertThatThrownBy(() -> new RfbSessionOptions(true, 0, Duration.ofSeconds(1), Duration.ofSeconds(1)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RfbSessionOptions(true, 100, Duration.ZERO, Duration.ofSeconds(1)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RfbSessionOptions(true, 100, Duration.ofSeconds(1), Duration.ofMillis(-1)))
            .isInstanceOf(IllegalArgumentException.class);

        TeardownReceipt receipt = new TeardownReceipt(TeardownStatus.CLEAN, true, false, 1, 0, null, "ok");
        assertThat(receipt.isClean()).isTrue();
        assertThat(new TeardownReceipt(TeardownStatus.PARTIAL, false, false, 1, 1, "DESKTOP_TUNNEL_CLEANUP_UNKNOWN", "p").isClean()).isFalse();
        assertThat(TeardownStatus.PARTIAL.wire()).isEqualTo("partial");
        assertThatThrownBy(() -> new TeardownReceipt(TeardownStatus.FAILED, false, false, -1, 0, null, "bad"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TeardownReceipt(TeardownStatus.FAILED, false, false, 0, -1, null, "bad"))
            .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new DesktopFailure(DesktopErrorCode.DESKTOP_TIMEOUT, "  ", "msg", false, ExecutionAttempt.UNKNOWN))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DesktopFailure(DesktopErrorCode.DESKTOP_TIMEOUT, "DESKTOP_TIMEOUT", "  ", false, ExecutionAttempt.UNKNOWN))
            .isInstanceOf(IllegalArgumentException.class);

        DesktopFailure f = classifier.startTimeout();
        DesktopFailureException ex = new DesktopFailureException(f);
        assertThat(ex.failure()).isEqualTo(f);
        assertThat(ex.retryable()).isTrue();
        assertThat(ex.attempt()).isEqualTo(ExecutionAttempt.UNKNOWN);
        RequestRefusedException refused = ex.toRequestRefusedException();
        assertThat(refused.code()).isEqualTo(DesktopErrorCode.DESKTOP_START_TIMEOUT);
        assertThat(refused.retryable()).isTrue();

        DesktopRuntimeSettings rtDefaults = DesktopRuntimeSettings.defaults();
        assertThat(rtDefaults.maxSessions()).isEqualTo(2);
        Path tmp = Path.of("/tmp");
        assertThatThrownBy(() -> new DesktopRuntimeSettings(Duration.ZERO, Duration.ofSeconds(1), Duration.ofSeconds(1),
            Duration.ofSeconds(1), Duration.ofSeconds(1), 2, 1, 100, true, tmp))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DesktopRuntimeSettings(Duration.ofSeconds(1), Duration.ZERO, Duration.ofSeconds(1),
            Duration.ofSeconds(1), Duration.ofSeconds(1), 2, 1, 100, true, tmp))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DesktopRuntimeSettings(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ZERO,
            Duration.ofSeconds(1), Duration.ofSeconds(1), 2, 1, 100, true, tmp))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DesktopRuntimeSettings(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1),
            Duration.ZERO, Duration.ofSeconds(1), 2, 1, 100, true, tmp))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DesktopRuntimeSettings(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1),
            Duration.ofSeconds(1), Duration.ZERO, 2, 1, 100, true, tmp))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DesktopRuntimeSettings(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1),
            Duration.ofSeconds(1), Duration.ofSeconds(1), 0, 1, 100, true, tmp))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DesktopRuntimeSettings(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1),
            Duration.ofSeconds(1), Duration.ofSeconds(1), 1, 2, 100, true, tmp))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DesktopRuntimeSettings(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1),
            Duration.ofSeconds(1), Duration.ofSeconds(1), 2, 1, 0, true, tmp))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
