package io.github.jaeseongs95.opermand.app.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.output.FormatSpan;
import io.github.jaeseongs95.opermand.app.output.OutputFormats;
import io.github.jaeseongs95.opermand.app.output.OutputId;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.output.RetainedBytes;
import io.github.jaeseongs95.opermand.app.output.StreamFrame;
import io.github.jaeseongs95.opermand.app.output.StreamInfo;
import io.github.jaeseongs95.opermand.app.output.StreamKind;
import io.github.jaeseongs95.opermand.app.remote.SinkResult;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.operation.CaptureState;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.operation.OutputState;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.RemoteState;
import io.github.jaeseongs95.opermand.domain.operation.ResultFlag;
import io.github.jaeseongs95.opermand.domain.operation.SignalDelivery;
import io.github.jaeseongs95.opermand.domain.operation.StreamCapture;
import io.github.jaeseongs95.opermand.domain.operation.TimeoutMs;
import io.github.jaeseongs95.opermand.domain.operation.Truncation;
import io.github.jaeseongs95.opermand.domain.redact.OutputRedactor;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OpenOutputTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final OutputId OUTPUT_ID = new OutputId("f".repeat(48));
    private static final Digest DUMMY_DIGEST = DIGESTER.digestUtf8("x");

    private OutputPayloadStore payloads;
    private OutputManifestStore manifests;
    private OutputRedactor redactor;
    private JsonMapper json;

    @BeforeEach
    void setUp() {
        payloads = mock(OutputPayloadStore.class);
        manifests = mock(OutputManifestStore.class);
        redactor = io.github.jaeseongs95.opermand.domain.redact.RedactedText::new;
        json = JsonMapper.builder().build();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3988")
    @Test
    @DisplayName("accept spools stdout and stderr frames and returns SinkResult.Failed when payload spooling throws")
    void acceptHandlesStdoutStderrAndSpoolError() {
        OpenOutput output = new OpenOutput(OUTPUT_ID, 1024L, payloads, manifests, redactor, json, CLOCK);

        assertThat(output.accept(new StreamFrame(StreamKind.STDOUT, "out".getBytes(StandardCharsets.UTF_8))))
            .isInstanceOf(SinkResult.Accepted.class);
        assertThat(output.accept(new StreamFrame(StreamKind.STDERR, "err".getBytes(StandardCharsets.UTF_8))))
            .isInstanceOf(SinkResult.Accepted.class);

        RuntimeException ioBoom = new IllegalStateException("disk full");
        doThrow(ioBoom).when(payloads).append(eq(OUTPUT_ID), any());
        SinkResult failed = output.accept(new StreamFrame(StreamKind.STDERR, "more".getBytes(StandardCharsets.UTF_8)));
        assertThat(failed).isInstanceOfSatisfying(SinkResult.Failed.class, f -> assertThat(f.cause()).isSameAs(ioBoom));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3989")
    @Test
    @DisplayName("finish records truncated stream metadata when either stdout or stderr was truncated")
    void finishRecordsTruncatedStreams() {
        OutputFormats formats = new OutputFormats(java.util.Map.of(
            io.github.jaeseongs95.opermand.app.output.OutputFormat.JSON, new FormatSpan(10, 10, DUMMY_DIGEST, List.of(DUMMY_DIGEST)),
            io.github.jaeseongs95.opermand.app.output.OutputFormat.TEXT, new FormatSpan(5, 5, DUMMY_DIGEST, List.of(DUMMY_DIGEST))));
        when(payloads.finish(eq(OUTPUT_ID), any(), any())).thenReturn(formats);

        OpenOutput out1 = new OpenOutput(OUTPUT_ID, 4096L, payloads, manifests, redactor, json, CLOCK);
        out1.accept(new StreamFrame(StreamKind.STDOUT, "hello".getBytes(StandardCharsets.UTF_8)));
        ExecutionOutcome truncatedStdout = outcome(RemoteState.EXITED, new ExecutionFailure.Unclassified(),
            new StreamCapture.Captured(5L, 5L, 5L, Truncation.TRUNCATED), new StreamCapture.Captured(0L, 0L, 0L, Truncation.COMPLETE));
        assertThat(out1.finish(truncatedStdout)).isSameAs(truncatedStdout);

        ArgumentCaptor<StreamInfo.CompleteStream> captor = ArgumentCaptor.forClass(StreamInfo.CompleteStream.class);
        verify(manifests).recordStream(eq(OUTPUT_ID), captor.capture());
        assertThat(captor.getValue().truncation()).isEqualTo(StreamInfo.Truncation.TRUNCATED);

        OutputManifestStore manifests2 = mock(OutputManifestStore.class);
        OpenOutput out2 = new OpenOutput(OUTPUT_ID, 4096L, payloads, manifests2, redactor, json, CLOCK);
        out2.accept(new StreamFrame(StreamKind.STDERR, "err".getBytes(StandardCharsets.UTF_8)));
        ExecutionOutcome truncatedStderr = outcome(RemoteState.EXITED, new ExecutionFailure.Unclassified(),
            new StreamCapture.Captured(0L, 0L, 0L, Truncation.COMPLETE), new StreamCapture.Captured(3L, 3L, 3L, Truncation.TRUNCATED));
        assertThat(out2.finish(truncatedStderr)).isSameAs(truncatedStderr);

        ArgumentCaptor<StreamInfo.CompleteStream> captor2 = ArgumentCaptor.forClass(StreamInfo.CompleteStream.class);
        verify(manifests2).recordStream(eq(OUTPUT_ID), captor2.capture());
        assertThat(captor2.getValue().truncation()).isEqualTo(StreamInfo.Truncation.TRUNCATED);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3990")
    @Test
    @DisplayName("finish abandons output and classifies capture failure across NOT_DISPATCHED, EXITED, UNKNOWN, and already-classified outcomes when rendering exceeds reservation")
    void finishConvertsReservationOverflowIntoCaptureFailedAcrossRemoteStates() {
        when(payloads.retainedBytes(OUTPUT_ID)).thenReturn(42L);

        OpenOutput tiny = new OpenOutput(OUTPUT_ID, 1L, payloads, manifests, redactor, json, CLOCK);
        tiny.accept(new StreamFrame(StreamKind.STDOUT, "too large for 1 byte".getBytes(StandardCharsets.UTF_8)));

        ExecutionOutcome notDispatched = tiny.finish(outcome(RemoteState.NOT_DISPATCHED, new ExecutionFailure.Unclassified(),
            new StreamCapture.NotCaptured(), new StreamCapture.NotCaptured()));
        assertThat(notDispatched.capture()).isEqualTo(CaptureState.FAILED);
        assertThat(notDispatched.outputState()).isEqualTo(OutputState.PARTIAL);
        assertThat(notDispatched.failure()).isEqualTo(
            new ExecutionFailure.Classified(ExecutionStage.OUTPUT_CAPTURE, ExecutionErrorCode.OUTPUT_CAPTURE_FAILED, RemoteOutcome.NOT_STARTED));

        ExecutionOutcome exited = tiny.finish(outcome(RemoteState.EXITED, new ExecutionFailure.Unclassified(),
            new StreamCapture.NotCaptured(), new StreamCapture.NotCaptured()));
        assertThat(exited.failure()).isEqualTo(
            new ExecutionFailure.Classified(ExecutionStage.OUTPUT_CAPTURE, ExecutionErrorCode.OUTPUT_CAPTURE_FAILED, RemoteOutcome.COMPLETED));

        ExecutionOutcome unknown = tiny.finish(outcome(RemoteState.UNKNOWN, new ExecutionFailure.Unclassified(),
            new StreamCapture.NotCaptured(), new StreamCapture.NotCaptured()));
        assertThat(unknown.failure()).isEqualTo(
            new ExecutionFailure.Classified(ExecutionStage.OUTPUT_CAPTURE, ExecutionErrorCode.OUTPUT_CAPTURE_FAILED, RemoteOutcome.UNKNOWN));

        ExecutionFailure existing = new ExecutionFailure.Classified(ExecutionStage.SSH_EXECUTION, ExecutionErrorCode.SSH_EXECUTION_FAILED, RemoteOutcome.UNKNOWN);
        ExecutionOutcome keptFailure = tiny.finish(outcome(RemoteState.UNKNOWN, existing,
            new StreamCapture.NotCaptured(), new StreamCapture.NotCaptured()));
        assertThat(keptFailure.failure()).isEqualTo(existing);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3991")
    @Test
    @DisplayName("abandon falls back to Unmeasured on RequestRefusedException and swallows manifest persistence errors")
    void abandonHandlesMeasurementRefusalAndManifestFailure() {
        when(payloads.retainedBytes(OUTPUT_ID)).thenThrow(new RequestRefusedException(RequestErrorCode.OPERATIONS_UNAVAILABLE));
        OpenOutput output = new OpenOutput(OUTPUT_ID, 1024L, payloads, manifests, redactor, json, CLOCK);

        output.abandon();
        verify(manifests).markUnavailable(eq(OUTPUT_ID), eq(NOW.plusSeconds(3600)), eq(new RetainedBytes.Unmeasured()));

        doThrow(new IllegalStateException("manifest store unavailable")).when(manifests).markUnavailable(any(), any(), any());
        output.abandon();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3992")
    @Test
    @DisplayName("accept enforces reservedBytes upper bound before unbounded heap growth and keeps streaming SHA-256 identical")
    void enforcesReservedBytesInAcceptAndComputesStreamingSha256() {
        OutputFormats formats = new OutputFormats(java.util.Map.of(
            io.github.jaeseongs95.opermand.app.output.OutputFormat.JSON, new FormatSpan(10, 10, DUMMY_DIGEST, List.of(DUMMY_DIGEST)),
            io.github.jaeseongs95.opermand.app.output.OutputFormat.TEXT, new FormatSpan(5, 5, DUMMY_DIGEST, List.of(DUMMY_DIGEST))));
        when(payloads.finish(eq(OUTPUT_ID), any(), any())).thenReturn(formats);
        when(payloads.retainedBytes(OUTPUT_ID)).thenReturn(0L);

        OpenOutput capped = new OpenOutput(OUTPUT_ID, 4L, payloads, manifests, redactor, json, CLOCK);
        assertThat(capped.accept(new StreamFrame(StreamKind.STDOUT, "abcdefgh".getBytes(StandardCharsets.UTF_8))))
            .isInstanceOfSatisfying(SinkResult.Failed.class,
                failed -> assertThat(failed.cause()).isNotNull());
        ExecutionOutcome out = capped.finish(outcome(RemoteState.EXITED, new ExecutionFailure.Unclassified(),
            new StreamCapture.NotCaptured(), new StreamCapture.NotCaptured()));
        assertThat(out.capture()).isEqualTo(CaptureState.FAILED);

        byte[] part1 = "hello ".getBytes(StandardCharsets.UTF_8);
        byte[] part2 = "world".getBytes(StandardCharsets.UTF_8);
        byte[] whole = "hello world".getBytes(StandardCharsets.UTF_8);
        OpenOutput normal = new OpenOutput(OUTPUT_ID, 4096L, payloads, manifests, redactor, json, CLOCK);
        normal.accept(new StreamFrame(StreamKind.STDOUT, part1));
        normal.accept(new StreamFrame(StreamKind.STDERR, part2));
        normal.finish(outcome(RemoteState.EXITED, new ExecutionFailure.Unclassified(),
            new StreamCapture.Captured(part1.length, part1.length, part1.length, Truncation.COMPLETE),
            new StreamCapture.Captured(part2.length, part2.length, part2.length, Truncation.COMPLETE)));
        ArgumentCaptor<StreamInfo.CompleteStream> captor = ArgumentCaptor.forClass(StreamInfo.CompleteStream.class);
        verify(manifests).recordStream(eq(OUTPUT_ID), captor.capture());
        assertThat(captor.getValue().sha256()).isEqualTo(DIGESTER.digest(whole));
    }

    private static ExecutionOutcome outcome(RemoteState remoteState, ExecutionFailure failure, StreamCapture stdout, StreamCapture stderr) {
        return new ExecutionOutcome(ExecutionReason.EXIT, remoteState, new ExitStatus.NoExit(), SignalDelivery.NOT_SENT,
            CleanupState.COMPLETE, Reconciliation.NOT_REQUIRED, OutputState.COMPLETE, CaptureState.OK, new TimeoutMs.None(),
            stdout, stderr, failure, ResultFlag.OK, List.of(), new CompletionEvidence.NoEvidence());
    }
}
