package io.github.jaeseongs95.opermand.app.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.admission.AdmissionTicket;
import io.github.jaeseongs95.opermand.app.admission.RequestAdmission;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileBinding;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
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
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.domain.operation.UploadProtocol;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class OperationUploadAdmissionTest {

    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final OperationId OP_ID = new OperationId("e".repeat(48));

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4017")
    @Test
    @DisplayName("admit rejects non-upload operations, unwraps RuntimeException from entrance, preserves checked CompletionException, and releases ticket")
    void admitCoversErrorUnwrappingAndTicketRelease() {
        RequestAdmission entrance = mock(RequestAdmission.class);
        OperationIntake intake = mock(OperationIntake.class);
        OperationUploadAdmission admission = new OperationUploadAdmission(entrance, intake);

        TargetRevision rev = new TargetRevision(DIGESTER.digestUtf8("rev"));
        NewOperation cmdOp = NewOperation.of(DIGESTER, new RequestKey("cmd-not-upload-12345"), new OwnerId("owner"),
            new TargetId("linux-1"), rev, new ProfileAlias("rw"),
            new CommandInput(new CommandText("id"), new Utf8Text(""), new Utf8Text("")), new ConflictKey.None(), new Deadline.None());
        assertThatThrownBy(() -> admission.admit(cmdOp, OP_ID))
            .isInstanceOf(IllegalArgumentException.class);

        UploadInput uploadInput = new UploadInput(new ArtifactId("a".repeat(48)), new PosixRemotePath("/tmp/a.txt"), new FileName("a.txt"),
            5L, DIGESTER.digestUtf8("hello"), OverwriteMode.REPLACE, Elevation.NONE, new FileBinding.Unbound(), UploadProtocol.MCP_JSON_V1);
        NewOperation uploadOp = NewOperation.of(DIGESTER, new RequestKey("upload-admit-1234567"), new OwnerId("owner"),
            new TargetId("linux-1"), rev, new ProfileAlias("rw"), uploadInput, new ConflictKey.None(), new Deadline.None());

        // RuntimeException cause unwrapped
        RequestRefusedException queueFull = new RequestRefusedException(CapacityErrorCode.REQUEST_QUEUE_FULL);
        when(entrance.acquire(any())).thenReturn(CompletableFuture.failedStage(queueFull));
        assertThatThrownBy(() -> admission.admit(uploadOp, OP_ID)).isSameAs(queueFull);

        // Checked Exception cause remains CompletionException
        IOException checked = new IOException("checked");
        when(entrance.acquire(any())).thenReturn(CompletableFuture.failedStage(checked));
        assertThatThrownBy(() -> admission.admit(uploadOp, OP_ID))
            .isInstanceOf(CompletionException.class)
            .hasCause(checked);

        // Success releases ticket
        AdmissionTicket ticket = mock(AdmissionTicket.class);
        when(entrance.acquire(any())).thenReturn(CompletableFuture.completedStage(ticket));
        Operation stored = Operation.admit(uploadOp, OP_ID, Instant.parse("2026-11-17T00:00:00Z"),
            Admission.of(DecisionReason.NO_MATCHING_RULE, uploadOp.kind(), 0L));
        when(intake.submit(uploadOp, OP_ID)).thenReturn(stored);

        assertThat(admission.admit(uploadOp, OP_ID)).isEqualTo(OP_ID);
        verify(ticket).release();
    }
}
