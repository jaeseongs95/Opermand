package io.github.jaeseongs95.opermand.migrate.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.domain.error.DispatchFailure;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.operation.CaptureState;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionReason;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.RemoteState;
import io.github.jaeseongs95.opermand.domain.operation.SignalDelivery;
import io.github.jaeseongs95.opermand.domain.operation.StreamCapture;
import io.github.jaeseongs95.opermand.domain.operation.TimeoutMs;
import io.github.jaeseongs95.opermand.domain.operation.Truncation;
import io.github.jaeseongs95.opermand.migrate.source.LegacyRow;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.json.JsonParseException;
import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class MigratePlanUnitTest {

    private final JsonParser parser = JsonParserFactory.getJsonParser();
    private final Sha256Digester digester = new Sha256Digester();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3576")
    @Test
    @DisplayName("JsonObject enforces strict types, rejects malformed JSON and non-string map keys, and accepts whole numbers")
    void jsonObjectTypeEnforcement() {
        assertThatThrownBy(() -> JsonObject.parse(parser, "not-json"))
            .isInstanceOf(RowRejectedException.class)
            .hasMessageContaining("not a JSON object")
            .hasCauseInstanceOf(JsonParseException.class);

        assertThat(JsonObject.firstOf(null, null)).isNull();

        JsonObject obj = JsonObject.parse(parser,
            "{\"str\":\"ok\",\"num\":42,\"frac\":1.5,\"flag\":true,\"arr\":[\"a\",\"b\"],\"badArr\":[\"a\",1],\"nested\":{\"k\":\"v\"}}");
        assertThat(obj.string("str")).isEqualTo("ok");
        assertThat(obj.integer("num")).isEqualTo(42L);
        assertThat(obj.bool("flag")).isTrue();
        assertThat(obj.strings("arr")).containsExactly("a", "b");
        assertThat(obj.strings("missing")).isNull();

        assertThatThrownBy(() -> obj.object("str")).isInstanceOf(RowRejectedException.class).hasMessageContaining("not an object");
        assertThatThrownBy(() -> obj.string("num")).isInstanceOf(RowRejectedException.class).hasMessageContaining("not text");
        assertThatThrownBy(() -> obj.integer("frac")).isInstanceOf(RowRejectedException.class).hasMessageContaining("whole number");
        assertThatThrownBy(() -> obj.integer("str")).isInstanceOf(RowRejectedException.class).hasMessageContaining("whole number");
        assertThatThrownBy(() -> obj.bool("str")).isInstanceOf(RowRejectedException.class).hasMessageContaining("true or false");
        assertThatThrownBy(() -> obj.strings("str")).isInstanceOf(RowRejectedException.class).hasMessageContaining("not a list");
        assertThatThrownBy(() -> obj.strings("badArr")).isInstanceOf(RowRejectedException.class).hasMessageContaining("not text");

        JsonParser synthetic = syntheticJsonParser();
        JsonObject syntheticObj = JsonObject.parse(synthetic, "{}");
        assertThat(syntheticObj.integer("shortVal")).isEqualTo(7L);
        assertThat(syntheticObj.integer("byteVal")).isEqualTo(3L);
        assertThat(syntheticObj.integer("longVal")).isEqualTo(9L);
        assertThat(syntheticObj.integer("wholeDouble")).isEqualTo(12L);
        assertThatThrownBy(() -> syntheticObj.integer("hugeDouble")).isInstanceOf(RowRejectedException.class);
        assertThatThrownBy(() -> syntheticObj.object("badMap")).isInstanceOf(RowRejectedException.class).hasMessageContaining("not text");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3577")
    @Test
    @DisplayName("DecisionReader maps policy denial, negative policy revision, read-only, bypass, and owner modes")
    void decisionReaderBranches() {
        DecisionReader reader = new DecisionReader();

        DecisionReader.Choice negRevDenied = reader.read(
            JsonObject.parse(parser, "{\"reasonCode\":\"policy_denied\",\"policyRevision\":-5}"), null, false);
        assertThat(negRevDenied.reason()).isEqualTo(DecisionReason.POLICY_DENIED);
        assertThat(negRevDenied.policyRevision()).isZero();

        DecisionReader.Choice execReadOnly = reader.read(
            JsonObject.parse(parser, "{\"decision\":\"execute\",\"policyRevision\":4}"), "auto", true);
        assertThat(execReadOnly.reason()).isEqualTo(DecisionReason.READ_ONLY);
        assertThat(execReadOnly.policyRevision()).isEqualTo(4L);

        DecisionReader.Choice execBypass = reader.read(
            JsonObject.parse(parser, "{\"decision\":\"execute\",\"reasonCode\":\"test_server_bypass\"}"), "auto", false);
        assertThat(execBypass.reason()).isEqualTo(DecisionReason.TEST_SERVER_BYPASS);

        DecisionReader.Choice nullKindReadOnly = reader.read(null, "auto", true);
        assertThat(nullKindReadOnly.reason()).isEqualTo(DecisionReason.READ_ONLY);

        DecisionReader.Choice ownerMode = reader.read(
            JsonObject.parse(parser, "{\"decision\":\"execute\"}"), "owner", true);
        assertThat(ownerMode.reason()).isEqualTo(DecisionReason.NO_MATCHING_RULE);

        DecisionReader.Choice reviewReadOnly = reader.read(
            JsonObject.parse(parser, "{\"decision\":\"review\"}"), "auto", true);
        assertThat(reviewReadOnly.reason()).isEqualTo(DecisionReason.NO_MATCHING_RULE);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3578")
    @Test
    @DisplayName("OutcomeReader handles defaults, signals, capture/timeout states, dispatch failures, and malformed fields")
    void outcomeReaderBranches() {
        OutcomeReader reader = new OutcomeReader();
        assertThat(reader.hasExecution(null)).isFalse();
        assertThat(reader.hasExecution(JsonObject.parse(parser, "{}"))).isFalse();

        ExecutionOutcome cancelledDefaults = reader.read(
            JsonObject.parse(parser, "{\"execution\":{\"signal\":\"SIGTERM\",\"signalDelivery\":\"requested\",\"captureFailed\":false,\"timeoutMs\":5000,\"stdout\":{\"receivedBytes\":10,\"retainedBytes\":10,\"cursor\":10,\"truncated\":true}}}"),
            "cancelled");
        assertThat(cancelledDefaults.reason()).isEqualTo(ExecutionReason.CANCEL);
        assertThat(cancelledDefaults.remoteState()).isEqualTo(RemoteState.UNKNOWN);
        assertThat(cancelledDefaults.exit()).isEqualTo(new ExitStatus.Signaled("SIGTERM"));
        assertThat(cancelledDefaults.signalDelivery()).isEqualTo(SignalDelivery.REQUESTED);
        assertThat(cancelledDefaults.capture()).isEqualTo(CaptureState.OK);
        assertThat(cancelledDefaults.timeout()).isEqualTo(new TimeoutMs.After(5000L));
        assertThat(cancelledDefaults.stdout()).isEqualTo(new StreamCapture.Captured(10, 10, 10, Truncation.TRUNCATED));
        assertThat(cancelledDefaults.evidence()).isEqualTo(new CompletionEvidence.NoEvidence());
        assertThat(cancelledDefaults.texts()).isEmpty();

        ExecutionOutcome exitDefaults = reader.read(
            JsonObject.parse(parser, "{\"execution\":{\"remoteState\":\"exited\",\"captureFailed\":true,\"timeoutMs\":0}}"),
            "completed");
        assertThat(exitDefaults.reason()).isEqualTo(ExecutionReason.EXIT);
        assertThat(exitDefaults.exit()).isEqualTo(new ExitStatus.NoExit());
        assertThat(exitDefaults.capture()).isEqualTo(CaptureState.FAILED);
        assertThat(exitDefaults.timeout()).isEqualTo(new TimeoutMs.None());
        assertThat(exitDefaults.evidence()).isEqualTo(new CompletionEvidence.NoEvidence());

        ExecutionOutcome noRecordNull = reader.withoutRecord(null);
        assertThat(noRecordNull.texts()).isEmpty();
        ExecutionOutcome noRecordTexts = reader.withoutRecord(JsonObject.parse(parser, "{\"texts\":[\"line1\"]}"));
        assertThat(noRecordTexts.texts()).containsExactly("line1");

        assertThat(reader.dispatchFailure(null)).isNull();
        assertThat(reader.dispatchFailure(JsonObject.parse(parser, "{\"dispatchFailure\":\"other\"}"))).isNull();
        assertThat(reader.dispatchFailure(JsonObject.parse(parser, "{\"dispatchFailure\":\"not_dispatched\",\"dispatchFailureReason\":\"busy\"}")))
            .isEqualTo(new DispatchFailure.Unclassified());
        assertThat(reader.dispatchFailure(JsonObject.parse(parser, "{\"dispatchFailure\":\"not_dispatched\",\"dispatchFailureStage\":\"busy_check\"}")))
            .isEqualTo(new DispatchFailure.Unclassified());
        assertThat(reader.dispatchFailure(JsonObject.parse(parser, "{\"dispatchFailure\":\"not_dispatched\",\"dispatchFailureReason\":\"busy\",\"dispatchFailureStage\":\"busy_check\"}")))
            .isEqualTo(DispatchFailure.refused(DispatchReason.BUSY, DispatchStage.BUSY_CHECK));
        assertThat(reader.dispatchFailure(JsonObject.parse(parser, "{\"dispatchFailure\":\"not_dispatched\",\"dispatchFailureReason\":\"busy\",\"dispatchFailureStage\":\"policy_guard\"}")))
            .isEqualTo(new DispatchFailure.Unclassified());

        assertThatThrownBy(() -> reader.read(JsonObject.parse(parser, "{\"execution\":{\"exitCode\":3000000000}}"), "completed"))
            .isInstanceOf(RowRejectedException.class)
            .hasMessageContaining("out of range");
        assertThatThrownBy(() -> reader.read(JsonObject.parse(parser, "{\"execution\":{\"exitCode\":-3000000000}}"), "completed"))
            .isInstanceOf(RowRejectedException.class)
            .hasMessageContaining("out of range");

        assertThatThrownBy(() -> reader.read(JsonObject.parse(parser, "{\"execution\":{\"stdout\":{\"retainedBytes\":1,\"cursor\":1,\"truncated\":false}}}"), "completed"))
            .isInstanceOf(RowRejectedException.class);
        assertThatThrownBy(() -> reader.read(JsonObject.parse(parser, "{\"execution\":{\"stdout\":{\"receivedBytes\":1,\"cursor\":1,\"truncated\":false}}}"), "completed"))
            .isInstanceOf(RowRejectedException.class);
        assertThatThrownBy(() -> reader.read(JsonObject.parse(parser, "{\"execution\":{\"stdout\":{\"receivedBytes\":1,\"retainedBytes\":1,\"truncated\":false}}}"), "completed"))
            .isInstanceOf(RowRejectedException.class);
        assertThatThrownBy(() -> reader.read(JsonObject.parse(parser, "{\"execution\":{\"stdout\":{\"receivedBytes\":1,\"retainedBytes\":1,\"cursor\":1}}}"), "completed"))
            .isInstanceOf(RowRejectedException.class);

        assertThatThrownBy(() -> reader.read(JsonObject.parse(parser, "{\"execution\":{\"reason\":\"bogus\"}}"), "completed"))
            .isInstanceOf(RowRejectedException.class)
            .hasMessageContaining("does not know")
            .hasCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> reader.read(JsonObject.parse(parser, "{\"execution\":{},\"failure\":{\"code\":\"ssh_connect_failed\",\"remoteOutcome\":\"unknown\"}}"), "failed"))
            .isInstanceOf(RowRejectedException.class)
            .hasMessageContaining("failure.stage is missing");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3579")
    @Test
    @DisplayName("LegacyTranslator translates denied, cancelled, failed, unknown, accepted, and fallback fields accurately")
    void legacyTranslatorStateAndFallbackCoverage() {
        LegacyTranslator translator = new LegacyTranslator(parser, digester);
        long t0 = 1_700_000_000_000L;

        // 1. Body id mismatch -> Rejected
        Translation mismatch = translator.translate(row("op-1", "{\"id\":\"op-other\",\"kind\":\"command\",\"state\":\"completed\",\"createdAt\":" + t0 + ",\"command\":\"ls\"}"));
        assertThat(mismatch).isInstanceOf(Translation.Rejected.class);

        // 2. Missing command -> Rejected
        Translation noCmd = translator.translate(row("op-2", "{\"id\":\"op-2\",\"kind\":\"command\",\"state\":\"completed\",\"createdAt\":" + t0 + "}"));
        assertThat(noCmd).isInstanceOf(Translation.Rejected.class);

        // 3. Missing kind and unknown kind -> Rejected; sourceContract -> NotMigrated("source")
        assertThat(translator.translate(row("op-3", "{\"id\":\"op-3\",\"state\":\"completed\",\"createdAt\":" + t0 + ",\"command\":\"ls\"}")))
            .isInstanceOf(Translation.Rejected.class);
        assertThat(translator.translate(row("op-4", "{\"id\":\"op-4\",\"kind\":\"mystery\",\"state\":\"completed\",\"createdAt\":" + t0 + ",\"command\":\"ls\"}")))
            .isInstanceOf(Translation.Rejected.class);
        Translation sourceOp = translator.translate(row("op-5", "{\"id\":\"op-5\",\"state\":\"completed\",\"createdAt\":" + t0 + ",\"operation\":{\"sourceContract\":{}}}"));
        assertThat(sourceOp).isInstanceOf(Translation.NotMigrated.class);
        assertThat(((Translation.NotMigrated) sourceOp).kind()).isEqualTo("source");

        // 4. Missing/unknown state, missing/non-positive createdAt
        assertThat(translator.translate(row("op-6", "{\"id\":\"op-6\",\"kind\":\"command\",\"createdAt\":" + t0 + ",\"command\":\"ls\"}")))
            .isInstanceOf(Translation.Rejected.class);
        assertThat(translator.translate(row("op-7", "{\"id\":\"op-7\",\"kind\":\"command\",\"state\":\"weird\",\"createdAt\":" + t0 + ",\"command\":\"ls\"}")))
            .isInstanceOf(Translation.Rejected.class);
        assertThat(translator.translate(row("op-8", "{\"id\":\"op-8\",\"kind\":\"command\",\"state\":\"completed\",\"createdAt\":0,\"command\":\"ls\"}")))
            .isInstanceOf(Translation.Rejected.class);
        assertThat(translator.translate(row("op-9", "{\"id\":\"op-9\",\"kind\":\"command\",\"state\":\"completed\",\"command\":\"ls\"}")))
            .isInstanceOf(Translation.Rejected.class);

        // 5. Denied by owner (not policy denial -> adds Step.Deny), with top-level command, invalid targetId/revision/profile falling back to unbound, expiresAt before createdAt
        String id10 = opId(10);
        Translation ownerDenied = translator.translate(row(id10,
            "{\"id\":\"" + id10 + "\",\"kind\":\"command\",\"state\":\"denied\",\"createdAt\":" + t0 + ",\"expiresAt\":" + (t0 - 1000)
                + ",\"finishedAt\":" + (t0 - 500) + ",\"command\":\"echo hi\",\"targetId\":\"bad target!\",\"targetRevision\":\"not-hex\",\"profile\":\"bad profile!\"}"));
        assertThat(ownerDenied).isInstanceOf(Translation.Import.class);
        ImportPlan deniedPlan = ((Translation.Import) ownerDenied).plan();
        assertThat(deniedPlan.finalState()).isEqualTo(OperationState.DENIED);
        assertThat(deniedPlan.steps()).hasSize(1);
        assertThat(deniedPlan.steps().getFirst()).isInstanceOf(Step.Deny.class);
        assertThat(deniedPlan.spec().requestedExpiry()).isEqualTo(new Deadline.None());
        assertThat(deniedPlan.spec().targetId().value()).isEqualTo("legacy-unbound");

        // 6. Accepted without approval state -> pending -> expired; also test expiresAt > 1h (None) and valid expiresAt (At)
        String id11 = opId(11);
        Translation acceptedNoSubState = translator.translate(row(id11,
            "{\"id\":\"" + id11 + "\",\"kind\":\"command\",\"state\":\"accepted\",\"createdAt\":" + t0 + ",\"expiresAt\":" + (t0 + 10_000_000L)
                + ",\"finishedAt\":" + (t0 + 5_000_000L) + ",\"command\":\"pwd\"}"));
        assertThat(((Translation.Import) acceptedNoSubState).plan().finalState()).isEqualTo(OperationState.EXPIRED);

        String id12 = opId(12);
        Translation acceptedWithApprovalState = translator.translate(row(id12,
            "{\"id\":\"" + id12 + "\",\"kind\":\"command\",\"state\":\"accepted\",\"createdAt\":" + t0 + ",\"expiresAt\":" + (t0 + 60_000L)
                + ",\"metadata\":{\"approval\":{\"state\":\"denied\",\"decision\":{\"decision\":\"deny\"},\"command\":\"pwd\"}}}"));
        assertThat(((Translation.Import) acceptedWithApprovalState).plan().finalState()).isEqualTo(OperationState.DENIED);
        assertThat(((Translation.Import) acceptedWithApprovalState).plan().spec().requestedExpiry()).isEqualTo(new Deadline.At(Instant.ofEpochMilli(t0 + 60_000L)));

        // 7. Policy denied in decision, but 2.x state is "completed" -> downgraded to NO_MATCHING_RULE, with valid targetId/revision/profile
        String id13 = opId(13);
        String validRev = "a".repeat(64);
        Translation policyDowngraded = translator.translate(row(id13,
            "{\"id\":\"" + id13 + "\",\"kind\":\"command\",\"state\":\"completed\",\"createdAt\":" + t0 + ",\"startedAt\":" + (t0 + 100) + ",\"finishedAt\":" + (t0 + 200)
                + ",\"targetId\":\"prod-web-1\",\"targetRevision\":\"" + validRev + "\",\"profile\":\"ops\""
                + ",\"decision\":{\"decision\":\"deny\"},\"operation\":{\"command\":\"uname -a\",\"readOnly\":true},"
                + "\"result\":{\"execution\":{\"reason\":\"exit\",\"remoteState\":\"exited\",\"exitCode\":0,\"cleanupComplete\":true}}}"));
        ImportPlan downgradedPlan = ((Translation.Import) policyDowngraded).plan();
        assertThat(downgradedPlan.finalState()).isEqualTo(OperationState.COMPLETED);
        assertThat(downgradedPlan.spec().targetId().value()).isEqualTo("prod-web-1");
        assertThat(downgradedPlan.spec().profile().value()).isEqualTo("ops");

        // 8. Canceled WITH execution -> settles; Failed with dispatchFailure -> Step.Refuse; Failed without execution/dispatchFailure -> Step.Refuse(Unclassified)
        String id14 = opId(14);
        Translation cancelledWithExec = translator.translate(row(id14,
            "{\"id\":\"" + id14 + "\",\"kind\":\"command\",\"state\":\"cancelled\",\"createdAt\":" + t0 + ",\"command\":\"sleep 10\","
                + "\"result\":{\"execution\":{\"reason\":\"cancel\",\"remoteState\":\"exited\",\"signal\":\"SIGTERM\"}}}"));
        assertThat(((Translation.Import) cancelledWithExec).plan().finalState()).isEqualTo(OperationState.UNKNOWN);

        String id15 = opId(15);
        Translation failedWithDispatch = translator.translate(row(id15,
            "{\"id\":\"" + id15 + "\",\"kind\":\"command\",\"state\":\"failed\",\"createdAt\":" + t0 + ",\"command\":\"ls\","
                + "\"decision\":{\"dispatchFailure\":\"not_dispatched\",\"dispatchFailureReason\":\"busy\",\"dispatchFailureStage\":\"busy_check\"}}"));
        ImportPlan failedDispatchPlan = ((Translation.Import) failedWithDispatch).plan();
        assertThat(failedDispatchPlan.finalState()).isEqualTo(OperationState.FAILED);
        assertThat(failedDispatchPlan.steps().getFirst()).isInstanceOf(Step.Refuse.class);

        String id16 = opId(16);
        Translation failedWithoutDetail = translator.translate(row(id16,
            "{\"id\":\"" + id16 + "\",\"kind\":\"command\",\"state\":\"failed\",\"createdAt\":" + t0 + ",\"command\":\"ls\"}"));
        assertThat(((Translation.Import) failedWithoutDetail).plan().finalState()).isEqualTo(OperationState.FAILED);

        // 9. Unknown WITHOUT execution -> RecoverAfterRestart
        String id17 = opId(17);
        Translation unknownNoExec = translator.translate(row(id17,
            "{\"id\":\"" + id17 + "\",\"kind\":\"command\",\"state\":\"unknown\",\"createdAt\":" + t0 + ",\"command\":\"ls\"}"));
        assertThat(((Translation.Import) unknownNoExec).plan().finalState()).isEqualTo(OperationState.UNKNOWN);
        assertThat(((Translation.Import) unknownNoExec).plan().steps().getLast()).isInstanceOf(Step.RecoverAfterRestart.class);

        // 10. Accepted with approval object lacking a state -> defaults to pending -> expires
        String id18 = opId(18);
        Translation acceptedNullApprovalState = translator.translate(row(id18,
            "{\"id\":\"" + id18 + "\",\"kind\":\"command\",\"state\":\"accepted\",\"createdAt\":" + t0
                + ",\"metadata\":{\"approval\":{\"command\":\"pwd\"}}}"));
        assertThat(((Translation.Import) acceptedNullApprovalState).plan().finalState()).isEqualTo(OperationState.EXPIRED);

        // 11. Policy execute decision with 2.x denied state transitions QUEUED -> DENIED via Step.Deny
        String id19 = opId(19);
        Translation deniedAfterExecute = translator.translate(row(id19,
            "{\"id\":\"" + id19 + "\",\"kind\":\"command\",\"state\":\"denied\",\"createdAt\":" + t0
                + ",\"decision\":{\"decision\":\"execute\"},\"command\":\"ls\"}"));
        assertThat(deniedAfterExecute).isInstanceOf(Translation.Import.class);
        assertThat(((Translation.Import) deniedAfterExecute).plan().finalState()).isEqualTo(OperationState.DENIED);

        // 12. Invalid request key triggers RowRejectedException with IllegalArgumentException cause preserved
        LegacyRow badKeyRow = new LegacyRow("operations.sqlite", id19, "short",
            "{\"id\":\"" + id19 + "\",\"kind\":\"command\",\"state\":\"completed\",\"createdAt\":" + t0 + ",\"command\":\"ls\"}", null);
        assertThat(translator.translate(badKeyRow)).isInstanceOf(Translation.Rejected.class);
        assertThat(new RowRejectedException("invalid key", new IllegalArgumentException("bad")).getCause())
            .isInstanceOf(IllegalArgumentException.class);
    }

    private static String opId(int n) {
        return String.format("%048x", n);
    }

    private static JsonParser syntheticJsonParser() {
        Map<Object, Object> nonStringKeyNested = new HashMap<>();
        nonStringKeyNested.put(123, "v");
        Map<String, Object> rawNumbers = new HashMap<>();
        rawNumbers.put("shortVal", (short) 7);
        rawNumbers.put("byteVal", (byte) 3);
        rawNumbers.put("longVal", 9L);
        rawNumbers.put("wholeDouble", 12.0);
        rawNumbers.put("hugeDouble", 1.0e16);
        rawNumbers.put("badMap", nonStringKeyNested);
        return new JsonParser() {
            @Override
            public @NonNull Map<String, Object> parseMap(String json) throws JsonParseException {
                return rawNumbers;
            }

            @Override
            public @NonNull List<Object> parseList(String json) throws JsonParseException {
                return List.of();
            }
        };
    }

    private static LegacyRow row(String id, String body) {
        return new LegacyRow("operations.sqlite", id, "req-key-0123456789-" + id, body, null);
    }
}
