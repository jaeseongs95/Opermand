package io.github.jaeseongs95.opermand.app.execution;

import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.output.OutputFormats;
import io.github.jaeseongs95.opermand.app.output.OutputId;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.output.RetainedBytes;
import io.github.jaeseongs95.opermand.app.output.StreamFrame;
import io.github.jaeseongs95.opermand.app.output.StreamInfo;
import io.github.jaeseongs95.opermand.app.remote.OutputSink;
import io.github.jaeseongs95.opermand.app.remote.SinkResult;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.ExecutionStage;
import io.github.jaeseongs95.opermand.domain.error.RemoteOutcome;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.StreamDigest;
import io.github.jaeseongs95.opermand.domain.operation.CaptureState;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.OutputState;
import io.github.jaeseongs95.opermand.domain.operation.StreamCapture;
import io.github.jaeseongs95.opermand.domain.operation.Truncation;
import io.github.jaeseongs95.opermand.domain.redact.OutputRedactor;

/**
 * The output of one running command (stage 3 design 3.4). It is the {@link OutputSink} the adapter writes to: every frame goes, as the raw bytes, to the private spool of
 * the output payload store, and is kept in memory, bounded by the output cap of the execution (two streams of at most the cap, so about 2 MiB by default). When the
 * execution has ended, {@link #finish} redacts each stream <em>once as a whole</em>, writes the two renderings (JSON and text) and marks the output ready. Nothing
 * outside this class sees the raw bytes, and the adapter neither redacts nor decodes.
 *
 * <p>A failure while the output is finished never reaches the caller: the command already ran, so a throw would hide its result. The output becomes unavailable and the
 * outcome says the capture failed (2.x {@code finish}: "never throw a capture error across an already executed SSH effect"). The one object serves one execution
 * and is used by the thread of that execution and the thread that reads the channel, so its methods are synchronized.
 */
public final class OpenOutput implements OutputSink {

    private static final Logger LOG = LoggerFactory.getLogger(OpenOutput.class);
    private static final Duration RETENTION = Duration.ofHours(1);

    private final OutputId id;
    private final long reservedBytes;
    private final OutputPayloadStore payloads;
    private final OutputManifestStore manifests;
    private final OutputRendering rendering;
    private final Digester digester;
    private final Clock clock;
    private final TransactionOperations writeTx;
    private final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    private final StreamDigest arrivalDigest = StreamDigest.sha256();
    private long arrivalBytes;
    private boolean reservationExceeded;

    OpenOutput(OutputId id, long reservedBytes, OutputPayloadStore payloads, OutputManifestStore manifests, OutputRedactor redactor, JsonMapper json, Digester digester,
               Clock clock) {
        this(id, reservedBytes, payloads, manifests, redactor, json, digester, clock, TransactionOperations.withoutTransaction());
    }

    OpenOutput(OutputId id, long reservedBytes, OutputPayloadStore payloads, OutputManifestStore manifests, OutputRedactor redactor, JsonMapper json, Digester digester,
               Clock clock, TransactionOperations writeTx) {
        this.id = id;
        this.reservedBytes = reservedBytes;
        this.payloads = payloads;
        this.manifests = manifests;
        this.rendering = new OutputRendering(redactor, json);
        this.digester = Objects.requireNonNull(digester, "digester");
        this.clock = clock;
        this.writeTx = Objects.requireNonNull(writeTx, "writeTx");
    }

    @Override
    public synchronized SinkResult accept(StreamFrame frame) {
        byte[] data = frame.data();
        if (data.length > reservedBytes - arrivalBytes) {
            reservationExceeded = true;
            IllegalStateException overflow = new IllegalStateException("The captured output exceeded its reservation");
            LOG.warn("Output {} exceeded reserved limit ({} bytes); refusing additional bytes", id.value(), reservedBytes);
            return new SinkResult.Failed(overflow);
        }
        switch (frame.kind()) {
            case STDOUT -> stdout.writeBytes(data);
            case STDERR -> stderr.writeBytes(data);
        }
        arrivalDigest.update(data, 0, data.length);
        arrivalBytes += data.length;
        try {
            payloads.append(id, frame);
            return new SinkResult.Accepted();
        } catch (RuntimeException e) {
            LOG.error("A frame of the output could not be spooled", e);
            return new SinkResult.Failed(e);
        }
    }

    /**
     * Renders and stores the output and returns the outcome: the same one when it worked, with the capture marked failed when it did not.
     */
    public synchronized ExecutionOutcome finish(ExecutionOutcome outcome) {
        try {
            if (reservationExceeded) {
                throw new IllegalStateException("The captured output is larger than its reservation");
            }
            OutputRendering.Rendered rendered = rendering.render(stdout.toByteArray(), stderr.toByteArray());
            long size = rendered.size();
            if (size > reservedBytes) {
                throw new IllegalStateException("The rendering of the output is larger than its reservation");
            }
            StreamInfo.CompleteStream stream = completeStream(outcome);
            writeTx.executeWithoutResult(status -> manifests.recordStream(id, stream));
            OutputFormats formats = payloads.finish(id, rendered.json(), rendered.text());
            writeTx.executeWithoutResult(status -> manifests.markReady(id, formats, size));
            return outcome;
        } catch (RuntimeException e) {
            LOG.error("The output of an executed command could not be stored; it is unavailable", e);
            abandon();
            return captureFailed(outcome);
        }
    }

    /** Measures retained bytes outside any transaction, then marks the output unavailable in a short write transaction. */
    public synchronized void abandon() {
        try {
            RetainedBytes retained = measureRetained();
            writeTx.executeWithoutResult(status -> manifests.markUnavailable(id, clock.instant().plus(RETENTION), retained));
        } catch (RuntimeException e) {
            LOG.error("An unused output could not be marked unavailable", e);
        }
    }

    private RetainedBytes measureRetained() {
        try {
            return new RetainedBytes.Measured(payloads.retainedBytes(id));
        } catch (RequestRefusedException e) {
            LOG.warn("The bytes of output {} cannot be measured safely; its charge stays conservative", id.value(), e);
            return new RetainedBytes.Unmeasured();
        }
    }

    private StreamInfo.CompleteStream completeStream(ExecutionOutcome outcome) {
        boolean truncated = isTruncated(outcome.stdout()) || isTruncated(outcome.stderr());
        return new StreamInfo.CompleteStream(arrivalBytes, arrivalBytes, arrivalDigest.finishSha256(), cursorOf(outcome.stdout(), stdout.size()),
            cursorOf(outcome.stderr(), stderr.size()),
            truncated ? StreamInfo.Truncation.TRUNCATED : StreamInfo.Truncation.COMPLETE);
    }

    private static boolean isTruncated(StreamCapture capture) {
        return capture instanceof StreamCapture.Captured captured && captured.truncation() == Truncation.TRUNCATED;
    }

    private static long cursorOf(StreamCapture capture, long fallback) {
        return capture instanceof StreamCapture.Captured captured ? captured.cursor() : fallback;
    }

    private static ExecutionOutcome captureFailed(ExecutionOutcome outcome) {
        ExecutionFailure failure = outcome.failure();
        if (failure instanceof ExecutionFailure.Unclassified) {
            RemoteOutcome remote = switch (outcome.remoteState()) {
                case NOT_DISPATCHED -> RemoteOutcome.NOT_STARTED;
                case EXITED -> RemoteOutcome.COMPLETED;
                case UNKNOWN -> RemoteOutcome.UNKNOWN;
            };
            failure = new ExecutionFailure.Classified(ExecutionStage.OUTPUT_CAPTURE, ExecutionErrorCode.OUTPUT_CAPTURE_FAILED, remote);
        }
        return new ExecutionOutcome(outcome.reason(), outcome.remoteState(), outcome.exit(), outcome.signalDelivery(), outcome.cleanup(), outcome.reconciliation(),
            OutputState.PARTIAL, CaptureState.FAILED, outcome.timeout(), outcome.stdout(), outcome.stderr(), failure, outcome.failed(), outcome.texts(), outcome.evidence());
    }
}
