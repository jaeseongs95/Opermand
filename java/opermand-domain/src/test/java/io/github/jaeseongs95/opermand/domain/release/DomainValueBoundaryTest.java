package io.github.jaeseongs95.opermand.domain.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.domain.contract.FrameData;
import io.github.jaeseongs95.opermand.domain.contract.OutputReference;
import io.github.jaeseongs95.opermand.domain.contract.OutputReferenceStateWire;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSecretDigest;
import io.github.jaeseongs95.opermand.domain.device.IssuedDeviceToken;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchStage;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.ApprovalMode;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.DecisionKind;
import io.github.jaeseongs95.opermand.domain.operation.DecisionReason;
import io.github.jaeseongs95.opermand.domain.operation.DecisionRecord;
import io.github.jaeseongs95.opermand.domain.operation.ExitStatus;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationEvent;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.operation.OperationSnapshot;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.OutcomeCertainty;
import io.github.jaeseongs95.opermand.domain.operation.OutputState;
import io.github.jaeseongs95.opermand.domain.operation.ReconciledAs;
import io.github.jaeseongs95.opermand.domain.operation.Reconciliation;
import io.github.jaeseongs95.opermand.domain.operation.ReconciliationEvidence;
import io.github.jaeseongs95.opermand.domain.operation.RecordedResult;
import io.github.jaeseongs95.opermand.domain.operation.ReviewReason;
import io.github.jaeseongs95.opermand.domain.operation.Settlement;
import io.github.jaeseongs95.opermand.domain.operation.SignalDelivery;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.operation.StreamCapture;
import io.github.jaeseongs95.opermand.domain.operation.TimeoutMs;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.schedule.SchedulingDecision;
import io.github.jaeseongs95.opermand.domain.schedule.SchedulingView;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class DomainValueBoundaryTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3797")
    @Test
    @DisplayName("SemanticVersion validates negative parts, pre-release alphabet, and comparison ordering")
    void semanticVersionBoundaries() {
        assertThatThrownBy(() -> new SemanticVersion(-1, 0, 0, List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SemanticVersion(0, -1, 0, List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SemanticVersion(0, 0, -1, List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SemanticVersion(1, 0, 0, List.of(""))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SemanticVersion(1, 0, 0, List.of("bad_id"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SemanticVersion(1, 0, 0, List.of("bad!id"))).isInstanceOf(IllegalArgumentException.class);

        SemanticVersion alphaUpper = new SemanticVersion(1, 0, 0, List.of("RC-1", "aZ0"));
        assertThat(alphaUpper.normalized()).isEqualTo("1.0.0-RC-1.aZ0");

        SemanticVersion release = SemanticVersion.parse("1.2.3").orElseThrow();
        SemanticVersion sameRelease = SemanticVersion.parse("1.2.3").orElseThrow();
        SemanticVersion numPre = SemanticVersion.parse("1.2.3-1").orElseThrow();
        SemanticVersion strPre = SemanticVersion.parse("1.2.3-alpha").orElseThrow();
        assertThat(release.compareTo(sameRelease)).isZero();
        assertThat(release.compareTo(numPre)).isPositive();
        assertThat(numPre.compareTo(release)).isNegative();
        assertThat(numPre.compareTo(strPre)).isNegative();
        assertThat(strPre.compareTo(numPre)).isPositive();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3798")
    @Test
    @DisplayName("DeviceToken and IssuedDeviceToken validate name, actors, and revocation invariants")
    void deviceTokenBoundaries() {
        DeviceTokenId id = new DeviceTokenId("abcdefghijklmnopqrstuv");
        DeviceTokenSecretDigest digest = new DeviceTokenSecretDigest("a".repeat(64));
        Instant created = Instant.parse("2026-01-01T00:00:00Z");

        assertThatThrownBy(() -> new DeviceToken(id, "   ", digest, created, "owner", null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceToken(id, "\u00A0\u3000\u2003", digest, created, "owner", null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceToken(id, "x".repeat(129), digest, created, "owner", null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceToken(id, "bad\u200Bname", digest, created, "owner", null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceToken(id, "ok", digest, created, "   ", null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceToken(id, "ok", digest, created, "\u00A0\u3000", null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceToken(id, "ok", digest, created, "a".repeat(129), null, null))
            .isInstanceOf(IllegalArgumentException.class);
        String filler3164 = Character.toString(0x3164);
        String fillerFFA0 = Character.toString(0xFFA0);
        for (String hiddenActor : List.of("own\u202Eer", "own\u200Ber", "own" + filler3164 + "er", "own\u034Fer", "own" + fillerFFA0 + "er", "own\u0085er")) {
            assertThatThrownBy(() -> new DeviceToken(id, "ok", digest, created, hiddenActor, null, null))
                .as("createdBy %s", hiddenActor)
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new DeviceToken(id, "ok", digest, created, "owner", created, hiddenActor))
                .as("revokedBy %s", hiddenActor)
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new DeviceToken(id, "ok", digest, created, "owner", created, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceToken(id, "ok", digest, created, "owner", null, "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceToken(id, "ok", digest, created, "owner", created.minusSeconds(1), "owner"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceToken(id, "ok", digest, created, "owner", created, "   "))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceToken(id, "ok", digest, created, "owner", created, "a".repeat(129)))
            .isInstanceOf(IllegalArgumentException.class);

        DeviceToken active = new DeviceToken(id, "  laptop  ", digest, created, "owner", null, null);
        assertThat(active.name()).isEqualTo("laptop");
        assertThat(active.isRevoked()).isFalse();
        assertThat(active.summary().name()).isEqualTo("laptop");

        DeviceToken revoked = new DeviceToken(id, "laptop", digest, created, "owner", created.plusSeconds(10), "owner");
        assertThat(revoked.isRevoked()).isTrue();

        assertThatThrownBy(() -> new IssuedDeviceToken(id, "laptop", created, "wrong-prefix"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IssuedDeviceToken(id, "lap\u200Btop", created, "pdt1." + id.value() + ".secret"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IssuedDeviceToken(id, "\u00A0\u3000", created, "pdt1." + id.value() + ".secret"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IssuedDeviceToken(id, "laptop", created, "pdt1." + id.value() + ".sec\u200Bret"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IssuedDeviceToken(id, "laptop", created, "pdt1." + id.value() + "."))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IssuedDeviceToken(id, "laptop", created, "pdt1." + id.value() + ".   "))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary(id, "lap\u200Btop", created, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary(id, "\u00A0\u3000", created, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.domain.schedule.FenceKey(new TargetId("srv-1"), TargetRevision.of("b".repeat(64)), "key\u200Bx"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.domain.schedule.FenceKey(new TargetId("srv-1"), TargetRevision.of("b".repeat(64)), ""))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.domain.schedule.FenceKey(new TargetId("srv-1"), TargetRevision.of("b".repeat(64)), "k".repeat(513)))
            .isInstanceOf(IllegalArgumentException.class);
        IssuedDeviceToken issued = new IssuedDeviceToken(id, "laptop", created, "pdt1." + id.value() + ".secret");
        assertThat(issued.toString()).contains("[redacted]").doesNotContain("secret");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3799")
    @Test
    @DisplayName("DispatchStage maps ErrorCode categories to stage-appropriate DispatchReason values")
    void dispatchStageReasonMapping() {
        assertThat(DispatchStage.FILE_GUARD.reasonFor(RequestErrorCode.TARGET_CAPABILITY_UNSUPPORTED))
            .isEqualTo(DispatchReason.CAPABILITY_UNSUPPORTED);
        assertThat(DispatchStage.POLICY_GUARD.reasonFor(RequestErrorCode.TARGET_CAPABILITY_UNSUPPORTED))
            .isEqualTo(DispatchReason.UNKNOWN);
        assertThat(DispatchStage.FILE_GUARD.reasonFor(ArtifactErrorCode.ARTIFACT_NOT_FOUND))
            .isEqualTo(DispatchReason.AUTHORITY);
        assertThat(DispatchStage.FILE_GUARD.reasonFor(RequestErrorCode.INVALID_OPERATION_INPUT))
            .isEqualTo(DispatchReason.INVALID_INPUT);
        assertThat(DispatchStage.COMMAND_GUARD.reasonFor(RequestErrorCode.INVALID_OPERATION_INPUT))
            .isEqualTo(DispatchReason.UNKNOWN);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3800")
    @Test
    @DisplayName("Utf8Text detects all hidden filler code points and ECMAScript whitespace code points")
    void utf8TextHiddenAndWhitespaceBoundaries() {
        int[] fillers = {0x034F, 0x115F, 0x1160, 0x17B4, 0x17B5, 0x180B, 0x180C, 0x180D, 0x180E, 0x180F,
            0x2065, 0x2800, 0x3164, 0xFFA0, 0xFDD0, 0xFDEF, 0xFE00, 0xFE0F, 0xFFF0, 0xFFFB, 0xFFFC, 0xFFFD,
            0xFFFE, 0xFFFF, 0x1FFFE, 0x1FFFF, 0x10FFFE, 0x10FFFF, 0x2028, 0x2029,
            0xE0000, 0xE0001, 0xE007F, 0xE0080, 0xE00FF, 0xE0100, 0xE01EF, 0xE01F0, 0xE0FFF};
        for (int cp : fillers) {
            String s = "a" + Character.toString(cp) + "b";
            assertThat(new Utf8Text(s).hasHiddenCharacters()).as("codepoint U+%04X", cp).isTrue();
            assertThat(Utf8Text.hasInvalidOrHiddenCharacters(s)).as("static codepoint U+%04X", cp).isTrue();
        }
        // Code points just outside the blocked ranges remain allowed.
        assertThat(new Utf8Text("a" + Character.toString(0x180A) + "b").hasHiddenCharacters()).isFalse();
        assertThat(new Utf8Text("a" + Character.toString(0x1810) + "b").hasHiddenCharacters()).isFalse();
        assertThat(new Utf8Text("a" + Character.toString(0xFDCF) + "b").hasHiddenCharacters()).isFalse();
        assertThat(new Utf8Text("a" + Character.toString(0xFDF0) + "b").hasHiddenCharacters()).isFalse();
        assertThat(new Utf8Text("a" + Character.toString(0xFFEF) + "b").hasHiddenCharacters()).isFalse();
        assertThat(new Utf8Text("a" + Character.toString(0xFDFF) + "b").hasHiddenCharacters()).isFalse();
        assertThat(new Utf8Text("a" + Character.toString(0xFE10) + "b").hasHiddenCharacters()).isFalse();
        assertThat(new Utf8Text("a" + Character.toString(0xDFFFD) + "b").hasHiddenCharacters()).isFalse();
        assertThat(new Utf8Text("a" + Character.toString(0xE1000) + "b").hasHiddenCharacters()).isFalse();

        String ws = "\t\n\u000B\u000C\r\uFEFF\u2028\u2029\u00A0";
        assertThat(new Utf8Text(ws).isBlank()).isTrue();
        assertThat(new Utf8Text(ws + "x" + ws).trimmed().value()).isEqualTo("x");
        assertThat(new Utf8Text("x").hasOuterWhitespace()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3801")
    @Test
    @DisplayName("All eight domain value types reject Braille blank, variation selectors, U+E0000, and U+FFFC")
    void allDomainValueTypesRejectNewlyBlockedHiddenCodePoints() {
        int[] codePoints = {0x2800, 0xFE00, 0xFE0F, 0xE0100, 0xE01EF, 0xE0000, 0xFFFC};
        DeviceTokenId tokId = new DeviceTokenId("abcdefghijklmnopqrstuv");
        DeviceTokenSecretDigest digest = new DeviceTokenSecretDigest("a".repeat(64));
        Instant created = Instant.parse("2026-01-01T00:00:00Z");

        for (int cp : codePoints) {
            String hidden = Character.toString(cp);
            String label = String.format("U+%04X", cp);

            // 1. Utf8Text
            assertThat(new Utf8Text("a" + hidden + "b").hasHiddenCharacters()).as("Utf8Text %s", label).isTrue();
            assertThat(Utf8Text.hasInvalidOrHiddenCharacters("a" + hidden + "b")).as("Utf8Text.static %s", label).isTrue();

            // 2. TargetDisplayName (middle, leading, whitespace-padded, canonical constructor)
            assertThatThrownBy(() -> io.github.jaeseongs95.opermand.domain.target.TargetDisplayName.of("Prod" + hidden + "Server"))
                .as("TargetDisplayName.of mid %s", label).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> io.github.jaeseongs95.opermand.domain.target.TargetDisplayName.of(hidden + "Prod"))
                .as("TargetDisplayName.of lead %s", label).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> io.github.jaeseongs95.opermand.domain.target.TargetDisplayName.of("  " + hidden + "  "))
                .as("TargetDisplayName.of padded %s", label).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.domain.target.TargetDisplayName("Prod" + hidden))
                .as("TargetDisplayName ctor %s", label).isInstanceOf(IllegalArgumentException.class);

            // 3. PosixPythonExecutable
            assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable("/usr/bin/" + hidden + "/python3"))
                .as("PosixPythonExecutable %s", label).isInstanceOf(IllegalArgumentException.class);

            // 4. PosixRemotePath
            assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.domain.path.PosixRemotePath("/tmp/" + hidden + "/file.txt"))
                .as("PosixRemotePath %s", label).isInstanceOf(IllegalArgumentException.class);

            // 5. WindowsRemotePath
            assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath("C:\\temp\\" + hidden + "\\file.txt"))
                .as("WindowsRemotePath %s", label).isInstanceOf(IllegalArgumentException.class);

            // 6. WindowsPolicyName
            assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.domain.command.WindowsPolicyName("C:\\tools\\" + hidden + "\\app.exe"))
                .as("WindowsPolicyName %s", label).isInstanceOf(IllegalArgumentException.class);
            assertThat(io.github.jaeseongs95.opermand.domain.command.WindowsPolicyName.parse("C:\\tools\\" + hidden + "\\app.exe"))
                .as("WindowsPolicyName.parse %s", label)
                .isInstanceOf(io.github.jaeseongs95.opermand.domain.command.NormalizedName.Rejected.class);

            // 7. DeviceToken
            assertThatThrownBy(() -> new DeviceToken(tokId, "lap" + hidden + "top", digest, created, "owner", null, null))
                .as("DeviceToken.name %s", label).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new DeviceToken(tokId, "laptop", digest, created, "own" + hidden + "er", null, null))
                .as("DeviceToken.createdBy %s", label).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new DeviceToken(tokId, "laptop", digest, created, "owner", created, "rev" + hidden + "oker"))
                .as("DeviceToken.revokedBy %s", label).isInstanceOf(IllegalArgumentException.class);

            // 8. CallerContext
            assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.domain.command.CallerContext("safe" + hidden + "reason"))
                .as("CallerContext %s", label)
                .isInstanceOfSatisfying(RequestRefusedException.class,
                    ex -> assertThat(ex.code()).isEqualTo(RequestErrorCode.INVALID_COMMAND_CONTEXT));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3802")
    @Test
    @DisplayName("ConnectionProfile, Operation restore, Admission, SchedulingView, and contract records enforce invariants")
    void connectionProfileAndOperationBoundaries() {
        Setting<String> unsetStr = Setting.unset();
        Setting<ProfileAlias> unsetAlias = Setting.unset();
        ConnectionProfile base = new ConnectionProfile("host.example", 22, "ops", unsetStr, unsetAlias, AuthMethod.KEY,
            unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY);

        assertThatThrownBy(() -> new ConnectionProfile("", 22, "ops", unsetStr, unsetAlias, AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ConnectionProfile("a".repeat(254), 22, "ops", unsetStr, unsetAlias, AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ConnectionProfile("h\u200B", 22, "ops", unsetStr, unsetAlias, AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ConnectionProfile("h", 0, "ops", unsetStr, unsetAlias, AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ConnectionProfile("h", 65536, "ops", unsetStr, unsetAlias, AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ConnectionProfile("h", 22, "", unsetStr, unsetAlias, AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ConnectionProfile("h", 22, "u".repeat(257), unsetStr, unsetAlias, AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ConnectionProfile("h", 22, "u\u200B", unsetStr, unsetAlias, AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(base.sharesConnectionWith(new ConnectionProfile("other", 22, "ops", unsetStr, unsetAlias, AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))).isFalse();
        assertThat(base.sharesConnectionWith(new ConnectionProfile("host.example", 2222, "ops", unsetStr, unsetAlias, AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))).isFalse();
        assertThat(base.sharesConnectionWith(new ConnectionProfile("host.example", 22, "other", unsetStr, unsetAlias, AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))).isFalse();
        assertThat(base.sharesConnectionWith(new ConnectionProfile("host.example", 22, "ops", Setting.given("ssh-ed25519 AAAA"), unsetAlias, AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))).isFalse();
        assertThat(base.sharesConnectionWith(new ConnectionProfile("host.example", 22, "ops", unsetStr, Setting.given(new ProfileAlias("jump")), AuthMethod.KEY, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))).isFalse();
        assertThat(base.sharesConnectionWith(new ConnectionProfile("host.example", 22, "ops", unsetStr, unsetAlias, AuthMethod.PASSWORD, unsetStr, unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))).isFalse();
        assertThat(base.sharesConnectionWith(new ConnectionProfile("host.example", 22, "ops", unsetStr, unsetAlias, AuthMethod.KEY, Setting.given("k1"), unsetStr, AccessMode.READ_WRITE, io.github.jaeseongs95.opermand.domain.target.TtyMode.NO_TTY))).isFalse();

        // Operation.restore invariants, Admission invariants, small value types
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        NewOperation spec = NewOperation.of(new Sha256Digester(), new RequestKey("domain-boundary-key-1"), new OwnerId("owner"),
            new TargetId("srv-1"), TargetRevision.of("b".repeat(64)), new ProfileAlias("default"),
            new CommandInput(new CommandText("ls"), new Utf8Text(""), new Utf8Text("")), new ConflictKey.None(), new Deadline.None());
        Operation pending = Operation.admit(spec, new OperationId("0".repeat(48)), now, Admission.of(DecisionReason.NO_MATCHING_RULE, OperationKind.COMMAND, 1));
        OperationSnapshot snap = pending.snapshot();

        assertThatThrownBy(() -> Operation.restore(new OperationSnapshot(snap.id(), snap.requestKey(), snap.owner(), snap.targetId(), snap.targetRevision(),
            OperationKind.UPLOAD, snap.input(), snap.contractDigest(), snap.createdAt(), snap.expiry(), snap.conflictKey(), snap.state(),
            snap.version(), snap.updatedAt(), snap.approvalMode(), snap.decision(), snap.settlement(), snap.recovery(), snap.cancellation(), snap.profile(), snap.audit())))
            .isInstanceOf(RequestRefusedException.class);
        assertThatThrownBy(() -> Operation.restore(new OperationSnapshot(snap.id(), snap.requestKey(), snap.owner(), snap.targetId(), snap.targetRevision(),
            snap.kind(), snap.input(), snap.contractDigest(), snap.createdAt(), snap.expiry(), snap.conflictKey(), snap.state(),
            snap.version(), now.minusSeconds(1), snap.approvalMode(), snap.decision(), snap.settlement(), snap.recovery(), snap.cancellation(), snap.profile(), snap.audit())))
            .isInstanceOf(RequestRefusedException.class);
        assertThatThrownBy(() -> Operation.restore(new OperationSnapshot(snap.id(), snap.requestKey(), snap.owner(), snap.targetId(), snap.targetRevision(),
            snap.kind(), snap.input(), snap.contractDigest(), snap.createdAt(), snap.expiry(), snap.conflictKey(), OperationState.PENDING,
            snap.version(), snap.updatedAt(), ApprovalMode.OWNER, snap.decision(), snap.settlement(), snap.recovery(), snap.cancellation(), snap.profile(), snap.audit())))
            .isInstanceOf(RequestRefusedException.class);

        ReconciledAs rec = new ReconciledAs(new ReconciliationEvidence.Completed(new CompletionEvidence.CommandExited(0)), now);
        assertThatThrownBy(() -> Operation.restore(new OperationSnapshot(snap.id(), snap.requestKey(), snap.owner(), snap.targetId(), snap.targetRevision(),
            snap.kind(), snap.input(), snap.contractDigest(), snap.createdAt(), snap.expiry(), snap.conflictKey(), snap.state(),
            snap.version(), snap.updatedAt(), snap.approvalMode(), snap.decision(), snap.settlement(), snap.recovery(), snap.cancellation(), snap.profile(), snap.audit(), rec)))
            .isInstanceOf(RequestRefusedException.class);

        OperationSnapshot unkSnap = pending.enqueue(new StartAuthority.Owner(), now).claim(now).markRunning(now).recoverAfterRestart(now).snapshot();
        assertThatThrownBy(() -> Operation.restore(new OperationSnapshot(unkSnap.id(), unkSnap.requestKey(), unkSnap.owner(), unkSnap.targetId(), unkSnap.targetRevision(),
            unkSnap.kind(), unkSnap.input(), unkSnap.contractDigest(), unkSnap.createdAt(), unkSnap.expiry(), unkSnap.conflictKey(), unkSnap.state(),
            unkSnap.version(), unkSnap.updatedAt(), unkSnap.approvalMode(), unkSnap.decision(), unkSnap.settlement(), unkSnap.recovery(), unkSnap.cancellation(), unkSnap.profile(), unkSnap.audit(), rec)))
            .isInstanceOf(RequestRefusedException.class);

        assertThatThrownBy(() -> new Settlement.Settled(new RecordedResult.NoResult(), OutcomeCertainty.EXITED, Reconciliation.REQUIRED, now))
            .isInstanceOf(IllegalArgumentException.class);

        // Admission record guards
        DecisionRecord.Decided reviewDec = new DecisionRecord.Decided(DecisionKind.REVIEW, DecisionReason.NO_MATCHING_RULE, ReviewReason.NONE, 0);
        DecisionRecord.Decided execDec = new DecisionRecord.Decided(DecisionKind.EXECUTE, DecisionReason.READ_ONLY, ReviewReason.NONE, 0);
        assertThatThrownBy(() -> new Admission.Queue(StartAuthority.Policy.of(DecisionReason.READ_ONLY, OperationKind.COMMAND), reviewDec))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Admission.Deny(execDec)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Admission.Review(execDec)).isInstanceOf(IllegalArgumentException.class);

        // Small domain value guards
        assertThatThrownBy(() -> new ConflictKey.Of("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ConflictKey.Of("a".repeat(513))).isInstanceOf(IllegalArgumentException.class);
        String filler3164 = Character.toString(0x3164);
        for (String badKey : List.of("key\0x", "key\nx", "key\u202Ex", "key\u200Bx", "key" + filler3164 + "x", "key\u034Fx", "key\uD800x")) {
            assertThatThrownBy(() -> new ConflictKey.Of(badKey)).as("conflict key %s", badKey).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(Utf8Text.hasInvalidOrHiddenCharacters("plain-visible")).isFalse();
        assertThat(Utf8Text.hasInvalidOrHiddenCharacters("bad\uD800surrogate")).isTrue();
        assertThat(Utf8Text.hasInvalidOrHiddenCharacters("bad" + filler3164 + "filler")).isTrue();

        // DeviceToken rejects control-padded names and lone surrogates before trimming while still trimming ASCII spaces
        DeviceTokenId tokId = new DeviceTokenId("abcdefghijklmnopqrstuv");
        DeviceTokenSecretDigest digest = new DeviceTokenSecretDigest("b".repeat(64));
        DeviceToken spaced = new DeviceToken(tokId, " laptop ", digest, now, "owner", null, null);
        assertThat(spaced.name()).isEqualTo("laptop");
        for (String badName : List.of("\0laptop\n", "\u001Blaptop", "\tlaptop", "laptop" + filler3164, "laptop\u202E", "laptop\uD800")) {
            assertThatThrownBy(() -> new DeviceToken(tokId, badName, digest, now, "owner", null, null))
                .as("device name %s", badName)
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new DeviceToken(tokId, "laptop", digest, now, "owner\uD800", null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceToken(tokId, "laptop", digest, now, "owner", now, "revoker\uD800"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TimeoutMs.After(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamCapture.Captured(-1, 0, 0, io.github.jaeseongs95.opermand.domain.operation.Truncation.COMPLETE))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamCapture.Captured(10, -1, 0, io.github.jaeseongs95.opermand.domain.operation.Truncation.COMPLETE))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamCapture.Captured(10, 5, -1, io.github.jaeseongs95.opermand.domain.operation.Truncation.COMPLETE))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Settlement.Settled(new RecordedResult.NoResult(), OutcomeCertainty.UNKNOWN, Reconciliation.NOT_REQUIRED, now))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DecisionRecord.Decided(DecisionKind.EXECUTE, DecisionReason.READ_ONLY, ReviewReason.NONE, -1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OperationEvent(0, OperationState.PENDING, now)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExitStatus.Signaled("")).isInstanceOf(IllegalArgumentException.class);
        assertThat(OutputState.COMPLETE.wire()).isEqualTo("complete");
        assertThat(SignalDelivery.REQUESTED.wire()).isEqualTo("requested");
        assertThat(new Deadline.None().isReached(now)).isFalse();

        // SchedulingView, SchedulingDecision, contract records
        ConcurrencyLimits limits = ConcurrencyLimits.defaults();
        assertThatThrownBy(() -> new SchedulingView(List.of(), -1, Map.of(), 0, Map.of(), Set.of(), limits, now))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SchedulingView(List.of(), 0, Map.of(), -1, Map.of(), Set.of(), limits, now))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SchedulingView(List.of(), 0, Map.of(new TargetId("t"), -1), 0, Map.of(), Set.of(), limits, now))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SchedulingDecision.ExpireQueued(List.of())).isInstanceOf(IllegalArgumentException.class);

        String rev = "a".repeat(64);
        assertThatThrownBy(() -> new FrameData("sess-1", 1, "srv-1", rev, 2000, 1500, "desktop", null, null, null, 1, null,
            "", 800, 600, 1, FrameData.COORDINATE_SPACE, FrameData.MIME_TYPE, FrameData.IMAGE_CONTENT_INDEX))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FrameData("sess-1", 1, "srv-1", rev, 2000, 1500, "desktop", null, null, null, 1, null,
            "f".repeat(97), 800, 600, 1, FrameData.COORDINATE_SPACE, FrameData.MIME_TYPE, FrameData.IMAGE_CONTENT_INDEX))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FrameData("sess-1", 1, "srv-1", rev, 2000, 1500, "desktop", null, null, null, 1, null,
            "frame-1", 800, 600, 1, "logical-pixels", FrameData.MIME_TYPE, FrameData.IMAGE_CONTENT_INDEX))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FrameData("sess-1", 1, "srv-1", rev, 2000, 1500, "desktop", null, null, null, 1, null,
            "frame-1", 800, 600, 1, FrameData.COORDINATE_SPACE, FrameData.MIME_TYPE, 2L))
            .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new OutputReference(OutputReference.FORMAT_VERSION, "wrong-source", OutputReference.SSH_COMPLETENESS,
            null, OutputReferenceStateWire.PENDING, null, null, null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutputReference(OutputReference.FORMAT_VERSION, OutputReference.CAPTURE_SOURCE, "complete",
            null, OutputReferenceStateWire.PENDING, null, null, null, null))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4374")
    @Test
    @DisplayName("ApprovalData rejects hostless HTTP/HTTPS URIs while TestFsLinks rejects non-ASCII reserved names lexically")
    void approvalDataHostAndTestFsLinksBoundaries() throws Exception {
        for (String hostless : List.of("http:///foo", "https:///foo", "http://:8080/foo")) {
            assertThatThrownBy(() -> io.github.jaeseongs95.opermand.domain.contract.ApprovalData.of(hostless))
                .as(hostless)
                .isInstanceOf(IllegalArgumentException.class);
        }
        io.github.jaeseongs95.opermand.domain.contract.ApprovalData valid =
            io.github.jaeseongs95.opermand.domain.contract.ApprovalData.of("https://example.com/approve");
        assertThat(valid.ownerUrl()).isEqualTo("https://example.com/approve");
        assertThat(valid.agentSelfApproval()).isFalse();

        assertThatThrownBy(() -> io.github.jaeseongs95.opermand.testing.TestFsLinks.validateJunctionPath(
            io.github.jaeseongs95.opermand.testing.TestFsLinks.syntheticPath("C:\\CON\u00A0.txt"), "test"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> io.github.jaeseongs95.opermand.testing.TestFsLinks.validateJunctionPath(
            io.github.jaeseongs95.opermand.testing.TestFsLinks.syntheticPath("C:\\NUL\u3000.txt"), "test"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> io.github.jaeseongs95.opermand.testing.TestFsLinks.validateJunctionPath(
            io.github.jaeseongs95.opermand.testing.TestFsLinks.syntheticPath("C:CON.txt"), "test"))
            .isInstanceOf(IllegalArgumentException.class);

        byte[] utf8 = "ok-한글".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(io.github.jaeseongs95.opermand.testing.TestFsLinks.readBoundedUtf8(new java.io.ByteArrayInputStream(utf8)))
            .isEqualTo("ok-한글");
        byte[] prefix = "한글".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] capSplit = new byte[65_540];
        System.arraycopy(prefix, 0, capSplit, 0, prefix.length);
        java.util.Arrays.fill(capSplit, prefix.length, 65_535, (byte) 'a');
        System.arraycopy("가".getBytes(java.nio.charset.StandardCharsets.UTF_8), 0, capSplit, 65_535, 3);
        String capDecoded = io.github.jaeseongs95.opermand.testing.TestFsLinks.readBoundedUtf8(new java.io.ByteArrayInputStream(capSplit));
        assertThat(capDecoded).startsWith("한글aaa").doesNotContain("\uFFFD");
        String nativeEncoding = System.getProperty("native.encoding");
        if (nativeEncoding != null && java.nio.charset.Charset.isSupported(nativeEncoding)) {
            java.nio.charset.Charset nativeCharset = java.nio.charset.Charset.forName(nativeEncoding);
            if (!nativeCharset.equals(java.nio.charset.StandardCharsets.UTF_8)) {
                java.nio.charset.CharsetEncoder encoder = nativeCharset.newEncoder();
                String sample = encoder.canEncode("오류") ? "오류"
                    : (encoder.canEncode("caf\u00E9") ? "caf\u00E9" : null);
                if (sample != null) {
                    byte[] nativeBytes = sample.getBytes(nativeCharset);
                    assertThat(io.github.jaeseongs95.opermand.testing.TestFsLinks.readBoundedUtf8(new java.io.ByteArrayInputStream(nativeBytes)))
                        .isEqualTo(sample);
                }
            }
        }
        byte[] nonUtf8 = new byte[]{(byte) 0x80, (byte) 0xFF, 'O', 'K'};
        assertThat(io.github.jaeseongs95.opermand.testing.TestFsLinks.readBoundedUtf8(new java.io.ByteArrayInputStream(nonUtf8)))
            .endsWith("OK");
    }
}
