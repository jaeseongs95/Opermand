package io.github.jaeseongs95.opermand.app.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class AuditEventTest {

    private static final OperationId OP = new OperationId("a".repeat(48));

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3953")
    @Test
    @DisplayName("operation, device, and none subjects enforce their invariants and match AuditAction subjectKind")
    void subjectsEnforceInvariantsAndMatchActions() {
        AuditEvent opEvent = new AuditEvent(AuditAction.SUBMITTED, OP, "submitted ok");
        assertThat(opEvent.action()).isEqualTo(AuditAction.SUBMITTED);
        assertThat(opEvent.subject()).isEqualTo(new AuditSubject.OperationSubject(OP));
        assertThat(opEvent.subject().kind()).isEqualTo(AuditSubjectKind.OPERATION);
        assertThat(opEvent.subject().subjectId()).isEqualTo(OP.value());
        assertThat(opEvent.operationId()).isEqualTo(OP);
        assertThat(opEvent.actor()).isEqualTo(AuditActorKind.SYSTEM);
        assertThat(opEvent.correlationKey()).isNull();

        AuditEvent deviceEvent = new AuditEvent(
            AuditAction.DEVICE_TOKEN_ISSUED,
            new AuditSubject.DeviceSubject("dev-01"),
            AuditActorKind.OWNER,
            "req-123",
            "issued"
        );
        assertThat(deviceEvent.subject().kind()).isEqualTo(AuditSubjectKind.DEVICE);
        assertThat(deviceEvent.subject().subjectId()).isEqualTo("dev-01");
        assertThat(deviceEvent.correlationKey()).isEqualTo("req-123");
        assertThatThrownBy(deviceEvent::operationId).isInstanceOf(IllegalStateException.class);

        AuditEvent noneEvent = new AuditEvent(
            AuditAction.FILES_STAT,
            new AuditSubject.NoSubject(),
            AuditActorKind.DEVICE,
            null,
            "stat"
        );
        assertThat(noneEvent.subject().kind()).isEqualTo(AuditSubjectKind.NONE);
        assertThat(noneEvent.subject().subjectId()).isNull();
        assertThatThrownBy(noneEvent::operationId).isInstanceOf(IllegalStateException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3954")
    @Test
    @DisplayName("mismatched action/subjectKind, oversized notes/correlation keys, and invalid device ids are rejected")
    void rejectsInvalidSubjectAndBounds() {
        assertThatThrownBy(() -> new AuditEvent(AuditAction.SUBMITTED, new AuditSubject.NoSubject(), AuditActorKind.OWNER, null, "bad"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("requires subject kind OPERATION");

        assertThatThrownBy(() -> new AuditEvent(AuditAction.DEVICE_TOKEN_REVOKED, new AuditSubject.OperationSubject(OP), AuditActorKind.OWNER, null, "bad"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("requires subject kind DEVICE");

        assertThatThrownBy(() -> new AuditEvent(AuditAction.FILES_STAT, new AuditSubject.DeviceSubject("dev-1"), AuditActorKind.DEVICE, null, "bad"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("requires subject kind NONE");

        assertThatThrownBy(() -> new AuditSubject.DeviceSubject(""))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuditSubject.DeviceSubject("d".repeat(49)))
            .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new AuditEvent(AuditAction.SUBMITTED, new AuditSubject.OperationSubject(OP), AuditActorKind.OWNER, "", "note"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuditEvent(AuditAction.SUBMITTED, new AuditSubject.OperationSubject(OP), AuditActorKind.OWNER, "c".repeat(129), "note"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuditEvent(AuditAction.SUBMITTED, new AuditSubject.OperationSubject(OP), AuditActorKind.OWNER, null, "n".repeat(513)))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
