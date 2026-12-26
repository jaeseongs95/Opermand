package io.github.jaeseongs95.opermand.app.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.output.OutputId;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.output.OutputReservation;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.storage.DiskSpace;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.redact.RedactedText;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class CommandOutputWriterTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3972")
    @Test
    @DisplayName("open maps every OutputReservation outcome to Opened or classified ExecutionErrorCode")
    void openMapsAllReservationOutcomes() {
        OutputManifestStore manifests = mock(OutputManifestStore.class);
        OutputPayloadStore payloads = mock(OutputPayloadStore.class);
        when(payloads.usable()).thenReturn(new DiskSpace(1024L * 1024L));

        CommandOutputWriter writer = new CommandOutputWriter(manifests, payloads, RedactedText::new, JsonMapper.builder().build(), CLOCK);
        NewOperation spec = NewOperation.of(DIGESTER, new RequestKey("out-writer-key-12345"), new OwnerId("owner"),
            new TargetId("linux-1"), new TargetRevision(DIGESTER.digestUtf8("rev")), new ProfileAlias("rw"),
            new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text("")), new ConflictKey.None(), new Deadline.None());
        Operation op = Operation.admit(spec, new OperationId("f".repeat(48)), NOW, Admission.of(DecisionReason.NO_MATCHING_RULE, spec.kind(), 0L));
        ExecutionLimits limits = ExecutionLimits.defaults();

        when(manifests.reserve(any(), anyLong(), any(), any())).thenReturn(new OutputReservation.Reserved(new OutputId("1".repeat(48))));
        assertThat(writer.open(op, limits)).isInstanceOf(OutputOpening.Opened.class);

        when(manifests.reserve(any(), anyLong(), any(), any())).thenReturn(new OutputReservation.TooLarge(200L));
        assertThat(writer.open(op, limits)).isInstanceOfSatisfying(OutputOpening.Refused.class,
            r -> assertThat(r.failure().code()).isEqualTo(ExecutionErrorCode.OUTPUT_CAPACITY));

        when(manifests.reserve(any(), anyLong(), any(), any())).thenReturn(new OutputReservation.CountExceeded(1000));
        assertThat(writer.open(op, limits)).isInstanceOfSatisfying(OutputOpening.Refused.class,
            r -> assertThat(r.failure().code()).isEqualTo(ExecutionErrorCode.OUTPUT_CAPACITY));

        when(manifests.reserve(any(), anyLong(), any(), any())).thenReturn(new OutputReservation.BudgetExceeded(10, 10, 10));
        assertThat(writer.open(op, limits)).isInstanceOfSatisfying(OutputOpening.Refused.class,
            r -> assertThat(r.failure().code()).isEqualTo(ExecutionErrorCode.ARTIFACT_QUOTA));

        when(manifests.reserve(any(), anyLong(), any(), any())).thenReturn(new OutputReservation.DiskSpaceInsufficient(10L, 5L));
        assertThat(writer.open(op, limits)).isInstanceOfSatisfying(OutputOpening.Refused.class,
            r -> assertThat(r.failure().code()).isEqualTo(ExecutionErrorCode.ARTIFACT_STORAGE_FULL));
    }
}
